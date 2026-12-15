package com.rajads.erp.redemption;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Component
@EnableScheduling
@ConditionalOnProperty(prefix="erp.compatibility",name="standalone-auth-enabled",havingValue="false",matchIfMissing=true)
@RequiredArgsConstructor
class MiniGameWorker {
    private final JdbcTemplate db;
    private final PlatformTransactionManager manager;
    private final RedemptionRemoteOperationService operations;
    private final RedemptionDeletionService deletions;
    private final RedemptionCodeIssueRepository issues;
    private final RedemptionCodeBatchRepository batches;
    private final UnifiedRedemptionRemoteExecutorClient client;
    // Bound open remote requests across all markets, including overlapping tasks.
    private static final int PARALLELISM = 20;
    private final ExecutorService pool = Executors.newFixedThreadPool(PARALLELISM);
    private final Semaphore free = new Semaphore(PARALLELISM);
    record Job(String id, long batch, long actor, String kind, LocalDate day, long cursor, String lease, long account, long market) {}
    record Proof(String configuration, String group, String code, long version) {}

    @PreDestroy void close() { pool.shutdown(); }

    @Scheduled(fixedDelay=500)
    void dispatch() {
        for (int i=0; i<PARALLELISM && free.tryAcquire(); i++) {
            boolean dispatched = false;
            try {
                Job job = new TransactionTemplate(manager).execute(s -> claim());
                if (job == null) return;
                pool.submit(() -> {
                    try { execute(job); } finally { free.release(); }
                });
                dispatched = true;
            } finally { if (!dispatched) free.release(); }
        }
    }

    Job claim() {
        // Keep selection and lease reservation atomic across JVM restarts and overlapping schedulers.
        db.update("""
            update erp_compat_game_jobs set state='QUEUED', running_account=null, lease_id=null, request_hash=null
            where state='RUNNING' and lease_until<current_timestamp
            """);
        var candidates = db.query("""
            select j.id,j.batch_id,s.actor_id,j.kind,j.business_day,j.cursor_id,j.account_id,j.market_id
            from erp_compat_game_jobs j join erp_compat_game_schedules s on s.task_id=j.task_id
            where j.state='QUEUED' and j.next_at<=current_timestamp
              and ((j.kind='CREATE' and not s.paused and not exists (
                select 1 from erp_compat_game_jobs blocked where blocked.task_id=j.task_id
                  and blocked.kind='CREATE' and blocked.state='BLOCKED'))
                or (j.kind='CLEANUP' and s.auto_delete and s.authorized_at is not null
                  and exists (select 1 from erp_compat_game_days d where d.task_id=j.task_id
                    and d.business_day=j.business_day and d.state='COMPLETE')))
              and not exists (select 1 from erp_compat_game_jobs busy
                where busy.account_id=j.account_id and busy.state='RUNNING')
              and not exists (select 1 from erp_redemption_claim_leases l
                where l.source_id=concat('game:',j.account_id) and l.expires_at>current_timestamp)
            order by (select count(*) from erp_compat_game_jobs other
                where other.market_id=j.market_id and other.state='RUNNING'),j.next_at,j.id limit 1 for update
            """, (rs,n) -> new Job(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getString(4),
                    rs.getDate(5).toLocalDate(),rs.getLong(6),UUID.randomUUID().toString(),rs.getLong(7),rs.getLong(8)));
        if (candidates.isEmpty()) return null;
        var job = candidates.getFirst();
        // Share the statistics worker's account lease. The primary key also protects
        // the first claim when two services discover the same free account.
        String key = "game:" + job.account();
        var until = Timestamp.from(Instant.now().plusSeconds(420));
        int reserved = db.update("""
            update erp_redemption_claim_leases set token=?,expires_at=?
            where source_id=? and expires_at<=current_timestamp
            """,job.lease(),until,key);
        if (reserved==0 && db.update("""
            insert into erp_redemption_claim_leases(source_id,token,expires_at)
            values(?,?,?) on conflict do nothing
            """,key,job.lease(),until)==0) return null;
        db.update("""
            update erp_compat_game_jobs set state='RUNNING',running_account=account_id,lease_id=?,lease_until=?,request_hash=null where id=?
            """,job.lease(),until,job.id());
        return job;
    }

    void execute(Job job) {
        try {
            new MiniGameExecution(job,db,manager,client).run(() -> step(job));
        } catch (RuntimeException failure) {
            db.update("""
                update erp_compat_game_jobs set state='BLOCKED',running_account=null,request_hash=null,lease_id=null,reason=?
                where id=? and lease_id=? and state='RUNNING'
                """, "CREATE".equals(job.kind()) ? "创建未完成，请核对配置、奖励和权限后再继续" :
                    "清理暂停，请在删除进度中核对，未确认的删除不会重发", job.id(),job.lease());
        } finally {
            db.update("""
                update erp_redemption_claim_leases set expires_at=current_timestamp
                where source_id=? and token=?
                ""","game:" + job.account(),job.lease());
        }
    }

