package com.rajads.erp.redemption;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MiniGameParallelTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
    private final TransactionTemplate tx = new TransactionTemplate(manager);
    private final RedemptionCodeBatchRepository batches = mock(RedemptionCodeBatchRepository.class);
    private final RedemptionCodeIssueRepository issues = mock(RedemptionCodeIssueRepository.class);
    private final RedemptionRemoteOperationService operations = mock(RedemptionRemoteOperationService.class);
    private final RedemptionDeletionService deletions = mock(RedemptionDeletionService.class);
    private final UnifiedRedemptionRemoteExecutorClient client = mock(UnifiedRedemptionRemoteExecutorClient.class);
    private final MiniGameWorker worker = new MiniGameWorker(db,manager,operations,deletions,issues,batches,client);
    private final LocalDate day = LocalDate.of(2020,12,15);
    private final CompatibilityRedemptionRemoteDirectory directory =
            new CompatibilityRedemptionRemoteDirectory(null,"test");

    private CompatibilityRemoteRegistry.Connection account(long id, long market, boolean create, boolean delete) {
        var c = mock(CompatibilityRemoteRegistry.Connection.class);
        when(c.id()).thenReturn(id);
        when(c.marketId()).thenReturn(market);
        when(c.enabled()).thenReturn(true);
        when(c.marketEnabled()).thenReturn(true);
        when(c.hasPassword()).thenReturn(true);
        when(c.capabilities()).thenReturn(Map.of("ERP_REMOTE_CHECK",true,
                "ERP_REDEMPTION_CREATE",create,"ERP_REDEMPTION_DELETE",delete));
        return c;
    }

    private void setup(boolean creating) {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V40__game_jobs.sql")).execute(source);
        db.execute("create table erp_compat_redemption_code_issues(id bigint primary key,batch_id bigint,claim_date date)");
        db.update("""
            insert into erp_compat_game_schedules(task_id,actor_id,daily_time,daily_count,auto_delete,authorized_at)
            values(1,1,'00:00',5,true,current_timestamp)
            """);
        db.update("insert into erp_compat_game_days(task_id,business_day,state) values(1,?,'COMPLETE')",day);
        var batch = mock(RedemptionCodeBatch.class);
        when(batch.getId()).thenReturn(1L);
        when(batch.getRedemptionType()).thenReturn(RedemptionCodeType.MINI_GAME);
        when(batch.isBackgroundGame()).thenReturn(true);
        when(batches.findById(1L)).thenReturn(Optional.of(batch));
        var accounts = List.of(account(10,1,creating,!creating),account(20,1,creating,!creating),
                account(30,2,true,true),account(40,1,false,false));
        when(client.gameRegistry()).thenReturn(new CompatibilityRemoteRegistry(List.of(),accounts));
        for (long id=1;id<=5;id++) {
            db.update("insert into erp_compat_redemption_code_issues values(?,1,?)",id,day);
            var issue = new RedemptionCodeIssue();
            issue.setId(id); issue.setBatchId(1L); issue.setRemoteMarketId(1L); issue.setClaimDate(day);
            issue.setRowVersion(1L); issue.setGameCode("1215rajg100"+id);
            issue.setRemoteGroupKey("group"+id);
            if (!creating) issue.setRemoteConfigurationId(""+id);
            when(issues.findById(id)).thenReturn(Optional.of(issue));
        }
        if (creating) {
            var jobs = new MiniGameJobs(null,null,directory,null,db,null);
            jobs.enqueueCreators(1,1,1,day,5,List.of(10L,20L));
        } else {
            for (int i=0;i<2;i++) {
                db.update("""
                    insert into erp_compat_game_jobs(id,task_id,batch_id,market_id,business_day,kind,total,account_id)
                    values(?,1,1,1,?,'CLEANUP',1,?)
                    ""","delete-"+i,day,(i+1)*10);
                db.update("""
                    insert into erp_compat_game_cleanup(issue_id,job_id,configuration_id,group_key,issue_version,game_code)
                    values(?,?,?,?,1,?)
                    """,i+1,"delete-"+i,""+(i+1),"group"+(i+1),"1215rajg100"+(i+1));
            }
        }
    }

    private void runPair() throws Exception {
        var a = tx.execute(s -> worker.claim());
        var b = tx.execute(s -> worker.claim());
        assertThat(a.market()).isEqualTo(b.market());
        assertThat(a.account()).isNotEqualTo(b.account());
        assertThat(tx.execute(s -> worker.claim())==null).isTrue();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var f = threads.submit(() -> worker.execute(a));
            var g = threads.submit(() -> worker.execute(b));
            f.get(10,TimeUnit.SECONDS);
            g.get(10,TimeUnit.SECONDS);
        } finally { worker.close(); }
        assertThat(db.queryForObject("select sum(processed) from erp_compat_game_jobs", Integer.class)).isEqualTo(2);
    }

    @Test void sameMarketCreatorsOverlapWithDistinctWorkAndStableRouting() throws Exception {
        setup(true);
        var gate = new CyclicBarrier(2);
        var assigned = new ConcurrentHashMap<Long,Long>();
        when(operations.createConfiguration(anyLong(),eq(false))).thenAnswer(call -> {
            Long id = call.getArgument(0);
            long account = directory.requireEnabled(10L).id();
            assigned.put(id,account);
            gate.await(4,TimeUnit.SECONDS);
            var issue = issues.findById(id).orElseThrow();
            issue.setWorkflowStatus("CREATED");
            issue.setRemoteConfigurationId(id.toString());
            return 1L;
        });
        runPair();
        assertThat(assigned).containsExactlyInAnyOrderEntriesOf(Map.of(1L,10L,2L,20L));
        assertThat(db.queryForList("""
            select j.account_id from erp_compat_game_create_items i join erp_compat_game_jobs j on j.id=i.job_id
            order by i.issue_id
            """,Long.class)).containsExactly(10L,20L,10L,20L,10L);
    }

    @Test void deleteOnlyAccountsCanCleanSeparateApprovedIssuesConcurrently() throws Exception {
        setup(false);
        var gate = new CyclicBarrier(2);
        var assigned = new ConcurrentHashMap<Long,Long>();
        when(deletions.preview(anyLong(),eq(1L))).thenAnswer(call -> {
            Long id = call.getArgument(0);
            long account = directory.requireEnabled(10L).id();
            var snapshot = mock(RedemptionRecoveryService.Snapshot.class);
            when(snapshot.ownerId()).thenReturn(id);
            when(snapshot.issueVersion()).thenReturn(1L);
            when(snapshot.code()).thenReturn("1215rajg100"+id);
            when(snapshot.accountId()).thenReturn(account);
            when(snapshot.linkedIssueIds()).thenReturn(List.of(id));
            when(snapshot.sharedBatches()).thenReturn(List.of(new RedemptionRecoveryService.BatchVersion(1L,1L)));
            var result = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                    .put("groupKey","group"+id).put("giftCode",snapshot.code());
            return new RedemptionDeletionService.View(id,1L,"CHECKED",id.toString(),snapshot,result,null,null);
        });
        when(deletions.confirm(anyLong(),any())).thenAnswer(call -> {
            Long id = call.getArgument(0);
            assigned.put(id,directory.requireEnabled(10L).id());
            gate.await(4,TimeUnit.SECONDS);
            return new RedemptionDeletionService.View(id,2L,"DELETED",id.toString(),null,null,null,null);
        });
        runPair();
        assertThat(assigned).containsExactlyInAnyOrderEntriesOf(Map.of(1L,10L,2L,20L));
    }

    @Test void statisticsLeaseExcludesOnlyThatAccount() {
        setup(true);
        db.update("""
            insert into erp_redemption_claim_leases(source_id,token,expires_at)
            values('game:10','reader',timestamp '2099-01-01 00:00:00')
            """);
        try {
            assertThat(tx.execute(s -> worker.claim()).account()).isEqualTo(20L);
            assertThat(tx.execute(s -> worker.claim())==null).isTrue();
        } finally { worker.close(); }
    }
}
