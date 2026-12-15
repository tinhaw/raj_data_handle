"""One durable settlement per task and India business date."""

from collections import defaultdict
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from sqlalchemy import select, text

from packages.domain.models import (
    ErpCompatibilityIdMap,
    RemoteAccount,
    RemoteAccountCapability,
    SourceConfig,
)
from packages.domain.models.entities import new_uuid
from packages.domain.services.redemption_claim_service import (
    ClaimError,
    day,
    locked_schedule,
    queue_run,
)
from packages.domain.services.remote_account_credentials import credential_envelope_for_account

INDIA = ZoneInfo("Asia/Kolkata")


async def game_accounts(session, source_id, capability):
    """Only live grants from the unified registry, never credentials in the queue."""
    source = await session.get(SourceConfig, source_id, populate_existing=True)
    if not source or not source.enabled or not source.base_url:
        return []
    query = (
        select(RemoteAccount, ErpCompatibilityIdMap.legacy_id)
        .join(ErpCompatibilityIdMap, ErpCompatibilityIdMap.canonical_id == RemoteAccount.id)
        .where(
            ErpCompatibilityIdMap.entity_type == "remote_account",
            ErpCompatibilityIdMap.legacy_id.is_not(None),
            RemoteAccount.source_id == source_id,
            RemoteAccount.enabled.is_(True),
        )
        .order_by(RemoteAccount.is_default.desc(), RemoteAccount.created_at, RemoteAccount.id)
    )
    grants = [capability]
    if capability != "ERP_REDEMPTION_CLAIM_READ":
        grants.append("ERP_REMOTE_CHECK")
    for grant in grants:
        query = query.where(
            select(RemoteAccountCapability.account_id)
            .where(
                RemoteAccountCapability.account_id == RemoteAccount.id,
                RemoteAccountCapability.capability == grant,
                RemoteAccountCapability.enabled.is_(True),
            )
            .exists()
        )
    return [
        (account.id, projection)
        for account, projection in await session.execute(query)
        if credential_envelope_for_account(account=account, source=source) is not None
    ]


async def schedule_games(session, now):
    local = now.astimezone(INDIA)
    yesterday = local.date() - timedelta(days=1)
    rows = (
        await session.execute(
            text("""
        select s.task_id,s.actor_id,min(d.business_day) as due_day
        from erp_compat_game_schedules s join erp_compat_game_days d on d.task_id=s.task_id
        left join erp_redemption_claim_schedules a on a.task_id=s.task_id
        where d.state='WAITING' and a.active_run_id is null
          and (d.business_day<:yesterday or (d.business_day=:yesterday and s.daily_time<=:clock))
        group by s.task_id,s.actor_id order by due_day,s.task_id limit 20
    """),
            {"yesterday": yesterday, "clock": local.strftime("%H:%M")},
        )
    ).all()
    for task, actor, due in rows:
        setting = await locked_schedule(session, task, actor)
        if setting.active_run_id:
            continue
        claimed = await session.execute(
            text("""
            update erp_compat_game_days set state='SYNCING'
            where task_id=:task and business_day=:due and state='WAITING'
        """),
            {"task": task, "due": day(due)},
        )
        if claimed.rowcount == 1:
            run = await queue_run(session, setting, actor, "game_daily")
            await session.execute(
                text("""
                update erp_compat_game_days set run_id=:run
                    where task_id=:task and business_day=:due
            """),
                {"task": task, "due": day(due), "run": run.id},
            )


async def game_scope(session, run_id):
    row = (
        await session.execute(
            text("""
        select d.business_day,s.daily_count from erp_compat_game_days d
        join erp_compat_game_schedules s on s.task_id=d.task_id
        where d.run_id=:run and d.state='SYNCING'
    """),
            {"run": run_id},
        )
    ).one_or_none()
    if not row or day(row.business_day) >= datetime.now(INDIA).date():
        raise ClaimError("统计日期尚未结束或任务已失效。")
    return day(row.business_day), row.daily_count


def select_daily_groups(groups, date, count):
    selected = [g for g in groups if day(g.snapshot["claimDate"]) == date]
    by_source = defaultdict(set)
    identities = set()
    for g in selected:
        snapshot = g.snapshot
        if (
            snapshot["redemptionType"] != "MINI_GAME"
            or not g.configuration_id
            or not g.group_key
            or snapshot["timezone"] != "Asia/Kolkata"
            or len(snapshot["codes"]) != 1
            or day(snapshot["validFrom"]) != date
            or day(snapshot["validTo"]) != date
            or (g.source_id, g.configuration_id) in identities
        ):
            raise ClaimError("小游戏配置缺失、重复或有效期异常，未安排清理。")
        identities.add((g.source_id, g.configuration_id))
        by_source[g.source_id].add(snapshot["codes"][0])
    if (
        len(selected) != 4 * count
        or len(by_source) != 4
        or any(
            len(codes) != count or codes != next(iter(by_source.values()))
            for codes in by_source.values()
        )
    ):
        raise ClaimError("四盘口当日配置不完整或码串不一致，未安排清理。")
    return selected


