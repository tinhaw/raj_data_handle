"""Narrow bridge for a single leased mini-game action. No browser session is retained."""

import hashlib
import json
from datetime import datetime
from zoneinfo import ZoneInfo

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import ValidationError
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

from apps.api.routers.remote_accounts import get_compatibility_remote_registry
from packages.common.database import get_db_session
from packages.common.settings import get_settings
from packages.domain.schemas.remote_account import (
    ErpCompatibilityRemoteCreateRequest,
    ErpCompatibilityRemoteCreateResponse,
    ErpCompatibilityRemoteDeleteRequest,
    ErpCompatibilityRemoteReuseCheckRequest,
)
from packages.domain.services.erp_access_service import (
    ERP_PERMISSION_REDEMPTION_GENERATE,
    ERP_PERMISSION_REDEMPTION_MANAGE,
    user_has_erp_permission,
)
from packages.domain.services.erp_compatibility_redemption_delete_service import (
    operate_compatibility_deletion,
)
from packages.domain.services.erp_compatibility_redemption_remote_service import (
    ErpCompatibilityRemoteExecutionError,
    check_compatibility_remote_reuse,
    execute_compatibility_remote_create,
)
from packages.domain.services.redemption_claim_service import ClaimError, authorize, day

router = APIRouter(prefix="/erp/remote-accounts/compatibility-redemption")


def denied():
    return HTTPException(status_code=403, detail="后台任务授权已失效或目标配置已变更")