    private void step(Job job) {
        Instant start = Instant.now();
        boolean creating = job.kind().equals("CREATE");
        var batch = batches.findById(job.batch()).orElseThrow();
        batch.requireCreationAllowed();
        if (batch.getRedemptionType()!=RedemptionCodeType.MINI_GAME) throw new IllegalStateException();
        Long id = creating ? db.queryForObject("""
            select min(issue_id) from erp_compat_game_create_items where job_id=? and issue_id>?
            """,Long.class,job.id(),job.cursor()) : db.queryForObject("""
            select min(issue_id) from erp_compat_game_cleanup where job_id=? and issue_id>?
            """,Long.class,job.id(),job.cursor());
        if (id == null || db.update("""
            update erp_compat_game_jobs set issue_id=? where id=? and lease_id=? and state='RUNNING'
            """,id,job.id(),job.lease()) != 1) throw new IllegalStateException();
        var issue = issues.findById(id).orElseThrow();
        if (!batch.getId().equals(issue.getBatchId()) || issue.getRemoteMarketId()!=job.market()
                || !batch.isBackgroundGame()) throw new IllegalStateException();
        boolean skipped = false;
        if (creating) {
            if ("PENDING_CREATION".equals(issue.getWorkflowStatus())) {
                preloadAccount();
                operations.createConfiguration(id,false);
                issue = issues.findById(id).orElseThrow();
            }
            if (!Set.of("CREATED","PUBLISHED","CODE_IMPORTED").contains(issue.getWorkflowStatus())
                    || issue.getRemoteDeletionState()!=null || !RemoteConfigurationIds.isValid(issue.getRemoteConfigurationId())
                    || RemoteConfigurationIds.needsReconciliation(issue)) throw new IllegalStateException();
        } else skipped = cleanup(job,issue);
        int interval = creating ? Math.max(1,Objects.requireNonNullElse(batch.getRemoteCreationIntervalSeconds(),5)) : 1;
        db.update("""
            update erp_compat_game_jobs set state=case when processed+1=total then 'DONE' else 'QUEUED' end,
                running_account=null,cursor_id=?,processed=processed+1,skipped=skipped+?,next_at=?,request_hash=null,lease_id=null
            where id=? and lease_id=? and state='RUNNING'
            """,id,skipped?1:0,Timestamp.from(start.plusSeconds(interval)),job.id(),job.lease());
    }

    // Preload after the local skip checks but before opening the JPA transaction.
    // A full worker pool must not hold connections waiting for a second connection.
    private void preloadAccount() {
        if (client != null) MiniGameExecution.current().registry();
    }

    boolean cleanup(Job job, RedemptionCodeIssue issue) {
        var id = issue.getId();
        if (!job.day().equals(issue.getClaimDate()) || !job.day().isBefore(LocalDate.now(ZoneId.of("Asia/Kolkata"))))
            throw new IllegalStateException();
        if (issue.getReusedFromIssue()!=null || issues.existsByReusedFromIssueId(id)) return true;
        if ("DELETED".equals(issue.getRemoteDeletionState())) return true;
        RedemptionDeletionService.requireAvailable(issue);
        var proof = db.queryForObject("""
            select configuration_id,group_key,game_code,issue_version from erp_compat_game_cleanup
            where issue_id=? and job_id=?
            """,(r,n)->new Proof(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),id,job.id());
        if (proof == null || !proof.configuration().equals(issue.getRemoteConfigurationId())
                || !proof.group().equals(issue.getRemoteGroupKey()) || !proof.code().equals(issue.getGameCode())
                || proof.version()!=issue.getRowVersion() || issue.getCurrentRecovery()!=null
                || issue.getActiveRecovery()!=null || issue.getPendingRecovery()!=null) return true;
        preloadAccount();
        try {
            return deleteVerified(id,proof);
        } catch (com.rajads.erp.shared.ApiException changed) {
            // The first sibling deletion can change the batch version. Refresh the
            // preview only before reservation. Never retry an uncertain write.
            if (!"DELETE_STATE_CHANGED".equals(changed.getCode())) throw changed;
            var fresh = issues.findById(id).orElseThrow();
            RedemptionDeletionService.requireAvailable(fresh);
            if (fresh.getRowVersion()!=proof.version() || issues.existsByReusedFromIssueId(id)) return true;
            return deleteVerified(id,proof);
        }
    }

    private boolean deleteVerified(Long id, Proof proof) {
        var view = deletions.preview(id,proof.version());
        var snapshot = view.parameters();
        if (!"CHECKED".equals(view.status()) || !proof.configuration().equals(view.configurationId())
                || !id.equals(snapshot.ownerId()) || proof.version()!=snapshot.issueVersion()
                || !proof.code().equals(snapshot.code()) || !proof.group().equals(view.remote().path("groupKey").asText())
                || !proof.code().equals(view.remote().path("giftCode").asText())) throw new IllegalStateException();
        if (!snapshot.linkedIssueIds().equals(List.of(id)) || snapshot.sharedBatches().size()!=1) return true;
        var result = deletions.confirm(id,new RedemptionDeletionService.Confirm(view.id(),view.rowVersion(),true,view.configurationId(),false));
        if (!"DELETED".equals(result.status())) throw new IllegalStateException();
        return false;
    }
}
