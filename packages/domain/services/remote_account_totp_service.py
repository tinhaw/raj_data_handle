"""Generate short-lived codes from the existing unified account credentials."""

from __future__ import annotations

from datetime import UTC, datetime

from sqlalchemy.ext.asyncio import AsyncSession

from packages.common.settings import Settings
from packages.common.totp import generate_totp
from packages.domain.services.auth_service import write_audit
from packages.domain.services.remote_account_credentials import (
    credential_envelope_for_account,
    decrypt_remote_account_credentials,
)
from packages.domain.services.remote_account_service import list_remote_accounts
from packages.domain.services.totp_code_service import (
    TOTP_PERIOD_SECONDS,
    TotpCodeItem,
    TotpCodeSnapshot,
)


async def generate_remote_account_totp_codes(
    session: AsyncSession,
    *,
    actor_user_id: int,
    settings: Settings,
    now: datetime | None = None,
) -> TotpCodeSnapshot:
    """Use account-scoped ciphertext locally; never log codes or contact a market."""

    generated_at = now or datetime.now(UTC)
    generated_at = (
        generated_at.replace(tzinfo=UTC)
        if generated_at.tzinfo is None
        else (generated_at.astimezone(UTC))
    )
    timestamp = int(generated_at.timestamp())
    expires_at = datetime.fromtimestamp(
        (timestamp // TOTP_PERIOD_SECONDS + 1) * TOTP_PERIOD_SECONDS, tz=UTC
    )
    items: list[TotpCodeItem] = []
    for view in await list_remote_accounts(session):
        account, source = view.account, view.source
        enabled = account.enabled and source.enabled
        code = None
        state = "disabled"
        message = "所属盘口已停用。"
        if source.enabled:
            try:
                envelope = credential_envelope_for_account(account=account, source=source)
                if envelope is None:
                    raise ValueError("Missing credentials")
                credentials = decrypt_remote_account_credentials(envelope, settings=settings)
                code = generate_totp(credentials["totp_secret"], timestamp=timestamp)
                state, message = "available", None
            except ValueError:
                # Decryption and validation errors must never expose secret material.
                state, message = "invalid", "凭据未配置或 TOTP 密钥无效，请重新配置账号。"
        items.append(
            TotpCodeItem(
                account_id=account.id,
                display_name=account.display_name,
                account_name=account.login_username or account.display_name,
                enabled=enabled,
                status=state,
                code=code,
                message=message,
            )
        )

    invalid_count = sum(item.status == "invalid" for item in items)
    await write_audit(
        session,
        action="remote_account.totp_generate",
        actor_user_id=actor_user_id,
        target_type="remote_account",
        result="partial" if invalid_count else "success",
        metadata={
            "account_count": len(items),
            "generated_count": sum(item.status == "available" for item in items),
            "invalid_count": invalid_count,
        },
    )
    await session.commit()
    return TotpCodeSnapshot(
        generated_at=generated_at,
        expires_at=expires_at,
        period_seconds=TOTP_PERIOD_SECONDS,
        items=items,
    )
