"""Durable per-market mini-game jobs and per-day statistics gates."""

from alembic import op

revision = "20261215_0066"
down_revision = "20261215_0065"
branch_labels = None
depends_on = None

DDL = """
create table erp_compat_game_schedules (
    task_id bigint primary key, actor_id bigint not null,
    daily_time varchar(5) not null, daily_count integer not null,
    auto_delete boolean not null, authorized_at timestamp with time zone,
    paused boolean not null default false, revision integer not null default 0,
    check (daily_count between 1 and 5000),
    check (not auto_delete or authorized_at is not null)
);
create table erp_compat_game_days (
    task_id bigint not null references erp_compat_game_schedules(task_id),
    business_day date not null, state varchar(16) not null default 'WAITING',
    run_id varchar(36) unique, claims integer, users_count integer,
    primary key (task_id, business_day)
);
create index ix_game_days_due on erp_compat_game_days(state, business_day);
create table erp_compat_game_jobs (
    id varchar(36) primary key,
    task_id bigint not null references erp_compat_game_schedules(task_id),
    batch_id bigint not null, market_id bigint not null, business_day date not null,
    kind varchar(12) not null, state varchar(16) not null default 'QUEUED',
    total integer not null, processed integer not null default 0,
    skipped integer not null default 0,
    cursor_id bigint not null default 0, issue_id bigint, reason varchar(200),
    next_at timestamp with time zone not null default current_timestamp,
    lease_id varchar(36), lease_until timestamp with time zone, request_hash varchar(64),
    account_id bigint not null, running_account bigint unique,
    check (running_account is null or running_account=account_id),
    unique (batch_id, kind, business_day, account_id)
);
create index ix_game_jobs_ready on erp_compat_game_jobs(state, next_at);
create table erp_compat_game_create_items (
    issue_id bigint primary key, job_id varchar(36) not null references erp_compat_game_jobs(id)
);
create index ix_game_create_order on erp_compat_game_create_items(job_id,issue_id);
create table erp_compat_game_cleanup (
    issue_id bigint primary key, job_id varchar(36) not null references erp_compat_game_jobs(id),
    configuration_id varchar(255) not null, group_key varchar(255) not null,
    issue_version bigint not null, game_code varchar(12) not null
);
create index ix_game_cleanup_order on erp_compat_game_cleanup(job_id, issue_id);
"""


def upgrade() -> None:
    for statement in DDL.strip().split(";"):
        if statement.strip():
            op.execute(statement)


def downgrade() -> None:
    raise RuntimeError("Preserve execution and authorization records. Use a forward fix.")
