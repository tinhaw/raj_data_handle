-- Production schema is owned by Alembic 0063.
alter table erp_compat_redemption_code_batches drop constraint chk_redemption_batch_code_type;
alter table erp_compat_redemption_code_batches add constraint chk_redemption_batch_code_type
    check (redemption_type in ('SEVEN_DAY_DEPOSIT', 'PREVIOUS_DAY_DEPOSIT', 'AGENT', 'TG_DELIVERY'));
alter table erp_compat_redemption_code_issues add column tg_sequence integer;
alter table erp_compat_redemption_code_issues add constraint uq_erp_compat_tg_sequence
    unique (remote_market_id, claim_date, tg_sequence);
create table erp_compat_tg_sequence_lock (id integer primary key, version bigint not null);
insert into erp_compat_tg_sequence_lock (id, version) values (1, 0);
create table erp_compat_tg_sequence_counters (
    market_id bigint not null,
    claim_date date not null,
    last_sequence integer not null,
    primary key (market_id, claim_date)
);
