"""Make room for MMdd + rajg + four digits without rewriting existing codes."""

import sqlalchemy as sa
from alembic import op

revision = "20261215_0065"
down_revision = "20261215_0064"
branch_labels = None
depends_on = None


def upgrade() -> None:
    if op.get_bind().dialect.name == "postgresql":
        op.execute("SET LOCAL lock_timeout = '5s'")
    with op.batch_alter_table("erp_compat_redemption_code_issues") as batch:
        batch.alter_column(
            "game_code", existing_type=sa.String(11), type_=sa.String(12), existing_nullable=False
        )


def downgrade() -> None:
    raise RuntimeError("Cannot shorten persisted mini-game codes. Use a forward fix.")
