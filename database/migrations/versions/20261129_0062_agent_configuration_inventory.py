# ruff: noqa: E501
"""Allow agent code inventories on distinct native remote configurations."""

from alembic import op

revision = "20261129_0062"
down_revision = "20261113_0061"
branch_labels = None
depends_on = None


def upgrade() -> None:
    if op.get_bind().dialect.name != "postgresql":
        return
    op.execute("""
CREATE FUNCTION erp_compat_allows_configuration_code(p_owner bigint, p_configuration text, p_code text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT erp_compat_is_special_inventory(p_owner,p_configuration,p_code)
        OR (p_configuration ~ '^[1-9][0-9]*$' AND EXISTS (
            SELECT 1 FROM erp_compat_redemption_code_issues i
            JOIN erp_compat_redemption_code_batches b ON b.id=i.batch_id
            WHERE i.id=p_owner AND i.reused_from_issue_id IS NULL
              AND i.remote_market_id>0 AND b.redemption_type='AGENT'
        ));
$$;
CREATE OR REPLACE FUNCTION erp_compat_check_inventory_collision(p_owner bigint, p_market bigint, p_configuration text, p_code text)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE other record;
BEGIN
    IF p_code IS NULL THEN RETURN; END IF;
    -- All head, collection and history writers serialize on the same case-folded key.
    PERFORM pg_advisory_xact_lock(hashtextextended(p_market::text || ':' || lower(p_code),0));
    FOR other IN
        SELECT i.id AS owner_id, coalesce(i.inventory_configuration_id,i.remote_configuration_id) AS configuration_id
        FROM erp_compat_redemption_code_issues i
        WHERE i.remote_market_id=p_market AND lower(i.redemption_code)=lower(p_code) AND i.id<>p_owner
        UNION
        SELECT i.id, coalesce(i.inventory_configuration_id,i.remote_configuration_id)
        FROM erp_compat_redemption_issue_codes c JOIN erp_compat_redemption_code_issues i ON i.id=c.issue_id
        WHERE c.remote_market_id=p_market AND lower(c.code)=lower(p_code) AND i.id<>p_owner
        UNION
        SELECT h.owner_issue_id,h.configuration_id FROM erp_compat_redemption_historical_codes h
        WHERE h.remote_market_id=p_market AND lower(h.code)=lower(p_code) AND h.owner_issue_id<>p_owner
    LOOP
        IF p_configuration IS NOT DISTINCT FROM other.configuration_id
           OR NOT coalesce(erp_compat_allows_configuration_code(p_owner,p_configuration,p_code),false)
           OR NOT coalesce(erp_compat_allows_configuration_code(other.owner_id,other.configuration_id,p_code),false)
        THEN RAISE EXCEPTION 'Code inventory conflicts with another canonical configuration'; END IF;
    END LOOP;
END; $$;
""")


def downgrade() -> None:
    raise RuntimeError("Agent inventories may share codes across configurations; use a forward fix")
