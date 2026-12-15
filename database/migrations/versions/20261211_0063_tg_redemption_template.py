"""Add the TG delivery template and durable per-market daily numbering."""

# ruff: noqa: E501

import sqlalchemy as sa
from alembic import op

revision = "20261211_0063"
down_revision = "20261129_0062"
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
            "redemption_type in ('SEVEN_DAY_DEPOSIT', 'PREVIOUS_DAY_DEPOSIT', 'AGENT', 'TG_DELIVERY')",
        )
    op.add_column(ISSUE, sa.Column("tg_sequence", sa.Integer(), nullable=True))
    op.create_index(
        "uq_erp_compat_tg_sequence", ISSUE, ["remote_market_id", "claim_date", "tg_sequence"], unique=True
    )
    op.create_table(
        "erp_compat_tg_sequence_lock",
        sa.Column("id", sa.Integer(), primary_key=True),
        sa.Column("version", sa.BigInteger(), nullable=False),
    )
    op.execute("insert into erp_compat_tg_sequence_lock (id, version) values (1, 0)")
    op.create_table(
        "erp_compat_tg_sequence_counters",
        sa.Column("market_id", sa.BigInteger(), primary_key=True),
        sa.Column("claim_date", sa.Date(), primary_key=True),
        sa.Column("last_sequence", sa.Integer(), nullable=False),
    )
    if bind.dialect.name == "postgresql":
        op.execute("""
CREATE OR REPLACE FUNCTION erp_compat_allows_configuration_code(p_owner bigint, p_configuration text, p_code text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT erp_compat_is_special_inventory(p_owner,p_configuration,p_code)
        OR (p_configuration ~ '^[1-9][0-9]*$' AND EXISTS (
            SELECT 1 FROM erp_compat_redemption_code_issues i
            JOIN erp_compat_redemption_code_batches b ON b.id=i.batch_id
            WHERE i.id=p_owner AND i.reused_from_issue_id IS NULL
              AND i.remote_market_id>0 AND b.redemption_type IN ('AGENT','TG_DELIVERY')
        ));
$$;
""")


def downgrade() -> None:
    raise RuntimeError("TG template numbering and inventory require a forward fix")
