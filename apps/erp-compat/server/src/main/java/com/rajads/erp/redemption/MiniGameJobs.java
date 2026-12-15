package com.rajads.erp.redemption;

import com.rajads.erp.audit.AuditService;
import com.rajads.erp.identity.CurrentUser;
import com.rajads.erp.shared.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1/redemption-campaigns")
@RequiredArgsConstructor
public class MiniGameJobs {
    private final RedemptionService redemption;
    private final CurrentUser user;
    private final RedemptionRemoteDirectory directory;
    private final AuditService audit;
    private final JdbcTemplate db;
    private final jakarta.persistence.EntityManager em;
    private static final String MANAGE = "hasAuthority('REDEMPTION_MANAGE') and hasAuthority('REDEMPTION_GENERATE')";
    private static final String STATS = MANAGE + " and hasAuthority('REDEMPTION_STATS_SYNC')";
    private static final String CLOCK = "([01][0-9]|2[0-3]):[0-5][0-9]";

    record Start(@Valid @NotNull MiniGameCodes.Create plan,
                 @NotNull @Pattern(regexp=CLOCK) String dailyTime,
                 boolean autoDelete, boolean cleanupConfirmed) {}
    record Settings(@NotNull @Pattern(regexp=CLOCK) String dailyTime, boolean autoDelete, int revision) {}

    @PostMapping("/groups/mini-game/background")
    @PreAuthorize(STATS)
    @Transactional
    public Long start(@Valid @RequestBody Start request) {
        if (request.autoDelete() != request.cleanupConfirmed())
            throw ApiException.badRequest("GAME_AUTHORIZATION", "自动清理须在创建时单独确认授权");
        long actor = user.require().id();
        var ids = redemption.createGame(request.plan());
        em.flush();
        Long task = db.queryForObject("select task_id from erp_compat_redemption_code_batches where id=?", Long.class, ids.getFirst());
        db.update("""
            insert into erp_compat_game_schedules(task_id,actor_id,daily_time,daily_count,auto_delete,authorized_at)
            values(?,?,?,?,?,?)
            """, task, actor, request.dailyTime(), request.plan().dailyCount(), request.autoDelete(),
                request.cleanupConfirmed() ? Timestamp.from(Instant.now()) : null);
        for (var day : request.plan().codes().keySet())
            db.update("insert into erp_compat_game_days(task_id,business_day) values(?,?)", task, day);
        for (int n = 0; n < ids.size(); n++) {
            var group = request.plan().groups().get(n);
            var accounts = directory.gameCreators(group.remoteMarketId());
            if (accounts.isEmpty()) throw ApiException.conflict("GAME_CREATOR_REQUIRED",
                    "每个盘口至少需要一个已启用且同时具备创建和远端配置核验能力的账号");
            enqueueCreators(task, ids.get(n), group.remoteMarketId(), group.claimDateFrom(),
                    request.plan().dailyCount() * request.plan().codes().size(), accounts);
        }
        log(task, "START", Map.of("dailyTime", request.dailyTime(), "cleanupConfirmed", request.cleanupConfirmed(), "batches", ids));
        return task;
    }

    // The assignment is frozen before any remote call. A resumed lane cannot pick up a
    // sibling's issue, even if the registry order or account grants subsequently change.
    void enqueueCreators(long task, long batch, long market, java.time.LocalDate firstDay,
                         int total, List<Long> accounts) {
        int width = Math.min(total, accounts.size());
        var jobs = new ArrayList<String>();
        for (int lane=0; lane<width; lane++) {
            String job = UUID.randomUUID().toString();
            jobs.add(job);
            db.update("""
                insert into erp_compat_game_jobs(id,task_id,batch_id,market_id,business_day,kind,total,account_id)
                values(?,?,?,?,?,'CREATE',?,?)
                """,job,task,batch,market,firstDay,(total+width-1-lane)/width,accounts.get(lane));
        }
        var issues = db.queryForList("""
            select id from erp_compat_redemption_code_issues where batch_id=? order by claim_date,id
            """,Long.class,batch);
        if (issues.size()!=total) throw ApiException.conflict("GAME_SCOPE", "小游戏批次的配置数量已变化");
        var assignments = new ArrayList<Object[]>(total);
        for (int i=0; i<total; i++) assignments.add(new Object[]{issues.get(i),jobs.get(i%width)});
        db.batchUpdate("insert into erp_compat_game_create_items(issue_id,job_id) values(?,?)",assignments);
    }

