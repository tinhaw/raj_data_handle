package com.rajads.erp.redemption;

import com.rajads.erp.shared.ApiException;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/** Read-only task queries. The paged query never fetch-joins a collection. */
final class RedemptionTaskReadModel {
    private RedemptionTaskReadModel() { }

    record Fact(Long batchId, String state, String workflow, String error, String labels, String configurationId,
                String referenceId, String receiptId, LocalDate firstDate, Long count) { }
    record Description(Long id, Long batchId, LocalDate date, Integer sequence, BigDecimal deposit, String labels,
                       String snapshot) { }
    record Page(List<RedemptionCodeIssue> issues, long total) { }

    private static final String SIMPLE = """
            (i.reusedFromIssue is null and i.activeRecovery is null and i.pendingRecovery is null
             and i.remoteDeletionState is null)
            """;
    private static final String FETCH = """
            left join fetch i.reusedFromIssue o left join fetch o.activeRecovery
            left join fetch i.activeRecovery left join fetch i.pendingRecovery
            """;

    static List<Fact> facts(EntityManager em, Set<Long> batches) {
        // Keep raw identifiers for receipt validation. Thousands of identical pending rows collapse here.
        return em.createQuery("""
                select i.batchId, i.state, i.workflowStatus, i.remoteError, i.remoteLabelIdsJson,
                       i.remoteConfigurationId, i.remoteReferenceId, i.remoteCreateReceiptId, min(i.claimDate), count(i)
                from RedemptionCodeIssue i where i.batchId in :batches and
                """ + SIMPLE + """
                group by i.batchId, i.state, i.workflowStatus, i.remoteError, i.remoteLabelIdsJson,
                         i.remoteConfigurationId, i.remoteReferenceId, i.remoteCreateReceiptId
                order by min(i.id)
                """, Fact.class).setParameter("batches", batches).getResultList();
    }

    static List<RedemptionCodeIssue> exceptions(EntityManager em, Set<Long> batches) {
        return em.createQuery("select i from RedemptionCodeIssue i " + FETCH
                + " where i.batchId in :batches and not " + SIMPLE, RedemptionCodeIssue.class)
                .setParameter("batches", batches).getResultList();
    }

