import sqlite3

import pytest
from alembic import command
from test_redemption_code_market_migration import market_database as _market_database


@pytest.fixture
def game_database(tmp_path, monkeypatch):
    yield from _market_database.__wrapped__(tmp_path, monkeypatch)


def test_game_snapshot_preserves_existing_rows_and_uniqueness(game_database):
    config, path = game_database
    command.upgrade(config, "20261211_0063")
    table = "erp_compat_redemption_code_issues"
    with sqlite3.connect(path) as db:
        before = db.execute(f"select * from {table} order by id").fetchall()
        triggers = db.execute(
            "select name from sqlite_master where type='trigger' order by name"
        ).fetchall()
    command.upgrade(config, "20261215_0064")
    with sqlite3.connect(path) as db:
        assert db.execute(f"select * from {table} order by id").fetchall() == [
            (*row, "") for row in before
        ]
        assert (
            db.execute(
                "select name from sqlite_master where type='trigger' order by name"
            ).fetchall()
            == triggers
        )
        with pytest.raises(sqlite3.IntegrityError):
            db.execute(f"update {table} set claim_date='2026-11-01' where id=3")
        db.execute("update erp_compat_redemption_code_batches set redemption_type='MINI_GAME'")
        db.execute(
            f"update {table} set game_code='1101raj1000', claim_date='2026-11-01' where id=3"
        )
        with pytest.raises(sqlite3.IntegrityError):
            db.execute(f"update {table} set game_code='1101raj1000' where id=1")


def test_rajg_upgrade_preserves_original_codes_and_allows_same_number(game_database):
    config, path = game_database
    command.upgrade(config, "20261215_0064")
    table = "erp_compat_redemption_code_issues"
    with sqlite3.connect(path) as db:
        db.execute("update erp_compat_redemption_code_batches set redemption_type='MINI_GAME'")
        db.execute(
            f"update {table} set game_code='1101raj3000', claim_date='2026-11-01' where id=3"
        )
        before = db.execute(f"select * from {table} order by id").fetchall()
        triggers = db.execute(
            "select name from sqlite_master where type='trigger' order by name"
        ).fetchall()

    command.upgrade(config, "20261215_0065")
    with sqlite3.connect(path) as db:
        columns = {row[1]: row for row in db.execute(f"pragma table_info({table})")}
        assert columns["game_code"][2:5] == ("VARCHAR(12)", 1, "''")
        assert db.execute(f"select * from {table} order by id").fetchall() == before
        assert (
            db.execute(
                "select name from sqlite_master where type='trigger' order by name"
            ).fetchall()
            == triggers
        )
        assert "ix_erp_compat_game_code" in {
            row[1] for row in db.execute(f"pragma index_list({table})")
        }
        db.execute(f"update {table} set game_code='1101rajg3000' where id=1")
        with pytest.raises(sqlite3.IntegrityError):
            db.execute(f"update {table} set game_code='1101rajg3000' where id=3")
        assert db.execute(f"select game_code from {table} where id=3").fetchone() == (
            "1101raj3000",
        )


def test_game_jobs_require_fresh_authorization_and_single_account_lease(game_database):
    config, path = game_database
    command.upgrade(config, "20261215_0065")
    with sqlite3.connect(path) as db:
        rows = db.execute("select * from erp_compat_redemption_code_issues order by id").fetchall()
    command.upgrade(config, "20261215_0066")
    with sqlite3.connect(path) as db:
        assert (
            db.execute("select * from erp_compat_redemption_code_issues order by id").fetchall()
            == rows
        )
        assert not db.execute("select * from erp_compat_game_schedules").fetchall()
        with pytest.raises(sqlite3.IntegrityError):
            db.execute("""insert into erp_compat_game_schedules
                (task_id,actor_id,daily_time,daily_count,auto_delete)
                values (1,2,'00:00',5,true)""")
        db.execute("""insert into erp_compat_game_schedules
            (task_id,actor_id,daily_time,daily_count,auto_delete)
            values (1,2,'00:00',5,false)""")
        insert = """insert into erp_compat_game_jobs
            (id,task_id,batch_id,market_id,business_day,kind,total,state,account_id,running_account)
            values (?,1,?,1,'2026-12-15','CREATE',5,'RUNNING',1,1)"""
        db.execute(insert, ("a", 1))
        db.execute(insert.replace("1,1)", "2,2)"), ("another-account", 1))
        with pytest.raises(sqlite3.IntegrityError):
            db.execute(insert, ("b", 2))
