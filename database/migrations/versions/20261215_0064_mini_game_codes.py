"""Persist one shared mini-game code per market issue."""

# ruff: noqa: E501

import sqlalchemy as sa
from alembic import op

revision = "20261215_0064"
down_revision = "20261211_0063"
branch_labels = None
depends_on = None

BATCH = "erp_compat_redemption_code_batches"
ISSUE = "erp_compat_redemption_code_issues"


def upgrade() -> None:
    bind = op.get_bind()
    checks = [
        item["name"] for item in sa.inspect(bind).get_check_constraints(BATCH)
        if item.get("name") and "redemption_type" in (item.get("sqltext") or "").lower()
    ]
    with op.batch_alter_table(BATCH) as batch:
        for name in checks:
            batch.drop_constraint(name, type_="check")
        batch.create_check_constraint(
            "ck_erp_compat_redemption_batch_redemption_type",
            "redemption_type in ('SEVEN_DAY_DEPOSIT', 'PREVIOUS_DAY_DEPOSIT', 'AGENT', 'TG_DELIVERY', 'MINI_GAME')",
        )
    # Existing templates always keep the empty discriminator and their old uniqueness.
    with op.batch_alter_table(ISSUE) as issues:
        issues.add_column(sa.Column("game_code", sa.String(11), nullable=False, server_default=""))
        issues.drop_constraint("uq_erp_compat_redemption_issue_campaign_tier_date", type_="unique")
        issues.create_unique_constraint(
            "uq_erp_compat_issue_tier_date_code", ["campaign_id", "campaign_tier_id", "claim_date", "game_code"]
        )
        issues.create_index("ix_erp_compat_game_code", ["game_code", "claim_date"])
    if bind.dialect.name == "postgresql":
        op.execute("""
CREATE OR REPLACE FUNCTION erp_compat_allows_configuration_code(p_owner bigint, p_configuration text, p_code text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT erp_compat_is_special_inventory(p_owner,p_configuration,p_code)
        OR (p_configuration ~ '^[1-9][0-9]*$' AND EXISTS (
            SELECT 1 FROM erp_compat_redemption_code_issues i
            JOIN erp_compat_redemption_code_batches b ON b.id=i.batch_id
            WHERE i.id=p_owner AND i.reused_from_issue_id IS NULL
              AND i.remote_market_id>0 AND (b.redemption_type IN ('AGENT','TG_DELIVERY')
                  OR (b.redemption_type='MINI_GAME' AND b.remote_key_number=1
                      AND i.game_code <> '' AND lower(i.game_code)=lower(p_code)))
        ));
$$;
""")


def downgrade() -> None:
    raise RuntimeError("Mini-game code snapshots and inventory require a forward fix")