async def complete_game(session, run):
    """Freeze exactly the verified identities. Publish all four queues atomically or none."""
    date, count = await game_scope(session, run.id)
    args = {"task": run.task_id, "date": date, "run": run.id, "start": run.started_at}
    suffix = " for update" if session.get_bind().dialect.name == "postgresql" else ""
    setting = (
        await session.execute(
            text(
                """
        select auto_delete,authorized_at from erp_compat_game_schedules where task_id=:task
    """
                + suffix
            ),
            args,
        )
    ).one()
    rows = (
        (
            await session.execute(
                text("""
        select i.id,i.batch_id,i.remote_market_id,i.game_code,i.remote_configuration_id,
               i.remote_group_key,i.row_version,g.source_id,g.account_projection_id,
               r.uid,r.claim_date,r.code
        from erp_compat_redemption_code_batches b
        join erp_compat_redemption_code_issues i on i.batch_id=b.id
        join erp_compat_game_create_items ci on ci.issue_id=i.id
        join erp_compat_game_jobs original on original.id=ci.job_id and original.task_id=b.task_id
          and original.batch_id=b.id and original.market_id=i.remote_market_id
          and original.kind='CREATE'
        join erp_redemption_claim_groups g on g.task_id=b.task_id and g.issue_id=i.id
          and g.batch_id=b.id and g.configuration_id=i.remote_configuration_id
          and g.group_key=i.remote_group_key and g.account_projection_id=b.remote_connection_id
        left join erp_redemption_claim_records r on r.group_id=g.id
        where b.task_id=:task and i.claim_date=:date and b.redemption_type='MINI_GAME'
          and i.remote_deletion_state is null and g.last_error is null
          and g.last_succeeded_at>=:start
          and i.workflow_status in ('CREATED','PUBLISHED','CODE_IMPORTED')
    """),
                args,
            )
        )
        .mappings()
        .all()
    )
    claims = 0
    users = set()
    batches = defaultdict(list)
    for row in rows:
        batches[(row.batch_id, row.remote_market_id)].append(row)
        if row.uid is not None:
            claims += 1
            users.add((row.source_id, row.uid))
            if row.code != row.game_code or day(row.claim_date) != date:
                raise ClaimError("领取明细与当日码串不一致，已停止清理。")
    if (
        len(batches) != 4
        or len({r.remote_market_id for r in rows}) != 4
        or len({r.id for r in rows}) != 4 * count
        or any(not r.game_code for r in rows)
        or any(len({r.game_code for r in items}) != count for items in batches.values())
        or len({r.game_code for r in rows}) != count
        or any(len(items) != count for items in batches.values())
        or run.progress["completedGroups"] != 4 * count
        or run.progress["records"] != claims
    ):
        raise ClaimError("统计未覆盖全部当日配置或存在重复领取，未安排清理。")
    await session.execute(
        text("""
        update erp_compat_game_days set state='COMPLETE',claims=:claims,users_count=:users
        where run_id=:run and state='SYNCING'
    """),
        {**args, "claims": claims, "users": len(users)},
    )
    if not setting.auto_delete or setting.authorized_at is None:
        return
    for (batch, market), items in batches.items():
        eligible = await game_accounts(session, items[0].source_id, "ERP_REDEMPTION_DELETE")
        # Without a grant retain a visible blocked job. No deletion is authorized by
        # this placeholder. Resume still requires both live grants on the bound account.
        accounts = [legacy for _, legacy in eligible[:count]] or [items[0].account_projection_id]
        ordered = sorted(items, key=lambda item: item.id)
        for index, account in enumerate(accounts):
            assigned = ordered[index :: len(accounts)]
            job = new_uuid()
            await session.execute(
                text("""
                    insert into erp_compat_game_jobs
                        (id,task_id,batch_id,market_id,business_day,kind,total,account_id,state,reason)
                    values(:id,:task,:batch,:market,:date,'CLEANUP',:total,:account,:state,:reason)
                """),
                {
                    **args,
                    "id": job,
                    "batch": batch,
                    "market": market,
                    "total": len(assigned),
                    "account": account,
                    "state": "QUEUED" if eligible else "BLOCKED",
                    "reason": None
                    if eligible
                    else "当前盘口没有同时获配置读取和删除授权的可用账号",
                },
            )
            await session.execute(
                text("""
                    insert into erp_compat_game_cleanup
                        (issue_id,job_id,configuration_id,group_key,issue_version,game_code)
                    values(:issue,:job,:config,:group_key,:version,:code)
                """),
                [
                    {
                        "issue": r.id,
                        "job": job,
                        "config": r.remote_configuration_id,
                        "group_key": r.remote_group_key,
                        "version": r.row_version,
                        "code": r.game_code,
                    }
                    for r in assigned
                ],
            )
