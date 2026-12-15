package com.rajads.erp.redemption;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajads.erp.audit.AuditLog;
import com.rajads.erp.shared.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercise a full-size four-market task without any remote requests. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redemption_task_page;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF"
})
@Transactional
class RedemptionTaskPageTest {
    @Autowired private EntityManager entityManager;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private RedemptionService service;
    @Autowired private RedemptionTaskDeletionService taskDeletions;
    @Autowired private ObjectMapper mapper;
    @Autowired private RedemptionRemoteOperationService operations;

    @Test void largeStoppedTaskUsesBoundedReadsAndBlocksStaleRetries() throws Exception {
        String prefix = "test";
        LocalDate date = LocalDate.of(2026, 12, 15);
        var task = new RedemptionCodeTask();
        task.setGroupingKey("isolated-task");
        task.setTaskDate(date);
        task.setDailySequence(1);
        task.setCreatedByUsername(prefix);
        entityManager.persist(task);
        var batches = new ArrayList<Long>();
        for (int index = 0; index < 4; index++) {
            var campaign = new RedemptionCampaign();
            campaign.setCode(prefix + "-" + index);
            campaign.setName("List query fixture");
            entityManager.persist(campaign);
            RedemptionCampaignTier first = null;
            for (int sort : List.of(2, 1, 0)) {
                var tier = new RedemptionCampaignTier();
                tier.setCampaignId(campaign.getId());
                tier.setDisplayName(List.of("first", "second", "third").get(sort));
                tier.setMinDepositAmount(BigDecimal.valueOf(sort));
                tier.setBonusAmount(BigDecimal.ONE);
                tier.setBonusMaxAmount(BigDecimal.ONE);
                tier.setSortOrder(sort);
                entityManager.persist(tier);
                first = tier;
            }
            var batch = new RedemptionCodeBatch();
            batch.setCampaignId(campaign.getId());
            batch.setTaskId(task.getId());
            batch.setSubtaskDate(date);
            batch.setSubtaskDailySequence(index + 1);
            batch.setClaimDateFrom(date);
            batch.setClaimDateTo(date);
            batch.setRedemptionType(RedemptionCodeType.MINI_GAME);
            batch.setLookbackDays(7);
            batch.setExpectedCodeCount(5000);
            entityManager.persist(batch);
            batches.add(batch.getId());
            for (int offset = 0; offset < 5000; offset++) {
                var issue = new RedemptionCodeIssue();
                issue.setCampaignId(campaign.getId());
                issue.setRemoteMarketId(11L + index);
                issue.setCampaignTierId(first.getId());
                issue.setBatchId(batch.getId());
                issue.setClaimDate(date);
                issue.setDepositWindowStart(date.minusDays(7));
                issue.setDepositWindowEnd(date.minusDays(1));
                issue.setMinDepositAmount(BigDecimal.ZERO);
                issue.setBonusAmount(BigDecimal.ONE);
                issue.setBonusMaxAmount(BigDecimal.ONE);
                issue.setRemoteRequestId(UUID.randomUUID().toString());

                issue.setGameCode("1215raj" + (offset + 1000));
                issue.setRemoteLabelIdsJson("[]");
                issue.setTierName("全部用户");
                if (index == 0 && offset < 61) {
                    issue.setWorkflowStatus("CREATED");
                    issue.setRemoteConfigurationId(String.valueOf(5000 + offset));
                    issue.setRemoteGroupKey(UUID.randomUUID().toString());
                } else {
                    issue.setState("FAILED");
                    issue.setWorkflowStatus("FAILED");
                    issue.setRemoteError("未提交远端创建。");
                }
                entityManager.persist(issue);
            }
        }

        entityManager.flush();
        entityManager.clear();
        var taskId = task.getId();
        var first = batches.getFirst();
        assertThat(service.taskIssues(taskId, first, 1, 50, date, "FAILED", null).total()).isEqualTo(4939);
        var stop = new AuditLog();
        stop.setAction("REDEMPTION_CREATION_STOPPED");
        stop.setEntityType("REDEMPTION_CODE_TASK");
        stop.setEntityId(task.getId().toString());
        entityManager.persist(stop);
        entityManager.flush();
        entityManager.clear();
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var summary = service.taskSummary(taskId);
        var page = service.taskIssues(taskId, first, 1, 50, null, null, null);
        var json = mapper.copy().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        int bytes = json.writeValueAsBytes(summary).length + json.writeValueAsBytes(page).length;
        System.out.printf("Task first page: statements=%d collections=%d bytes=%d entities=%d%n",
                stats.getPrepareStatementCount(), stats.getCollectionFetchCount(), bytes, stats.getEntityLoadCount());
        assertThat(stats.getCollectionFetchCount()).isZero();
        assertThat(stats.getPrepareStatementCount()).isLessThanOrEqualTo(15);
        assertThat(stats.getEntityLoadCount()).isLessThan(100);
        assertThat(bytes).isLessThan(100_000);
        assertThat(summary.batches()).hasSize(4).allSatisfy(b -> {
            assertThat(b.batch().status()).isEqualTo("STOPPED");
            assertThat(b.issueSummaries().stream().mapToInt(RedemptionDtos.IssueSummaryResponse::count).sum()).isEqualTo(5000);
        });
        assertThat(summary.batches().getFirst().batch().createdCount()).isEqualTo(61);
        assertThat(page.total()).isEqualTo(5000);
        assertThat(page.issues()).hasSize(50).allMatch(row -> row.workflowStatus().equals("CREATED"));
        var next = service.taskIssues(taskId, first, 2, 50, null, null, null);
        assertThat(next.issues().getFirst().id()).isGreaterThan(page.issues().getLast().id());
        assertThat(next.issues().get(11).workflowStatus()).isEqualTo("STOPPED");
        assertThat(service.taskIssues(taskId, first, 1, 50, date, "CREATED", "5060").total()).isOne();
        assertThat(service.taskIssues(taskId, first, 1, 50, date, null, "小游戏1215").total()).isEqualTo(5000);
        assertThat(service.taskIssues(taskId, first, 1, 50, date, "STOPPED", "全部用户").total()).isEqualTo(4939);
        assertThat(service.taskIssues(taskId, first, 1, 50, date, "FAILED", null).total()).isZero();
        assertThat(service.taskIssues(taskId, batches.getLast(), 100, 50, null, null, null).issues())
                .hasSize(50).allMatch(i -> i.batchId().equals(batches.getLast()));
        // Simulate a preflight started while creation was still active, before the final 42 IDs arrived.
        var created = entityManager.createQuery("""
                select i from RedemptionCodeIssue i where i.batchId=:batch and i.workflowStatus='CREATED' order by i.id
                """, RedemptionCodeIssue.class).setParameter("batch", first).getResultList();
        for (int i = 19; i < 61; i++) created.get(i).setRemoteConfigurationId(null);
        entityManager.flush();
        var old = taskDeletions.preview(taskId);
        assertThat(old.counts().skipped()).isEqualTo(19981);
        assertThat(old.items()).hasSize(19);
        // Legacy plans persisted placeholder rows in addition to the frozen task scope.
        var legacy = entityManager.find(RedemptionTaskDeletion.class, old.id());
        var entries = mapper.createArrayNode();
        entries.addObject().put("issueId", created.get(19).getId()).put("status", "SKIPPED").putArray("sharedTasks");
        entries.addAll((com.fasterxml.jackson.databind.node.ArrayNode)mapper.readTree(legacy.getItemsJson()));
        legacy.setItemsJson(entries.toString());
        for (int i = 19; i < 61; i++) created.get(i).setRemoteConfigurationId(String.valueOf(5000 + i));
        entityManager.flush();
        entityManager.clear();
        stats.clear();
        var stale = taskDeletions.latest(taskId);
        assertThat(stale.scopeChanged()).isTrue();
        assertThat(stale.items()).hasSize(19);
        var current = taskDeletions.restartPreview(taskId, stale.id(), stale.rowVersion());
        assertThat(current.status()).isEqualTo("CHECKING");
        assertThat(current.counts().skipped()).isEqualTo(19939);
        assertThat(current.counts().total()).isEqualTo(61);
        assertThat(current.counts().checked()).isZero();
        assertThat(current.page(1, false).items()).hasSize(50);
        assertThat(current.page(2, false).items()).hasSize(11);
        assertThat(current.page(2, false).items().getFirst().configurationId()).isEqualTo("5050");
        assertThat(current.items()).noneMatch(i -> "SKIPPED".equals(i.status()));
        assertThat(stats.getEntityLoadCount()).isLessThan(50);
        int deletionBytes = json.writeValueAsBytes(current.page(1, false)).length;
        System.out.printf("Deletion preflight: valid=%d skipped=%d bytes=%d entities=%d%n", current.counts().total(),
                current.counts().skipped(), deletionBytes, stats.getEntityLoadCount());
        assertThat(deletionBytes).isLessThan(20_000);
        assertThat(taskDeletions.get(taskId, stale.id()).status()).isEqualTo("STOPPED");
        assertThatThrownBy(() -> service.taskIssues(taskId + 1, first, 1, 50, null, null, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.taskIssues(taskId, first, 1, 201, null, null, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> operations.createConfiguration(next.issues().getLast().id(), true))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("REDEMPTION_CREATION_STOPPED"));
    }
}
