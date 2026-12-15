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