async def consume_step(session, raw: bytes):
    data = json.loads(raw)
    if not isinstance(data, dict) or not isinstance(data.get("job"), str):
        raise denied()
    args = {"id": data["job"], "digest": hashlib.sha256(raw).hexdigest()}
    consumed = await session.execute(
        text("""
        update erp_compat_game_jobs set request_hash=null
        where id=:id and request_hash=:digest and state='RUNNING'
          and lease_until>current_timestamp
    """),
        args,
    )
    if consumed.rowcount != 1:
        raise denied()
    # Commit before any external I/O. Timeouts and rollbacks can never restore the grant.
    await session.commit()
    row = (
        (
            await session.execute(
                text("""
        select s.actor_id,s.auto_delete,s.authorized_at,s.paused,j.kind,j.business_day,
               i.id,i.game_code,i.claim_date,i.remote_configuration_id,i.remote_group_key,
               i.remote_deletion_state,i.workflow_status,j.account_id,ci.issue_id as create_item,
               c.configuration_id,c.group_key,c.game_code as approved_code,d.state as stats_state,
               i.reused_from_issue_id,i.row_version,c.issue_version,
               exists(select 1 from erp_compat_redemption_code_issues link
                      where link.reused_from_issue_id=i.id) as shared
        from erp_compat_game_jobs j join erp_compat_game_schedules s on s.task_id=j.task_id
        join erp_compat_redemption_code_batches b on b.id=j.batch_id and b.task_id=j.task_id
        join erp_compat_redemption_code_issues i on i.id=j.issue_id and i.batch_id=b.id
            and i.remote_market_id=j.market_id
        join erp_compatibility_id_maps m on m.entity_type='source' and m.legacy_id=j.market_id
        join erp_compatibility_id_maps a on a.entity_type='remote_account'
            and a.legacy_id=j.account_id
        join remote_accounts account on account.id=a.canonical_id
            and account.source_id=m.canonical_id and account.enabled
        join source_configs src on src.source_id=account.source_id and src.enabled
        join remote_account_capabilities rc on rc.account_id=account.id
            and rc.capability='ERP_REMOTE_CHECK' and rc.enabled
        join remote_account_capabilities op on op.account_id=account.id and op.enabled
            and op.capability=case when j.kind='CREATE' then 'ERP_REDEMPTION_CREATE'
                else 'ERP_REDEMPTION_DELETE' end
        left join erp_compat_game_create_items ci on ci.job_id=j.id and ci.issue_id=i.id
        left join erp_compat_game_days d on d.task_id=s.task_id and d.business_day=j.business_day
        left join erp_compat_game_cleanup c on c.job_id=j.id and c.issue_id=i.id
        where j.id=:id and j.running_account=j.account_id and j.state='RUNNING'
          and j.lease_until>current_timestamp
          and b.redemption_type='MINI_GAME'
          and b.valid_from_day_offset=0 and b.valid_to_day_offset=0
          and not exists (select 1 from erp_compat_audit_logs a
              where a.entity_type='REDEMPTION_CODE_TASK'
              and a.action='REDEMPTION_CREATION_STOPPED'
              and a.entity_id=cast(s.task_id as varchar(40)))
    """),
                args,
            )
        )
        .mappings()
        .one_or_none()
    )
    if not row:
        raise denied()
    action, payload = data.get("action"), data.get("payload")
    if not isinstance(payload, dict) or row.reused_from_issue_id is not None:
        raise denied()
    if action != "/registry" and (
        payload.get("account_id") != row.account_id or payload.get("issue_id") != row.id
    ):
        raise denied()
    if row.kind == "CREATE":
        if not row.create_item or action not in ("/create", "/reuse-check", "/registry"):
            raise denied()
        if action == "/create" and (
            row.paused
            or row.workflow_status != "CREATING_REMOTE"
            or row.remote_configuration_id
            or payload.get("gift_code") != row.game_code
        ):
            raise denied()
        if (
            action == "/reuse-check"
            and payload.get("remote_configuration_id") != row.remote_configuration_id
        ):
            raise denied()
    elif row.kind == "CLEANUP":
        if (
            action
            not in ("/registry", "/deletion/preview", "/deletion/permission", "/deletion/execute")
            or not row.auto_delete
            or not row.authorized_at
            or row.stats_state != "COMPLETE"
            or row.shared
            or not row.configuration_id
            or row.configuration_id != row.remote_configuration_id
            or row.group_key != row.remote_group_key
            or row.approved_code != row.game_code
            or row.business_day != row.claim_date
            or day(row.claim_date) >= datetime.now(ZoneInfo("Asia/Kolkata")).date()
            or (
                action != "/registry"
                and payload.get("remote_configuration_id") != row.configuration_id
            )
            or (action == "/deletion/execute" and row.remote_deletion_state != "DELETING")
            or row.row_version != row.issue_version + int(action == "/deletion/execute")
        ):
            raise denied()
    else:
        raise denied()
    await authorize(session, row.actor_id, sync=row.kind == "CLEANUP")
    for permission in (ERP_PERMISSION_REDEMPTION_GENERATE, ERP_PERMISSION_REDEMPTION_MANAGE):
        if not await user_has_erp_permission(session, user_id=row.actor_id, permission=permission):
            raise denied()
    return row.actor_id, action, payload


@router.post("/mini-game-step", include_in_schema=False)
async def mini_game_step(request: Request, session: AsyncSession = Depends(get_db_session)):
    try:
        actor, action, payload = await consume_step(session, await request.body())
        kwargs = {"actor_user_id": actor, "settings": get_settings()}
        if action == "/registry":
            return await get_compatibility_remote_registry(session=session)
        if action == "/create":
            result = await execute_compatibility_remote_create(
                session,
                payload=ErpCompatibilityRemoteCreateRequest.model_validate(payload),
                **kwargs,
            )
            return ErpCompatibilityRemoteCreateResponse(
                remote_configuration_id=result.remote_configuration_id,
                remote_group_key=result.remote_group_key,
                remote_request_id=result.remote_request_id,
            )
        if action == "/reuse-check":
            return await check_compatibility_remote_reuse(
                session,
                payload=ErpCompatibilityRemoteReuseCheckRequest.model_validate(payload),
                **kwargs,
            )
        return await operate_compatibility_deletion(
            session,
            payload=ErpCompatibilityRemoteDeleteRequest.model_validate(payload),
            operation=action.split("/")[-1],
            **kwargs,
        )
    except ErpCompatibilityRemoteExecutionError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except (ClaimError, ValidationError, ValueError) as exc:
        raise denied() from exc