    @GetMapping("/tasks/{id}/game-jobs")
    @PreAuthorize("hasAuthority('REDEMPTION_VIEW')")
    public Map<String,Object> status(@PathVariable long id) {
        var rows = db.queryForList("""
            select daily_time,auto_delete,authorized_at is not null as authorized,paused,revision
            from erp_compat_game_schedules where task_id=?
            """, id);
        if (rows.isEmpty()) return Map.of("managed", false);
        var jobs = db.queryForList("""
            select batch_id,market_id,account_id,kind,business_day,state,total,processed,skipped,reason,issue_id
            from erp_compat_game_jobs where task_id=? order by kind desc,business_day desc,batch_id
            """, id);
        var days = db.queryForList("""
            select business_day,state,claims,users_count from erp_compat_game_days
            where task_id=? order by business_day desc
            """, id);
        return Map.of("managed",true,"schedule",rows.getFirst(),"days",days,"jobs",jobs);
    }

    @PostMapping("/tasks/{id}/game-jobs/settings")
    @PreAuthorize(STATS)
    @Transactional
    public void settings(@PathVariable long id, @Valid @RequestBody Settings settings) {
        int count = db.update("""
            update erp_compat_game_schedules set daily_time=?,auto_delete=?,revision=revision+1
            where task_id=? and revision=? and (authorized_at is not null or ?=false)
            """, settings.dailyTime(), settings.autoDelete(), id, settings.revision(), settings.autoDelete());
        if (count != 1) throw ApiException.conflict("GAME_SETTINGS", "设置已变化，或创建时未授权自动清理");
        if (!settings.autoDelete())
            db.update("""
                update erp_compat_game_jobs set state='CANCELLED',running_account=null,request_hash=null
                where task_id=? and kind='CLEANUP' and state in ('QUEUED','BLOCKED','RUNNING')
                """, id);
        log(id, "SETTINGS", settings);
    }

    @PostMapping("/tasks/{id}/game-jobs/{command:pause|resume|retry-stats|resume-cleanup}")
    @PreAuthorize(STATS)
    @Transactional
    public void control(@PathVariable long id, @PathVariable String command) {
        if (command.equals("retry-stats")) {
            db.update("update erp_compat_game_days set state='WAITING',run_id=null where task_id=? and state='FAILED'", id);
        } else if (command.equals("resume-cleanup")) {
            // Only return to the original cursor. An outstanding DELETING/UNKNOWN
            // reservation fails the worker guard and can never result in a new POST.
            db.update("""
                update erp_compat_game_jobs set state='QUEUED',reason=null
                where task_id=? and kind='CLEANUP' and state='BLOCKED'
                and exists (select 1 from erp_compat_game_schedules s
                    where s.task_id=? and s.auto_delete and s.authorized_at is not null)
                """,id,id);
        } else {
            boolean pause = command.equals("pause");
            db.update("update erp_compat_game_schedules set paused=? where task_id=?", pause, id);
            if (!pause) db.update("""
                update erp_compat_game_jobs set state='QUEUED',reason=null
                where task_id=? and kind='CREATE' and state='BLOCKED'
                """, id);
        }
        log(id, command.toUpperCase(Locale.ROOT), Map.of());
    }

    private void log(Long id, String event, Object data) {
        audit.record("GAME_" + event, "REDEMPTION_CODE_TASK", id.toString(), null, null, data);
    }
}
