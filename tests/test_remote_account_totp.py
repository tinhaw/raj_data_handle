from __future__ import annotations

from datetime import UTC, datetime
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI
from sqlalchemy import select
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from apps.api.dependencies import get_auth_context
from apps.api.routers import remote_accounts
from packages.common.database import get_db_session
from packages.common.security import encrypt_credentials
from packages.common.settings import Settings
from packages.domain.models import Base, RemoteAccount, SecurityAuditLog, SourceConfig
from packages.domain.services.remote_account_identity import remote_account_credential_scope
from packages.domain.services.remote_account_totp_service import generate_remote_account_totp_codes


@pytest.fixture
async def registry():
    engine = create_async_engine("sqlite+aiosqlite:///:memory:")
    async with engine.begin() as connection:
        await connection.run_sync(Base.metadata.create_all)
    factory = async_sessionmaker(engine, expire_on_commit=False)
    settings = Settings(
        environment="development", secret_key="synthetic-totp-test-key-over-32-characters"
    )
    async with factory() as session:
        source = SourceConfig(source_id="rajwin", display_name="RajWin", enabled=True)
        source.encrypted_credentials = encrypt_credentials(
            {"username": "legacy-user", "password": "synthetic", "totp_secret": "JBSWY3DPEHPK3PXP"},
            source_id="rajwin",
            credential_version=1,
            settings=settings,
        )
        source.credential_version = 1
        session.add(source)
        for account_id in (
            "managed",
            "other",
            "legacy",
            "invalid",
            "bad-secret",
            "missing",
            "disabled",
        ):
            values = {
                "password": "synthetic",
                "totp_secret": "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
                if account_id == "other"
                else "JBSWY3DPEHPK3PXP",
            }
            if account_id == "bad-secret":
                values["totp_secret"] = "not-base32!"
            ciphertext = encrypt_credentials(
                values,
                source_id=remote_account_credential_scope(account_id),
                credential_version=1,
                settings=settings,
            )
            session.add(
                RemoteAccount(
                    id=account_id,
                    source_id="rajwin",
                    login_username=account_id,
                    display_name=account_id,
                    enabled=account_id not in {"disabled", "bad-secret"},
                    credential_mode="LEGACY_SOURCE" if account_id == "legacy" else "MANAGED",
                    credential_version=1,
                    encrypted_credentials=(
                        None
                        if account_id == "missing"
                        else "invalid-ciphertext"
                        if account_id == "invalid"
                        else ciphertext
                    ),
                )
            )
        await session.commit()
    yield factory, settings
    await engine.dispose()


async def test_codes_use_each_unified_account_and_rotate_without_exposing_credentials(registry):
    factory, settings = registry
    async with factory() as session:
        first = await generate_remote_account_totp_codes(
            session, actor_user_id=1, settings=settings, now=datetime.fromtimestamp(59, UTC)
        )
        items = {item.account_id: item for item in first.items}
        assert items["managed"].code == items["legacy"].code == "996554"
        assert items["other"].code == "287082"
        assert first.expires_at == datetime.fromtimestamp(60, UTC)
        assert first.period_seconds == 30
        for account_id in ("invalid", "bad-secret", "missing"):
            assert items[account_id].status == "invalid"
            assert items[account_id].code is None
        assert items["bad-secret"].enabled is False
        assert items["disabled"].enabled is False
        assert items["disabled"].status == "available"
        assert items["disabled"].code == items["managed"].code
        second = await generate_remote_account_totp_codes(
            session, actor_user_id=1, settings=settings, now=datetime.fromtimestamp(60, UTC)
        )
        assert second.expires_at == datetime.fromtimestamp(90, UTC)
        assert next(item.code for item in second.items if item.account_id == "managed") != (
            items["managed"].code
        )
        assert next(item.code for item in second.items if item.account_id == "disabled") != (
            items["disabled"].code
        )
        logs = list(await session.scalars(select(SecurityAuditLog)))
        assert all(
            log.metadata_json
            == {
                "account_count": 7,
                "generated_count": 4,
                "invalid_count": 3,
            }
            for log in logs
        )
        source = await session.get(SourceConfig, "rajwin")
        source.enabled = False
        await session.commit()
        disabled = await generate_remote_account_totp_codes(
            session, actor_user_id=1, settings=settings
        )
        assert all(item.status == "disabled" and item.code is None for item in disabled.items)


async def test_endpoint_requires_account_management_and_disables_response_caching(
    registry, monkeypatch
):
    factory, settings = registry
    app = FastAPI()
    app.include_router(remote_accounts.router)
    allowed = False

    async def permission(_session, *, user_id, permission):
        assert permission == "ERP_REMOTE_ACCOUNT_MANAGE"
        return allowed

    async def database():
        async with factory() as session:
            yield session

    monkeypatch.setattr(
        "packages.domain.services.erp_access_service.user_has_erp_permission", permission
    )
    monkeypatch.setattr(remote_accounts, "get_settings", lambda: settings)
    app.dependency_overrides[get_db_session] = database
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
        path = "/erp/remote-accounts/totp-codes/generate"
        assert (await client.post(path)).status_code == 401
        app.dependency_overrides[get_auth_context] = lambda: SimpleNamespace(
            user=SimpleNamespace(id=1)
        )
        assert (await client.post(path)).status_code == 403
        allowed = True
        result = await client.post(path)
        assert result.status_code == 200
        assert result.headers["cache-control"] == "no-store, private"
        assert result.headers["pragma"] == "no-cache"
        assert set(result.json()) == {"generatedAt", "expiresAt", "periodSeconds", "items"}
        assert all(
            set(item)
            == {
                "accountId",
                "displayName",
                "accountName",
                "enabled",
                "status",
                "code",
                "message",
            }
            for item in result.json()["items"]
        )