    static Page page(EntityManager em, RedemptionCodeBatch batch, int page, int size,
                     LocalDate date, String status, String search, Function<Description, String> description) {
        if (page < 1 || size < 1 || size > 200 || (long) page * size > Integer.MAX_VALUE)
            throw ApiException.badRequest("INVALID_PAGE", "页码从 1 开始，每页可查询 1–200 条配置");
        if (search != null && search.length() > 255)
            throw ApiException.badRequest("INVALID_SEARCH", "搜索内容不能超过 255 个字符");
        var parameters = new HashMap<String, Object>();
        parameters.put("batch", batch.getId());
        String joins = status != null || search != null ? " left join i.reusedFromIssue o " : "";
        String where = " where i.batchId = :batch ";
        if (date != null) {
            where += " and i.claimDate = :date ";
            parameters.put("date", date);
        }
        if (status != null) {
            joins += " left join i.pendingRecovery p left join i.activeRecovery a left join o.activeRecovery r ";
            // Same precedence as getEffectiveWorkflowStatus, including a shared owner's deletion hold.
            where += """
                    and case
                      when coalesce(o.remoteDeletionState,i.remoteDeletionState) = 'DELETED' then 'REMOTE_DELETED'
                      when coalesce(o.remoteDeletionState,i.remoteDeletionState) is not null then 'REMOTE_DELETE_PENDING'
                      when (case when o.id is null then coalesce(p.status,a.status) else r.status end)
                           not in ('PRESENT','COMPLETED') then 'RECOVERY_REQUIRED'
                      when i.workflowStatus in ('REWARD_CHECK_REQUIRED','REWARD_CONFIRM_REQUIRED') then i.workflowStatus
                    """;
            if (batch.isCreationStopped()) {
                where += """
                      when coalesce(o.workflowStatus,i.workflowStatus) in ('FAILED','PENDING_CREATION')
                       and coalesce(o.remoteConfigurationId,i.remoteConfigurationId) is null
                       and coalesce(o.remoteReferenceId,i.remoteReferenceId) is null
                       and coalesce(o.remoteCreateReceiptId,i.remoteCreateReceiptId) is null
                       and locate(:uncertain, coalesce(o.remoteError,i.remoteError,'')) = 0 then 'STOPPED'
                    """;
                parameters.put("uncertain", RemoteConfigurationIds.UNCONFIRMED_PREFIX);
            }
            where += " else coalesce(o.workflowStatus,i.workflowStatus) end = :status ";
            parameters.put("status", status);
        }
        if (search != null) {
            // Group names and remarks are generated, not stored. Match their source fields without
            // hydrating issues or inventory, and keep the actual count and page selection in SQL.
            var term = search.toLowerCase(Locale.ROOT);
            String extra = "";
            if (batch.getRedemptionType() == RedemptionCodeType.MINI_GAME) {
                var days = batch.getClaimDateFrom().datesUntil(batch.getClaimDateTo().plusDays(1))
                        .filter(day -> RedemptionRemoteDescription.forFields(batch, day, null, null, true).contains(term)).toList();
                if (!days.isEmpty()) {
                    extra = " or i.claimDate in :days ";
                    parameters.put("days", days);
                }
            } else {
                var matches = em.createQuery("""
                        select i.id, coalesce(o.batchId,i.batchId), coalesce(o.claimDate,i.claimDate),
                               coalesce(o.tgSequence,i.tgSequence), coalesce(o.minDepositAmount,i.minDepositAmount),
                               coalesce(o.remoteLabelIdsJson,i.remoteLabelIdsJson), coalesce(rr.snapshotJson,ir.snapshotJson)
                        from RedemptionCodeIssue i left join i.reusedFromIssue o
                        left join i.currentRecovery ir left join o.currentRecovery rr where i.batchId = :batch
                        """, Description.class).setParameter("batch", batch.getId()).getResultList().stream()
                        .filter(row -> description.apply(row).toLowerCase(Locale.ROOT).contains(term))
                        .map(Description::id).toList();
                if (!matches.isEmpty()) {
                    extra = " or i.id in :names ";
                    parameters.put("names", matches);
                }
            }
            where += """
                    and (locate(:term,lower(coalesce(o.remoteConfigurationId,i.remoteConfigurationId))) > 0
                     or locate(:term,lower(i.tierName)) > 0
                     or locate(:term,lower(coalesce(i.remoteError,o.remoteError))) > 0
                     or (coalesce(o.remoteDeletionState,i.remoteDeletionState) is null
                         and i.workflowStatus not in ('REWARD_CHECK_REQUIRED','REWARD_CONFIRM_REQUIRED')
                         and coalesce(o.workflowStatus,i.workflowStatus) not in ('REWARD_CHECK_REQUIRED','REWARD_CONFIRM_REQUIRED')
                         and (locate(:term,lower(coalesce(o.redemptionCode,i.redemptionCode))) > 0
                              or ((coalesce(o.redemptionCode,i.redemptionCode) is not null
                                   or coalesce(o.state,i.state) = 'GENERATED'
                                   or coalesce(o.workflowStatus,i.workflowStatus) = 'CODE_IMPORTED')
                                  and exists (select 1 from RedemptionCodeIssue src join src.codes c
                                              where src.id = coalesce(o.id,i.id) and locate(:term,lower(c.value)) > 0))))
                    """ + extra + ")";
            parameters.put("term", term);
        }
        String from = " from RedemptionCodeIssue i " + joins + where;
        var count = em.createQuery("select count(i)" + from, Long.class);
        var ids = em.createQuery("select i.id" + from + " order by i.claimDate, i.campaignTierId, i.id", Long.class);
        parameters.forEach(count::setParameter);
        parameters.forEach(ids::setParameter);
        long total = count.getSingleResult();
        int offset = (page - 1) * size;
        if (offset >= total) return new Page(List.of(), total);
        var keys = ids.setFirstResult(offset).setMaxResults(size).getResultList();
        if (keys.isEmpty()) return new Page(List.of(), total);
        var rows = em.createQuery("select i from RedemptionCodeIssue i " + FETCH
                + " where i.batchId = :batch and i.id in :ids order by i.claimDate, i.campaignTierId, i.id",
                RedemptionCodeIssue.class).setParameter("batch", batch.getId()).setParameter("ids", keys).getResultList();
        return new Page(rows, total);
    }
}
