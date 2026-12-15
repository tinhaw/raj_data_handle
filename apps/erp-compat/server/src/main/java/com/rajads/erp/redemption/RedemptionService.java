package com.rajads.erp.redemption;

import com.rajads.erp.audit.AuditService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajads.erp.identity.CurrentUser;
import com.rajads.erp.identity.AuthUser;
import com.rajads.erp.shared.ApiException;
import com.rajads.erp.shared.DecimalUtils;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Service
@RequiredArgsConstructor
public class RedemptionService {
    private static final Set<String> CAMPAIGN_STATUSES = Set.of("DRAFT", "ACTIVE", "ARCHIVED");
    private static final ZoneId TASK_NUMBER_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Map<LocalDate, ReentrantLock> TASK_NUMBER_LOCKS = new ConcurrentHashMap<>();
    private static final Map<LocalDate, ReentrantLock> SUBTASK_NUMBER_LOCKS = new ConcurrentHashMap<>();
    private final RedemptionCampaignRepository campaignRepository;
    private final RedemptionCampaignTierRepository tierRepository;
    private final RedemptionCodeBatchRepository batchRepository;
    private final RedemptionCodeTaskRepository taskRepository;
    private final RedemptionCodeIssueRepository issueRepository;
    private final RedemptionRemoteDirectory remoteDirectory;
    private final ObjectMapper objectMapper;
    private final CurrentUser currentUser;
    private final AuditService auditService;
    private final RedemptionDirectDownloadEvidence directDownloads;
    private final RedemptionCodeStorage codeStorage;
    private final RedemptionBatchProgress batchProgress;
    private final RedemptionDuplicateCheckService duplicateChecks;
    private final EntityManager entityManager;

    @Transactional(readOnly = true)
    public List<RedemptionDtos.CampaignResponse> campaigns() {
        return campaignResponses(campaignRepository.findAllByOrderByCreatedAtDesc());
    }

    private List<RedemptionDtos.CampaignResponse> campaignResponses(List<RedemptionCampaign> campaigns) {
        if (campaigns.isEmpty()) return List.of();
        List<Long> ids = campaigns.stream().map(RedemptionCampaign::getId).toList();
        Map<Long, List<RedemptionDtos.TierResponse>> tiers = new HashMap<>();
        for (RedemptionCampaignTier tier : tierRepository.findByCampaignIdInOrderBySortOrderAscMinDepositAmountAsc(ids)) {
            tiers.computeIfAbsent(tier.getCampaignId(), ignored -> new ArrayList<>()).add(tierResponse(tier));
        }
        Map<Long, Long> imported = new HashMap<>();
        for (var count : issueRepository.countImportedCodesByCampaignIds(ids)) imported.put(count.getCampaignId(), count.getTotal());
        Map<Long, Long> failed = new HashMap<>();
        for (var count : issueRepository.countFailedByCampaignIds(ids)) failed.put(count.getCampaignId(), count.getTotal());
        return campaigns.stream().map(campaign -> campaignResponse(campaign,
                tiers.getOrDefault(campaign.getId(), List.of()), imported.getOrDefault(campaign.getId(), 0L),
                failed.getOrDefault(campaign.getId(), 0L))).toList();
    }

    @Transactional(readOnly = true)
    public RedemptionDtos.CampaignResponse campaign(Long id) { return campaignResponse(requireCampaign(id)); }

    @Transactional
    public RedemptionDtos.CampaignResponse create(RedemptionDtos.CampaignRequest request) {
        String code = normalizeCode(request.code());
        if (campaignRepository.findByCodeIgnoreCase(code).isPresent()) {
            throw ApiException.conflict("CAMPAIGN_CODE_EXISTS", "活动编码已存在");
        }
        RedemptionCampaign campaign = new RedemptionCampaign();
        campaign.setCode(code);
        campaign.setName(requiredText(request.name(), "活动名称"));
        campaign.setLookbackDays(request.lookbackDays() == null ? 7 : request.lookbackDays());
        campaign.setDescription(trimToNull(request.description()));
        campaign.setCreatedBy(currentUser.require().id());
        campaign.setUpdatedBy(currentUser.require().id());
        campaign = campaignRepository.save(campaign);
        replaceTiers(campaign.getId(), request.tiers());
        RedemptionDtos.CampaignResponse result = campaignResponse(campaign);
        auditService.record("REDEMPTION_CAMPAIGN_CREATED", "REDEMPTION_CAMPAIGN", campaign.getId().toString(), null, null,
                auditCampaignSummary(result));
        return result;
    }

    @Transactional
    public RedemptionDtos.CampaignResponse patch(Long id, RedemptionDtos.CampaignPatchRequest request) {
        RedemptionCampaign campaign = requireCampaign(id);
        verifyVersion(campaign.getRowVersion(), request.rowVersion());
        RedemptionDtos.CampaignResponse before = campaignResponse(campaign);
        if (request.name() != null) campaign.setName(requiredText(request.name(), "活动名称"));
        if (request.status() != null) campaign.setStatus(normalizeStatus(request.status()));
        if (request.lookbackDays() != null) campaign.setLookbackDays(request.lookbackDays());
        if (request.description() != null) campaign.setDescription(trimToNull(request.description()));
        if (request.tiers() != null) {
            if (issueRepository.existsByCampaignId(id)) {
                throw ApiException.conflict("CAMPAIGN_TIER_LOCKED", "该活动已有兑换码记录；为保证历史快照，不能再修改充值分档");
            }
            tierRepository.deleteByCampaignId(id);
            tierRepository.flush();
            replaceTiers(id, request.tiers());
        }
        campaign.setUpdatedBy(currentUser.require().id());
        campaign = campaignRepository.save(campaign);
        RedemptionDtos.CampaignResponse result = campaignResponse(campaign);
        auditService.record("REDEMPTION_CAMPAIGN_UPDATED", "REDEMPTION_CAMPAIGN", id.toString(), null,
                auditCampaignSummary(before), auditCampaignSummary(result));
        return result;
    }

    @Transactional(readOnly = true)
    public List<RedemptionDtos.CodeIssueResponse> issues(Long campaignId, LocalDate claimDateFrom, LocalDate claimDateTo) {
        requireRange(claimDateFrom, claimDateTo, 366, "查询");
        requireCampaign(campaignId);
        return issueRepository.findByCampaignIdAndClaimDateBetweenOrderByClaimDateAscCampaignTierIdAsc(campaignId, claimDateFrom, claimDateTo)
                .stream().map(this::issueResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<RedemptionDtos.BatchResponse> batches(Long campaignId) {
        requireCampaign(campaignId);
        return batchRepository.findByCampaignIdOrderByCreatedAtDesc(campaignId).stream().map(this::batchResponse).toList();
    }

    /** One lightweight list read: no per-batch HTTP requests and no stored code values. */
    @Transactional(readOnly = true)
    public List<RedemptionDtos.BatchDetailResponse> batchOverviews() {
        List<RedemptionCodeBatch> batches = batchRepository.findAllByOrderByCreatedAtDesc();
        if (batches.isEmpty()) return List.of();
        Map<Long, RedemptionCodeTask> tasks = new HashMap<>();
        List<Long> taskIds = batches.stream().map(RedemptionCodeBatch::getTaskId).filter(Objects::nonNull).distinct().toList();
        if (!taskIds.isEmpty()) {
            for (RedemptionCodeTask task : taskRepository.findAllById(taskIds)) tasks.put(task.getId(), task);
        }
        Map<Long, List<RedemptionCodeIssue>> byBatch = new HashMap<>();
        for (RedemptionCodeIssue issue : issueRepository.findByBatchIdInOrderByBatchIdAscClaimDateAscCampaignTierIdAsc(
                batches.stream().map(RedemptionCodeBatch::getId).toList())) {
            byBatch.computeIfAbsent(issue.getBatchId(), ignored -> new ArrayList<>()).add(issue);
        }
        return batches.stream().map(batch -> {
            List<RedemptionCodeIssue> issues = byBatch.getOrDefault(batch.getId(), List.of());
            Map<String, Integer> counts = new HashMap<>();
            for (RedemptionCodeIssue issue : issues) {
                if (!RemoteConfigurationIds.needsReconciliation(issue)) counts.merge(issue.getEffectiveWorkflowStatus(), 1, Integer::sum);
            }
            return new RedemptionDtos.BatchDetailResponse(
                    batchResponse(batch, counts.getOrDefault("PENDING_CREATION", 0), counts.getOrDefault("CREATED", 0),
                            counts.getOrDefault("PUBLISHED", 0), counts.getOrDefault("CODE_IMPORTED", 0), tasks.get(batch.getTaskId()),
                            counts.keySet().stream().anyMatch(RedemptionRewardCheck.PENDING::contains)),
                    issues.stream().map(issue -> issueResponse(issue, batch, false)).toList());
        }).toList();
    }

    @Transactional(readOnly = true)
    public RedemptionDtos.BatchDetailResponse batch(Long batchId) {
        RedemptionCodeBatch batch = requireBatch(batchId);
        requireCampaign(batch.getCampaignId());
        return batchDetail(batch);
    }

    /** Read only this task: opening a detail page never scans or operates other tasks. */
    @Transactional(readOnly = true)
    public RedemptionDtos.TaskDetailResponse taskDetail(Long taskId) {
        taskRepository.findById(taskId).orElseThrow(() -> ApiException.notFound("兑换码任务"));
        var batches = batchRepository.findByTaskIdOrderByIdAsc(taskId);
        var campaigns = batches.stream().map(RedemptionCodeBatch::getCampaignId).distinct()
                .map(this::campaign).toList();
        return new RedemptionDtos.TaskDetailResponse(campaigns, batches.stream().map(this::batchDetail).toList());
    }

    /** Only counts and status facts cross the wire. Keep full entities for exceptional shared/recovery states. */
    @Transactional(readOnly = true)
    public RedemptionDtos.TaskSummaryResponse taskSummary(Long taskId) {
        var task = taskRepository.findById(taskId).orElseThrow(() -> ApiException.notFound("兑换码任务"));
        var batches = batchRepository.findByTaskIdOrderByIdAsc(taskId);
        if (batches.isEmpty()) return new RedemptionDtos.TaskSummaryResponse(List.of(), List.of());
        var campaigns = campaignResponses(campaignRepository.findAllById(
                batches.stream().map(RedemptionCodeBatch::getCampaignId).distinct().toList()));
        Map<Long, RedemptionCodeBatch> byId = new LinkedHashMap<>();
        Map<Long, Map<IssueSummaryKey, IssueTotals>> totals = new HashMap<>();
        for (var batch : batches) {
            byId.put(batch.getId(), batch);
            totals.put(batch.getId(), new LinkedHashMap<>());
        }
        for (var fact : RedemptionTaskReadModel.facts(entityManager, byId.keySet())) {
            var batch = byId.get(fact.batchId());
            var error = fact.error();
            boolean uncertain = RemoteConfigurationIds.needsReconciliation(fact.configurationId(), fact.referenceId(), error);
            if (!uncertain && fact.receiptId() != null && !RemoteConfigurationIds.isValid(fact.receiptId())) {
                uncertain = true;
                error = RemoteConfigurationIds.unconfirmed().getMessage();
            }
            String workflow = displayWorkflow(batch, fact.workflow(), fact.configurationId(), fact.referenceId(), fact.receiptId(), uncertain);
            String state = "STOPPED".equals(workflow) ? workflow : RedemptionRewardCheck.PENDING.contains(workflow) ? "PENDING" : fact.state();
            var key = new IssueSummaryKey(state, workflow, error, uncertain, RemoteConfigurationIds.isAwaitingReview(error),
                    fact.configurationId() != null, fact.referenceId() != null, parseLabelIds(fact.labels()), null);
            totals.get(batch.getId()).computeIfAbsent(key, IssueTotals::new)
                    .add(Math.toIntExact(fact.count()), fact.firstDate(), fact.configurationId(), batch.getStatus());
        }
        for (var issue : RedemptionTaskReadModel.exceptions(entityManager, byId.keySet())) {
            var batch = byId.get(issue.getBatchId());
            addSummary(totals.get(batch.getId()), issueResponse(issue, batch, false), batch.getStatus());
        }
        var summaries = batches.stream().map(batch -> {
            var groups = totals.get(batch.getId()).values();
            Map<String, Integer> counts = new HashMap<>();
            for (var group : groups) {
                if (!group.key.reconciliation()) counts.merge(group.key.workflowStatus(), group.count, Integer::sum);
            }
            var response = batchResponse(batch, counts.getOrDefault("PENDING_CREATION", 0), counts.getOrDefault("CREATED", 0),
                    counts.getOrDefault("PUBLISHED", 0), counts.getOrDefault("CODE_IMPORTED", 0), task,
                    counts.keySet().stream().anyMatch(RedemptionRewardCheck.PENDING::contains));
            return new RedemptionDtos.BatchSummaryResponse(response, groups.stream().map(IssueTotals::response).toList());
        }).toList();
        return new RedemptionDtos.TaskSummaryResponse(campaigns, summaries);
    }

    @Transactional(readOnly = true)
    public RedemptionDtos.IssuePageResponse taskIssues(Long taskId, Long batchId, int page, int pageSize,
                                                       LocalDate date, String status, String search) {
        var batch = requireBatch(batchId);
        if (!Objects.equals(batch.getTaskId(), taskId)) throw ApiException.notFound("兑换码批次");
        var rows = RedemptionTaskReadModel.page(entityManager, batch, page, pageSize, date, trimToNull(status),
                trimToNull(search), row -> {
                    var source = requireBatch(row.batchId());
                    var description = RedemptionRemoteDescription.forFields(source, row.date(), row.sequence(), row.deposit(),
                            parseLabelIds(row.labels()).isEmpty());
                    return recoveryDescription(row.snapshot(), description);
                });
        return new RedemptionDtos.IssuePageResponse(rows.issues().stream().map(issue -> issueResponse(issue, batch)).toList(),
                page, pageSize, rows.total());
    }

    @Transactional(readOnly = true)
    public List<RedemptionDtos.BatchSummaryResponse> batchSummaries() {
        return batchOverviews().stream().map(detail -> {
            Map<IssueSummaryKey, IssueTotals> groups = new LinkedHashMap<>();
            for (var issue : detail.issues()) addSummary(groups, issue, detail.batch().status());
            return new RedemptionDtos.BatchSummaryResponse(detail.batch(), groups.values().stream().map(IssueTotals::response).toList());
        }).toList();
    }

    private static void addSummary(Map<IssueSummaryKey, IssueTotals> groups, RedemptionDtos.CodeIssueResponse issue, String status) {
        var key = new IssueSummaryKey(issue.state(), issue.workflowStatus(), issue.remoteError(),
                issue.creationNeedsReconciliation(), issue.creationAwaitingRemoteReview(),
                issue.remoteConfigurationId() != null, issue.remoteReferenceId() != null,
                issue.remoteLabelIds() == null ? List.of() : List.copyOf(issue.remoteLabelIds()), issue.recovery());
        groups.computeIfAbsent(key, IssueTotals::new).add(1, issue.claimDate(), issue.remoteConfigurationId(), status);
    }

    private static final class IssueTotals {
        private final IssueSummaryKey key;
        private final Set<String> ids = new LinkedHashSet<>();
        private int count;
        private LocalDate first;

        IssueTotals(IssueSummaryKey key) { this.key = key; }

        void add(int n, LocalDate date, String configurationId, String batchStatus) {
            count += n;
            if (date != null && (first == null || date.isBefore(first))) first = date;
            if ("PUBLISHED".equals(batchStatus) && !"CODE_IMPORTED".equals(key.workflowStatus()) && configurationId != null)
                ids.add(configurationId);
        }

        RedemptionDtos.IssueSummaryResponse response() {
            return new RedemptionDtos.IssueSummaryResponse(key.state(), key.workflowStatus(), key.error(),
                    key.reconciliation(), key.awaitingReview(), key.hasConfiguration(), key.hasReference(),
                    key.labels(), count, first, List.copyOf(ids), key.recovery());
        }
    }

    private static String displayWorkflow(RedemptionCodeBatch batch, String workflow, String configuration, String reference,
                                          String receipt, boolean uncertain) {
        return batch != null && batch.isCreationStopped() && Set.of("FAILED", "PENDING_CREATION").contains(workflow)
                && configuration == null && reference == null && receipt == null && !uncertain ? "STOPPED" : workflow;
    }

    private record IssueSummaryKey(String state, String workflowStatus, String error,
            boolean reconciliation, boolean awaitingReview, boolean hasConfiguration,
            boolean hasReference, List<Long> labels, RedemptionRecoveryService.Summary recovery) { }

    /** Create the campaign and its first remote batch together for the code-group generation screen. */
    @Transactional
    public RedemptionDtos.BatchDetailResponse createCodeGroup(RedemptionDtos.CodeGroupCreateRequest request) {
        return createCodeGroup(request, null);
    }

    @Transactional
    public List<Long> createGame(MiniGameCodes.Create plan) {
        MiniGameCodes.validate(plan);
        var first = plan.groups().getFirst();
        if (taskRepository.findByGroupingKey("group:" + first.exportGroupKey().trim()).isPresent())
            throw ApiException.conflict("MINI_GAME_EXISTS", "该小游戏任务已保存，请刷新后继续原任务");
        // Task creation holds the daily allocator lock through commit. Recheck stale previews under that lock.
        createTask("group:" + first.exportGroupKey().trim());
        duplicateChecks.requireUnreserved(plan);
        var ids = new ArrayList<Long>();
        for (var group : plan.groups()) {
            var detail = createCodeGroup(group, plan.codes());
            ids.add(detail.batch().id());
        }
        // Review the whole task only once all four batches exist, before any remote operation.
        if (first.duplicateReview() != null) duplicateChecks.confirmTaskReview(ids.getFirst(), first.duplicateReview());
        else if (!duplicateChecks.checkPendingTask(ids.getFirst()).conflicts().isEmpty())
            throw ApiException.conflict("LOCAL_REDEMPTION_DUPLICATE", "出现新的同码记录，请重新查重确认");
        return ids;
    }

    private RedemptionDtos.BatchDetailResponse createCodeGroup(RedemptionDtos.CodeGroupCreateRequest request,
                                                               Map<LocalDate, List<String>> gameCodes) {
        RedemptionRemoteDirectory.Account selectedConnection = remoteDirectory.selectEnabledForMarket(request.remoteMarketId());
        RedemptionCodeType redemptionType = request.redemptionType() == null ? RedemptionCodeType.SEVEN_DAY_DEPOSIT : request.redemptionType();
        RedemptionCodeTask task = resolveTask(request.exportGroupKey());
        List<List<Long>> requestedTierLabelIds = normalizeTierLabelIds(request, redemptionType);
        remoteDirectory.requireCurrentTags(selectedConnection.id(), requestedTierLabelIds.stream()
                .filter(Objects::nonNull).flatMap(Collection::stream).filter(Objects::nonNull).toList());
        int lookbackDays = redemptionType == RedemptionCodeType.PREVIOUS_DAY_DEPOSIT ? 1 : request.lookbackDays();
        RedemptionDtos.CampaignResponse created = create(new RedemptionDtos.CampaignRequest(
                request.code(), request.name(), lookbackDays, request.description(), request.tiers()));
        RedemptionCampaign campaign = requireCampaign(created.id());
        campaign.setStatus("ACTIVE");
        campaign.setUpdatedBy(currentUser.require().id());
        campaignRepository.save(campaign);

        List<RedemptionCampaignTier> createdTiers = tierRepository.findByCampaignIdOrderBySortOrderAscMinDepositAmountAsc(campaign.getId());
        if (requestedTierLabelIds.size() != createdTiers.size()) {
            throw ApiException.badRequest("INVALID_TIER_AUDIENCES", "每个充值档位都必须提供一个用户类型");
        }
        Map<Long, List<Long>> tierLabelIds = new LinkedHashMap<>();
        for (int index = 0; index < createdTiers.size(); index++) {
            RedemptionCampaignTier tier = createdTiers.get(index);
            tierLabelIds.put(tier.getId(), requestedTierLabelIds.get(index));
        }
        RedemptionDtos.BatchDetailResponse detail = createManualBatch(new RedemptionDtos.ManualBatchCreateRequest(
                campaign.getId(), request.claimDateFrom(), request.claimDateTo(),
                request.validFromDayOffset(), request.validToDayOffset(), selectedConnection.id(),
                tierLabelIds, request.remoteOptions(), redemptionType, request.specialCodeNaming()), task.getId(), gameCodes);
        if (request.exportGroupKey() != null && !request.exportGroupKey().isBlank()) {
            RedemptionCodeBatch batch = requireBatch(detail.batch().id());
            batch.setExportGroupKey(request.exportGroupKey().trim());
            batchRepository.save(batch);
            if (gameCodes == null) detail = batchDetail(batch);
        }
        auditService.record("REDEMPTION_CODE_GROUP_CREATED", "REDEMPTION_CODE_BATCH", detail.batch().id().toString(), null, null,
                Map.of("campaignCode", campaign.getCode(), "claimDateFrom", request.claimDateFrom().toString(),
                        "claimDateTo", request.claimDateTo().toString(), "expectedCodeCount", detail.batch().expectedCodeCount(),
                        "redemptionType", redemptionType.name(), "specialCodeNaming", detail.batch().specialCodeNaming().name(),
                        "remoteMarketId", request.remoteMarketId(),
                        "remoteConnectionId", selectedConnection.id()));
        if (gameCodes == null && request.duplicateReview() != null) duplicateChecks.confirmTaskReview(detail.batch().id(), request.duplicateReview());
        return detail;
    }

    /**
     * Creates the local checklist for a manual remote-backend operation.  It
     * does not contact the remote system and consequently cannot create a
     * redeemable code on its own.
     */
    @Transactional
    public RedemptionDtos.BatchDetailResponse createManualBatch(RedemptionDtos.ManualBatchCreateRequest request) {
        return createManualBatch(request, createStandaloneTask().getId(), null);
    }

    private RedemptionDtos.BatchDetailResponse createManualBatch(RedemptionDtos.ManualBatchCreateRequest request, Long taskId,
                                                                  Map<LocalDate, List<String>> gameCodes) {
        if ((request.redemptionType() == RedemptionCodeType.MINI_GAME) != (gameCodes != null))
            throw ApiException.badRequest("MINI_GAME_PLAN", "小游戏须从四盘口共用码串计划创建");
        requireRange(request.claimDateFrom(), request.claimDateTo(), 366, "创建批次");
        int validFromDayOffset = request.validFromDayOffset() == null ? 0 : request.validFromDayOffset();
        int validToDayOffset = request.validToDayOffset() == null ? 0 : request.validToDayOffset();
        requireValidityOffsets(validFromDayOffset, validToDayOffset);
        RedemptionCampaign campaign = requireCampaign(request.campaignId());
        RedemptionCodeTask task = taskRepository.findById(taskId).orElseThrow(() -> ApiException.notFound("兑换码主任务"));
        RedemptionCodeType redemptionType = request.redemptionType() == null ? RedemptionCodeType.SEVEN_DAY_DEPOSIT : request.redemptionType();
        if (!"ACTIVE".equals(campaign.getStatus())) {
            throw ApiException.conflict("CAMPAIGN_NOT_ACTIVE", "请先将活动设为“进行中”，再创建人工兑换码批次");
        }
        if (issueRepository.existsByCampaignIdAndClaimDateBetween(campaign.getId(), request.claimDateFrom(), request.claimDateTo())) {
            throw ApiException.conflict("CLAIM_DATE_ALREADY_BATCHED", "所选领取日期已有兑换码任务，不能重复创建批次");
        }
        List<RedemptionCampaignTier> tiers = tierRepository.findByCampaignIdOrderBySortOrderAscMinDepositAmountAsc(campaign.getId());
        if (tiers.isEmpty()) throw ApiException.badRequest("CAMPAIGN_TIER_REQUIRED", "活动至少需要一个充值分档");
        RedemptionRemoteDirectory.Account remoteConnection = null;
        Map<Long, List<Long>> tierLabelIds = request.tierLabelIds() == null ? Map.of() : request.tierLabelIds();
        if (request.remoteConnectionId() != null) {
            remoteConnection = remoteDirectory.requireEnabled(request.remoteConnectionId());
            for (RedemptionCampaignTier tier : tiers) validateLabelIds(redemptionType, tier, tierLabelIds.get(tier.getId()));
        }
        int dates = Math.toIntExact(ChronoUnit.DAYS.between(request.claimDateFrom(), request.claimDateTo()) + 1);
        Set<String> specialCodes = remoteConnection != null && redemptionType.usesSpecialCode()
                ? new HashSet<>() : null;
        RedemptionCodeBatch batch = new RedemptionCodeBatch();
        batch.setCampaignId(campaign.getId());
        batch.setClaimDateFrom(request.claimDateFrom());
        batch.setClaimDateTo(request.claimDateTo());
        batch.setValidFromDayOffset(validFromDayOffset);
        batch.setValidToDayOffset(validToDayOffset);
        batch.setLookbackDays(campaign.getLookbackDays());
        batch.setRedemptionType(redemptionType);
        var naming = redemptionType.usesSpecialCode()
                ? RedemptionCodeNaming.effective(request.specialCodeNaming()) : RedemptionCodeNaming.ORIGINAL;
        var members = batchRepository.findByTaskIdOrderByIdAsc(taskId);
        members.forEach(RedemptionCodeBatch::requireCreationAllowed);
        if (members.stream().anyMatch(m -> (m.getRedemptionType() == RedemptionCodeType.MINI_GAME) != (gameCodes != null)))
            throw ApiException.conflict("MINI_GAME_GROUP", "小游戏不能和其他业务模板共用任务");
        if (members.stream()
                .anyMatch(member -> member.getSpecialCodeNaming() != naming))
            throw ApiException.conflict("TASK_CODE_NAMING_MISMATCH", "同一任务的各盘口必须使用相同的码串命名方式");
        batch.setSpecialCodeNaming(naming);
        batch.setExpectedCodeCount(gameCodes == null ? Math.multiplyExact(dates, tiers.size())
                : gameCodes.values().stream().mapToInt(List::size).sum());
        batch.setRemoteConnectionId(remoteConnection == null ? null : remoteConnection.id());
        batch.setTaskId(task.getId());
        if (remoteConnection != null) applyRemoteOptions(batch, request.remoteOptions());
        batch.setCreatedBy(currentUser.require().id());
        assignSubtaskNumber(batch, task);
        batch = batchRepository.save(batch);

        List<RedemptionCodeIssue> tasks = new ArrayList<>();
        if (redemptionType == RedemptionCodeType.TG_DELIVERY) {
            if (remoteConnection == null) throw ApiException.badRequest("TG_MARKET_REQUIRED", "TG投放专用需要选择盘口");
            int locked = entityManager.createNativeQuery("update erp_compat_tg_sequence_lock set version = version + 1 where id = 1")
                    .executeUpdate();
            if (locked != 1) throw new IllegalStateException("TG sequence allocator is not initialized");
        }
        for (LocalDate date = request.claimDateFrom(); !date.isAfter(request.claimDateTo()); date = date.plusDays(1)) {
            if (gameCodes != null) {
                for (String code : gameCodes.get(date)) {
                    var issue = newIssue(campaign, tiers.getFirst(), date);
                    issue.setGameCode(code);
                    issue.setBatchId(batch.getId());
                    issue.setRemoteMarketId(remoteConnection.marketId());
                    issue.setRemoteLabelIdsJson("[]");
                    tasks.add(issue);
                }
                continue;
            }
            int tgSequence = 0;
            if (redemptionType == RedemptionCodeType.TG_DELIVERY) {
                var previous = entityManager.createNativeQuery("select last_sequence from erp_compat_tg_sequence_counters "
                                + "where market_id = :market and claim_date = :date")
                        .setParameter("market", remoteConnection.marketId()).setParameter("date", date).getResultList();
                if (previous.isEmpty()) {
                    entityManager.createNativeQuery("insert into erp_compat_tg_sequence_counters "
                                    + "(market_id, claim_date, last_sequence) values (:market, :date, :last)")
                            .setParameter("market", remoteConnection.marketId()).setParameter("date", date)
                            .setParameter("last", tiers.size()).executeUpdate();
                } else {
                    tgSequence = ((Number) previous.get(0)).intValue();
                    entityManager.createNativeQuery("update erp_compat_tg_sequence_counters set last_sequence = :last "
                                    + "where market_id = :market and claim_date = :date")
                            .setParameter("market", remoteConnection.marketId()).setParameter("date", date)
                            .setParameter("last", Math.addExact(tgSequence, tiers.size())).executeUpdate();
                }
            }
            for (RedemptionCampaignTier tier : tiers) {
                if (specialCodes != null && !specialCodes.add(batch.specialCode(date, tier.getMinDepositAmount()))) {
                    throw ApiException.badRequest("DUPLICATE_SPECIAL_CODE", "所选日期和充值门槛会生成重复的特殊兑换码，请调整档位或日期范围");
                }
                RedemptionCodeIssue issue = newIssue(campaign, tier, date);
                if (redemptionType == RedemptionCodeType.TG_DELIVERY) issue.setTgSequence(++tgSequence);
                issue.setBatchId(batch.getId());
                if (remoteConnection != null) issue.setRemoteMarketId(remoteConnection.marketId());
                issue.setWorkflowStatus("PENDING_CREATION");
                if (remoteConnection != null) issue.setRemoteLabelIdsJson(serializeLabelIds(tierLabelIds.get(tier.getId())));
                tasks.add(issue);
            }
        }
        issueRepository.saveAll(tasks);
        auditService.record("REDEMPTION_MANUAL_BATCH_CREATED", "REDEMPTION_CODE_BATCH", batch.getId().toString(), null, null,
                Map.of("campaignCode", campaign.getCode(), "claimDateFrom", request.claimDateFrom().toString(),
                        "claimDateTo", request.claimDateTo().toString(), "expectedCodeCount", batch.getExpectedCodeCount(),
                        "remoteConnectionId", batch.getRemoteConnectionId() == null ? "" : batch.getRemoteConnectionId().toString()));
        if (gameCodes != null)
            return new RedemptionDtos.BatchDetailResponse(batchResponse(batch), List.of(), false);
        return batchDetail(batch);
    }

    @Transactional
    public RedemptionDtos.BatchDetailResponse recordRemoteConfiguration(Long issueId, RedemptionDtos.RemoteConfigurationRequest request) {
        RedemptionCodeIssue issue = requireIssue(issueId);
        RedemptionDeletionService.requireAvailable(issue);
        RedemptionCodeBatch batch = requireManualBatch(issue);
        batch.requireCreationAllowed();
        if (issue.getReusedFromIssue() != null || issueRepository.existsByReusedFromIssueId(issueId))
            throw ApiException.conflict("SHARED_CONFIGURATION_LOCKED", "该配置存在复用关联，不能修改配置身份");
        verifyVersion(issue.getRowVersion(), request.rowVersion(), "CODE_TASK_VERSION_CONFLICT", "兑换码任务已被其他人修改，请刷新后重试");
        if (!"PENDING_CREATION".equals(issue.getWorkflowStatus()) && !"CREATED".equals(issue.getWorkflowStatus())) {
            throw ApiException.conflict("REMOTE_CONFIGURATION_LOCKED", "该任务已经发布或已导入兑换码，不能修改远端配置 ID");
        }
        String remoteConfigurationId = requiredText(request.remoteConfigurationId(), "远端兑换码配置 ID");
        if (!RemoteConfigurationIds.isValid(remoteConfigurationId)) {
            throw ApiException.badRequest("INVALID_REMOTE_CONFIGURATION_ID", "远端配置 ID 无效，请核对后填写。");
        }
        if (batch.getRemoteConnectionId() != null) {
            RedemptionRemoteDirectory.Account account = remoteDirectory.requireEnabled(batch.getRemoteConnectionId());
            if (issue.getRemoteMarketId() != 0 && !Objects.equals(issue.getRemoteMarketId(), account.marketId())) {
                throw ApiException.conflict("REMOTE_MARKET_CHANGED", "远端账号的盘口与任务不一致，请核对后再操作");
            }
            issue.setRemoteMarketId(account.marketId());
        }
        issueRepository.findByRemoteMarketIdAndRemoteConfigurationId(issue.getRemoteMarketId(), remoteConfigurationId).ifPresent(other -> {
            if (!Objects.equals(other.getId(), issue.getId())) {
                throw ApiException.conflict("REMOTE_CONFIGURATION_ID_EXISTS", "该盘口的远端兑换码配置 ID 已登记到其他任务");
            }
        });
        issue.setRemoteConfigurationId(remoteConfigurationId);
        issue.setWorkflowStatus("CREATED");
        issueRepository.save(issue);
        refreshBatchStatus(batch);
        auditService.record("REDEMPTION_REMOTE_CONFIGURATION_RECORDED", "REDEMPTION_CODE_ISSUE", issue.getId().toString(), null, null,
                Map.of("batchId", batch.getId(), "claimDate", issue.getClaimDate().toString(), "tierId", issue.getCampaignTierId()));
        return batchDetail(batch);
    }

    @Transactional
    public RedemptionDtos.BatchDetailResponse markBatchPublished(Long batchId, RedemptionDtos.PublishBatchRequest request) {
        RedemptionCodeBatch batch = requireBatch(batchId);
        verifyVersion(batch.getRowVersion(), request.rowVersion(), "BATCH_VERSION_CONFLICT", "批次已被其他人修改，请刷新后重试");
        if (!"READY_TO_PUBLISH".equals(batch.getStatus())) {
            throw ApiException.conflict("BATCH_NOT_READY_TO_PUBLISH", "请先在远端逐条创建并登记全部兑换码配置，再确认发布");
        }
        List<RedemptionCodeIssue> issues = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batchId);
        if (issues.stream().anyMatch(issue -> issue.getReusedFromIssue() != null))
            throw ApiException.conflict("SHARED_CONFIGURATION_REQUIRES_REMOTE_PUBLISH", "共享配置请使用远端发布流程核验后发布");
        if (issues.size() != batch.getExpectedCodeCount() || issues.stream().anyMatch(issue -> !"CREATED".equals(issue.getWorkflowStatus()))) {
            throw ApiException.conflict("BATCH_NOT_READY_TO_PUBLISH", "该批次仍有未完成创建的远端兑换码配置");
        }
        issues.forEach(RedemptionRewardCheck::requireReady);
        issues.forEach(issue -> issue.setWorkflowStatus("PUBLISHED"));
        issueRepository.saveAll(issues);
        batch.setStatus("PUBLISHED");
        batch.setPublishedAt(Instant.now());
        batch.setPublishedBy(currentUser.require().id());
        batchRepository.save(batch);
        issues.forEach(issue -> batchProgress.refreshRelated(issue.getId()));
        auditService.record("REDEMPTION_BATCH_PUBLISHED_CONFIRMED", "REDEMPTION_CODE_BATCH", batch.getId().toString(), null, null,
                Map.of("expectedCodeCount", batch.getExpectedCodeCount()));
        return batchDetail(batch);
    }

    @Transactional
    public RedemptionDtos.CodeImportResponse importDownloadedCodes(Long batchId, RedemptionDtos.CodeImportRequest request) {
        RedemptionCodeBatch batch = requireBatch(batchId);
        issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batchId).forEach(RedemptionRewardCheck::requireReady);
        if (!Set.of("PUBLISHED", "COMPLETED").contains(batch.getStatus())) {
            throw ApiException.conflict("BATCH_NOT_PUBLISHED", "请先在远端发布全部兑换码，再下载并导入兑换码");
        }
        Map<String, List<String>> groupedCodes = new LinkedHashMap<>();
        Set<String> codes = new LinkedHashSet<>();
        for (RedemptionDtos.CodeImportRow row : request.rows()) {
            String configId = requiredText(row.remoteConfigurationId(), "远端兑换码配置 ID");
            String code = requiredText(row.redemptionCode(), "兑换码");
            groupedCodes.computeIfAbsent(configId, ignored -> new ArrayList<>()).add(code);
            if (!codes.add(code)) throw ApiException.badRequest("DUPLICATE_REDEMPTION_CODE", "导入内容包含重复的兑换码");
        }
        Set<String> configurationIds = groupedCodes.keySet();
        List<RedemptionCodeIssue> issues = issueRepository.findByBatchIdAndRemoteConfigurationIdIn(batchId, configurationIds).stream()
                .map(RedemptionCodeIssue::configurationOwner).distinct().toList();
        if (issues.size() != configurationIds.size()) {
            throw ApiException.badRequest("UNKNOWN_REMOTE_CONFIGURATION_ID", "导入内容中存在不属于该批次或尚未登记的远端配置 ID");
        }
        Map<String, RedemptionCodeIssue> byConfig = new HashMap<>();
        issues.forEach(issue -> byConfig.put(issue.getRemoteConfigurationId(), issue));
        int imported = 0;
        for (Map.Entry<String, List<String>> entry : groupedCodes.entrySet()) {
            RedemptionCodeIssue issue = byConfig.get(entry.getKey());
            if (!Set.of("PUBLISHED", "CODE_IMPORTED").contains(issue.getWorkflowStatus())) {
                throw ApiException.conflict("CODE_TASK_NOT_PUBLISHED", "存在尚未发布的兑换码任务，不能导入");
            }
            imported += codeStorage.store(issue, batch, entry.getValue());
            issue.setWorkflowStatus("CODE_IMPORTED");
            issue.setState("GENERATED");
            issue.setGeneratedAt(Instant.now());
            issue.setRemoteError(null);
        }
        issueRepository.saveAll(issues);
        issues.forEach(issue -> batchProgress.refreshRelated(issue.getId()));
        batch = refreshBatchStatus(batch);
        RedemptionCodeBatch responseBatch = batch;
        List<RedemptionDtos.CodeIssueResponse> resultIssues = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batchId)
                .stream().map(issue -> issueResponse(issue, responseBatch)).toList();
        auditService.record("REDEMPTION_CODES_IMPORTED", "REDEMPTION_CODE_BATCH", batchId.toString(), null, null,
                Map.of("importedCount", imported, "submittedRowCount", request.rows().size()));
        return new RedemptionDtos.CodeImportResponse(imported, batchResponse(batch), resultIssues);
    }

    private RedemptionCodeIssue newIssue(RedemptionCampaign campaign, RedemptionCampaignTier tier, LocalDate claimDate) {
        RedemptionCodeIssue issue = new RedemptionCodeIssue();
        issue.setCampaignId(campaign.getId());
        issue.setCampaignTierId(tier.getId());
        issue.setClaimDate(claimDate);
        issue.setDepositWindowStart(claimDate.minusDays(campaign.getLookbackDays()));
        issue.setDepositWindowEnd(claimDate.minusDays(1));
        issue.setTierName(trimToNull(tier.getDisplayName()));
        issue.setMinDepositAmount(tier.getMinDepositAmount());
        issue.setBonusAmount(tier.getBonusAmount());
        issue.setBonusMaxAmount(tier.getBonusMaxAmount());
        issue.setRemoteRequestId(UUID.randomUUID().toString());
        issue.setCreatedBy(currentUser.require().id());
        return issue;
    }

    private void replaceTiers(Long campaignId, List<RedemptionDtos.TierRequest> requests) {
        if (requests == null || requests.isEmpty()) throw ApiException.badRequest("CAMPAIGN_TIER_REQUIRED", "活动至少需要一个充值分档");
        if (requests.size() > 20) throw ApiException.badRequest("TOO_MANY_CAMPAIGN_TIERS", "一个活动最多配置 20 个充值分档");
        List<RedemptionCampaignTier> tiers = new ArrayList<>();
        for (int index = 0; index < requests.size(); index++) {
            RedemptionDtos.TierRequest request = requests.get(index);
            BigDecimal deposit = normalizedAmount(request.minDepositAmount(), "充值门槛");
            RedemptionCampaignTier tier = new RedemptionCampaignTier();
            tier.setCampaignId(campaignId);
            tier.setDisplayName(trimToNull(request.displayName()));
            tier.setMinDepositAmount(deposit);
            tier.setBonusAmount(normalizedAmount(request.bonusAmount(), "赠金金额"));
            BigDecimal maxBonus = request.bonusMaxAmount() == null ? tier.getBonusAmount()
                    : normalizedAmount(request.bonusMaxAmount(), "最大奖金金额");
            if (maxBonus.compareTo(tier.getBonusAmount()) < 0) {
                throw ApiException.badRequest("INVALID_BONUS_RANGE", "最大奖金金额不能小于最小奖金金额");
            }
            tier.setBonusMaxAmount(maxBonus);
            tier.setSortOrder(request.sortOrder() == null ? index + 1 : request.sortOrder());
            tiers.add(tier);
        }
        tierRepository.saveAll(tiers);
    }

    private RedemptionDtos.CampaignResponse campaignResponse(RedemptionCampaign campaign) {
        List<RedemptionDtos.TierResponse> tiers = tierRepository.findByCampaignIdOrderBySortOrderAscMinDepositAmountAsc(campaign.getId())
                .stream().map(this::tierResponse).toList();
        return campaignResponse(campaign, tiers, issueRepository.countImportedCodesByCampaignId(campaign.getId()),
                issueRepository.countByCampaignIdAndState(campaign.getId(), "FAILED"));
    }

    private RedemptionDtos.CampaignResponse campaignResponse(RedemptionCampaign campaign, List<RedemptionDtos.TierResponse> tiers,
                                                              long imported, long failed) {
        return new RedemptionDtos.CampaignResponse(campaign.getId(), campaign.getCode(), campaign.getName(), campaign.getStatus(),
                campaign.getLookbackDays(), campaign.getDescription(), tiers, imported, failed, campaign.getRowVersion(),
                campaign.getCreatedAt(), campaign.getUpdatedAt());
    }

    private RedemptionDtos.TierResponse tierResponse(RedemptionCampaignTier tier) {
        return new RedemptionDtos.TierResponse(tier.getId(), tier.getDisplayName(), tier.getMinDepositAmount(), tier.getBonusAmount(),
                tier.getBonusMaxAmount(), tier.getSortOrder(), tier.getRowVersion());
    }

    private RedemptionDtos.CodeIssueResponse issueResponse(RedemptionCodeIssue issue) {
        RedemptionCodeBatch batch = issue.getBatchId() == null ? null : batchRepository.findById(issue.getBatchId()).orElse(null);
        return issueResponse(issue, batch);
    }

    private RedemptionDtos.CodeIssueResponse issueResponse(RedemptionCodeIssue issue, RedemptionCodeBatch batch) {
        return issueResponse(issue, batch, true);
    }

    private RedemptionDtos.CodeIssueResponse issueResponse(RedemptionCodeIssue issue, RedemptionCodeBatch batch, boolean includeDetails) {
        var owner = issue.configurationOwner();
        boolean rewardPending = RedemptionRewardCheck.PENDING.contains(issue.getEffectiveWorkflowStatus()) || owner.getRemoteDeletionState()!=null;
        List<Long> labels = parseLabelIds(issue.getRemoteLabelIdsJson());
        String error = issue.getRemoteError() != null ? issue.getRemoteError() : owner.getRemoteError();
        if (RemoteConfigurationIds.needsReconciliation(issue)
                && !RemoteConfigurationIds.needsReconciliation(owner.getRemoteConfigurationId(), owner.getRemoteReferenceId(), error)) {
            error = RemoteConfigurationIds.unconfirmed().getMessage();
        }
        // The overview keeps status, identifiers and audience facts used by list actions.
        // Per-issue descriptive metadata and code values are fetched when opening details.
        RedemptionCodeBatch descriptionBatch = batch;
        if (includeDetails && issue.getReusedFromIssue() != null) {
            descriptionBatch = batchRepository.findById(owner.getBatchId()).orElse(null);
        }
        String description = !includeDetails || descriptionBatch == null ? null
                : RedemptionRemoteDescription.forIssue(descriptionBatch, owner, parseLabelIds(owner.getRemoteLabelIdsJson()));
        if (includeDetails && owner.getCurrentRecovery() != null) {
            description = recoveryDescription(owner.getCurrentRecovery().getSnapshotJson(), description);
        }
        String workflow = issue.getEffectiveWorkflowStatus();
        // New inventory always has a scalar first code. Legacy imports may have collection rows only.
        boolean inventory = owner.getRedemptionCode() != null || "GENERATED".equals(owner.getState())
                || "CODE_IMPORTED".equals(owner.getWorkflowStatus());
        workflow = displayWorkflow(batch, workflow, owner.getRemoteConfigurationId(), owner.getRemoteReferenceId(),
                owner.getRemoteCreateReceiptId(), RemoteConfigurationIds.needsReconciliation(issue));
        return new RedemptionDtos.CodeIssueResponse(issue.getId(), issue.getCampaignId(), issue.getCampaignTierId(), issue.getTierName(),
                issue.getMinDepositAmount(), issue.getBonusAmount(), issue.getClaimDate(), issue.getDepositWindowStart(),
                issue.getDepositWindowEnd(), includeDetails && !rewardPending && inventory && !owner.getCodes().isEmpty() ? String.join("\n", owner.getCodes()) : null,
                "STOPPED".equals(workflow) ? "STOPPED" : rewardPending ? "PENDING" : owner.getState(), owner.getRemoteReferenceId(),
                error, includeDetails ? owner.getGeneratedAt() : null, issue.getRowVersion(), issue.getBonusMaxAmount(), issue.getBatchId(),
                workflow, owner.getRemoteConfigurationId(), includeDetails ? owner.getRemoteGroupKey() : null, labels, description, description,
                issue.getReusedFromIssue() == null ? null : owner.getId(),
                issue.getReusedFromIssue() == null ? null : owner.getBatchId(), RedemptionRecoveryService.summary(issue));
    }

    private String recoveryDescription(String snapshot, String fallback) {
        if (snapshot == null) return fallback;
        try { return objectMapper.readTree(snapshot).path("description").asText(fallback); }
        catch (java.io.IOException exception) { throw ApiException.conflict("RECOVERY_SNAPSHOT_INVALID", "配置代次快照无效，请核对恢复记录"); }
    }

    private Map<String, Object> auditCampaignSummary(RedemptionDtos.CampaignResponse response) {
        return Map.of("code", response.code(), "name", response.name(), "status", response.status(), "lookbackDays", response.lookbackDays(),
                "tierCount", response.tiers().size());
    }

    private RedemptionCampaign requireCampaign(Long id) {
        return campaignRepository.findById(id).orElseThrow(() -> ApiException.notFound("充值领码活动"));
    }

    private RedemptionCodeBatch requireBatch(Long id) {
        return batchRepository.findById(id).orElseThrow(() -> ApiException.notFound("兑换码批次"));
    }

    private RedemptionCodeIssue requireIssue(Long id) {
        return issueRepository.findById(id).orElseThrow(() -> ApiException.notFound("兑换码任务"));
    }

    private RedemptionCodeBatch requireManualBatch(RedemptionCodeIssue issue) {
        if (issue.getBatchId() == null) throw ApiException.conflict("NOT_MANUAL_BATCH_TASK", "该兑换码任务不属于人工操作批次");
        return requireBatch(issue.getBatchId());
    }

    private RedemptionCodeBatch refreshBatchStatus(RedemptionCodeBatch batch) {
        batchProgress.refresh(batch);
        return batch;
    }

    private RedemptionDtos.BatchDetailResponse batchDetail(RedemptionCodeBatch batch) {
        var rows = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batch.getId());
        return new RedemptionDtos.BatchDetailResponse(batchResponse(batch, rows),
                rows.stream().map(issue -> issueResponse(issue, batch)).toList(), directDownloads.allImportedDirectly(batch.getId(), rows));
    }

    @Transactional(readOnly = true)
    public List<RedemptionDtos.BatchDetailResponse> exportGroup(String exportGroupKey) {
        if (exportGroupKey == null || exportGroupKey.isBlank()) throw ApiException.badRequest("EXPORT_GROUP_REQUIRED", "请提供导出组标识");
        List<RedemptionCodeBatch> batches = batchRepository.findByExportGroupKeyOrderByCreatedAtAsc(exportGroupKey.trim());
        if (batches.isEmpty()) throw ApiException.notFound("兑换码多盘口导出组");
        if (batches.stream().anyMatch(b -> b.getRedemptionType() == RedemptionCodeType.MINI_GAME)) {
            if (batches.size() != 4 || batches.stream().anyMatch(b -> b.getRedemptionType() != RedemptionCodeType.MINI_GAME
                    || !Objects.equals(b.getTaskId(), batches.getFirst().getTaskId())))
                throw ApiException.conflict("MINI_GAME_INCOMPLETE", "小游戏需要同一任务的四个盘口全部入库后才能导出");
            Set<Long> markets = new HashSet<>();
            for (var batch : batches) {
                var rows = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batch.getId());
                if (rows.isEmpty() || rows.size() != batch.getExpectedCodeCount() || !markets.add(rows.getFirst().getRemoteMarketId())
                        || rows.stream().anyMatch(i -> !i.getRemoteMarketId().equals(rows.getFirst().getRemoteMarketId())
                        || !"CODE_IMPORTED".equals(i.getEffectiveWorkflowStatus()) || RemoteConfigurationIds.needsReconciliation(i)
                        || !RemoteConfigurationIds.isValid(i.configurationOwner().getRemoteConfigurationId())
                        || !Objects.equals(i.configurationOwner().getRemoteConfigurationId(), i.configurationOwner().getInventoryConfigurationId())
                        || !i.getEffectiveCodes().equals(List.of(batch.specialCode(i)))))
                    throw ApiException.conflict("MINI_GAME_INCOMPLETE", "小游戏存在未入库或码串不一致的配置，请核对四个盘口");
            }
        }
        return batches.stream().map(this::batchDetail).toList();
    }

    private RedemptionDtos.BatchResponse batchResponse(RedemptionCodeBatch batch) {
        return batchResponse(batch, issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batch.getId()));
    }

    private RedemptionDtos.BatchResponse batchResponse(RedemptionCodeBatch batch, List<RedemptionCodeIssue> rows) {
        Map<String, Integer> counts = new HashMap<>();
        for (var issue : rows) {
            if (!RemoteConfigurationIds.needsReconciliation(issue)) counts.merge(issue.getEffectiveWorkflowStatus(), 1, Integer::sum);
        }
        RedemptionCodeTask task = batch.getTaskId() == null ? null : taskRepository.findById(batch.getTaskId()).orElse(null);
        return batchResponse(batch,
                counts.getOrDefault("PENDING_CREATION", 0), counts.getOrDefault("CREATED", 0),
                counts.getOrDefault("PUBLISHED", 0), counts.getOrDefault("CODE_IMPORTED", 0), task,
                counts.keySet().stream().anyMatch(RedemptionRewardCheck.PENDING::contains));
    }

    private RedemptionDtos.BatchResponse batchResponse(RedemptionCodeBatch batch, int pending, int created, int published, int imported) {
        RedemptionCodeTask task = batch.getTaskId() == null ? null : taskRepository.findById(batch.getTaskId()).orElse(null);
        return batchResponse(batch, pending, created, published, imported, task, false);
    }

    private RedemptionDtos.BatchResponse batchResponse(RedemptionCodeBatch batch, int pending, int created, int published, int imported,
                                                      RedemptionCodeTask task, boolean rewardPending) {
        RedemptionRemoteDirectory.Account connection = batch.getRemoteConnectionId() == null ? null
                : remoteDirectory.find(batch.getRemoteConnectionId()).orElse(null);
        String connectionName = batch.getRemoteConnectionId() == null ? null
                : connection == null ? "已删除的远端连接" : connection.username();
        String marketCode = connection == null ? null : connection.marketCode();
        String marketName = connection == null ? null : connection.marketName();
        return new RedemptionDtos.BatchResponse(batch.getId(), batch.getCampaignId(), batch.getClaimDateFrom(), batch.getClaimDateTo(),
                batch.getValidFromDayOffset(), batch.getValidToDayOffset(),
                batch.getLookbackDays(), batch.getRedemptionType(), batch.getExpectedCodeCount(), batch.isCreationStopped() ? "STOPPED" : rewardPending ? "CREATING" : batch.getStatus(),
                pending, created, published, imported,
                batch.getPublishedAt(), batch.getRowVersion(), batch.getCreatedAt(), batch.getRemoteConnectionId(), connectionName, marketCode, marketName,
                batch.getExportGroupKey(),
                batch.getRemotePublishTaskId(), batch.getRemotePublishError(), batch.getRemotePublishMode(),
                batch.getRemoteScheduledPublishAt(), batch.getRemotePublishNote(), batch.getRemotePublishCancelledAt(), remoteOptionsResponse(batch),
                batch.getTaskId(), task == null ? null : task.taskNumber(), subtaskNumber(task, batch),
                task == null ? null : task.getCreatedByUsername(), batch.getSpecialCodeNaming(), batch.isBackgroundGame());
    }

    private RedemptionCodeTask resolveTask(String exportGroupKey) {
        if (exportGroupKey == null || exportGroupKey.isBlank()) return createStandaloneTask();
        String groupingKey = "group:" + exportGroupKey.trim();
        return taskRepository.findByGroupingKey(groupingKey).orElseGet(() -> createTask(groupingKey));
    }

    private RedemptionCodeTask createStandaloneTask() {
        return createTask("request:" + UUID.randomUUID());
    }

    private void assignSubtaskNumber(RedemptionCodeBatch batch, RedemptionCodeTask task) {
        LocalDate subtaskDate = task.getTaskDate();
        ReentrantLock lock = SUBTASK_NUMBER_LOCKS.computeIfAbsent(subtaskDate, ignored -> new ReentrantLock());
        lock.lock();
        boolean unlockAfterTransaction = false;
        try {
            // The child-task sequence is global within the task business day,
            // rather than the database primary key or a sequence within only
            // one multi-market task.  Keep this lock until commit for the
            // same visibility guarantee as the main task sequence.
            if (TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { lock.unlock(); }
                });
                unlockAfterTransaction = true;
            }
            int nextSequence = batchRepository.findFirstBySubtaskDateOrderBySubtaskDailySequenceDesc(subtaskDate)
                    .map(existing -> existing.getSubtaskDailySequence() + 1)
                    .orElse(1);
            if (nextSequence > 999) {
                throw ApiException.conflict("SUBTASK_DAILY_SEQUENCE_EXHAUSTED", "当天兑换码子任务已达到 999 个，请联系管理员处理");
            }
            batch.setSubtaskDate(subtaskDate);
            batch.setSubtaskDailySequence(nextSequence);
        } finally {
            if (!unlockAfterTransaction) lock.unlock();
        }
    }

    private String subtaskNumber(RedemptionCodeTask task, RedemptionCodeBatch batch) {
        if (task == null || task.taskNumber() == null || batch.getSubtaskDailySequence() == null) return null;
        return task.taskNumber() + "-" + String.format(Locale.ROOT, "%03d", batch.getSubtaskDailySequence());
    }

    private RedemptionCodeTask createTask(String groupingKey) {
        LocalDate taskDate = LocalDate.now(TASK_NUMBER_ZONE);
        ReentrantLock lock = TASK_NUMBER_LOCKS.computeIfAbsent(taskDate, ignored -> new ReentrantLock());
        lock.lock();
        boolean unlockAfterTransaction = false;
        try {
            // The sequence query must stay protected until commit: a second
            // request cannot observe this transaction's newly saved task yet.
            if (TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { lock.unlock(); }
                });
                unlockAfterTransaction = true;
            }
            int nextSequence = taskRepository.findFirstByTaskDateOrderByDailySequenceDesc(taskDate)
                    .map(task -> task.getDailySequence() + 1)
                    .orElse(1);
            if (nextSequence > 9999) {
                throw ApiException.conflict("TASK_DAILY_SEQUENCE_EXHAUSTED", "当天兑换码生成任务已达到 9999 次，请联系管理员处理");
            }
            RedemptionCodeTask task = new RedemptionCodeTask();
            task.setGroupingKey(groupingKey);
            task.setTaskDate(taskDate);
            task.setDailySequence(nextSequence);
            AuthUser actor = currentUser.require();
            task.setCreatedBy(actor.id());
            task.setCreatedByUsername(actor.username());
            return taskRepository.save(task);
        } finally {
            if (!unlockAfterTransaction) lock.unlock();
        }
    }

    private void applyRemoteOptions(RedemptionCodeBatch batch, RedemptionDtos.RemoteCreationOptionsRequest request) {
        if (request == null) throw ApiException.badRequest("REMOTE_BATCH_OPTIONS_REQUIRED", "请填写本批次的远端创建参数");
        if (batch.getRedemptionType().usesSpecialCode() && !Integer.valueOf(1).equals(request.keyNumber())) {
            throw ApiException.badRequest("SPECIAL_CODE_COUNT", "特殊兑换码每组只能生成 1 个码");
        }
        if (batch.getRedemptionType() == RedemptionCodeType.TG_DELIVERY
                && (request.keyNumber() == null || request.keyNumber() < 1 || request.keyNumber() > 100)) {
            throw ApiException.badRequest("TG_CODE_COUNT", "TG投放专用每组兑换码数量须为 1–100");
        }
        batch.setRemotePublishEnvironment(request.publishEnvironment());
        batch.setRemoteFlowTimes(request.flowTimes());
        batch.setRemoteCreationIntervalSeconds(request.creationIntervalSeconds());
        batch.setRemoteActivityRecharge(request.activityRecharge());
        batch.setRemoteActivityRechargeCount(request.activityRechargeCount());
        batch.setRemoteActivityId(request.activityId());
        batch.setRemoteKeyNumber(request.keyNumber());
        batch.setRemoteSingleUserLimit(request.singleUserLimit());
        batch.setRemoteSingleKeyLimit(request.singleKeyLimit());
        batch.setRemoteRequireBindBankCard(request.requireBindBankCard());
        batch.setRemoteRequireBindPhone(request.requireBindPhone());
        batch.setRemoteCheckUuid(request.checkUuid());
        batch.setRemoteUuidRewardLimit(request.uuidRewardLimit());
        batch.setRemoteCheckLoginIp(request.checkLoginIp());
        batch.setRemoteLoginIpRewardLimit(request.loginIpRewardLimit());
        batch.setRemoteCheckRegisterIp(request.checkRegisterIp());
        batch.setRemoteRegisterIpRewardLimit(request.registerIpRewardLimit());
    }

    private RedemptionDtos.RemoteCreationOptionsResponse remoteOptionsResponse(RedemptionCodeBatch batch) {
        if (batch.getRemoteConnectionId() == null && batch.getRemoteKeyNumber() == null) return null;
        return new RedemptionDtos.RemoteCreationOptionsResponse(batch.getRemotePublishEnvironment(), batch.getRemoteFlowTimes(), batch.getRemoteCreationIntervalSeconds(),
                batch.getRemoteActivityRecharge(), batch.getRemoteActivityRechargeCount(), batch.getRemoteActivityId(),
                batch.getRemoteKeyNumber(), batch.getRemoteSingleUserLimit(), batch.getRemoteSingleKeyLimit(),
                batch.getRemoteRequireBindBankCard(), batch.getRemoteRequireBindPhone(), batch.getRemoteCheckUuid(),
                batch.getRemoteUuidRewardLimit(), batch.getRemoteCheckLoginIp(), batch.getRemoteLoginIpRewardLimit(),
                batch.getRemoteCheckRegisterIp(), batch.getRemoteRegisterIpRewardLimit());
    }

    private void requireRange(LocalDate from, LocalDate to, int maximumDays, String action) {
        if (from == null || to == null || to.isBefore(from)) throw ApiException.badRequest("INVALID_CLAIM_DATE_RANGE", "请选择有效的领取日期范围");
        if (ChronoUnit.DAYS.between(from, to) + 1 > maximumDays) {
            throw ApiException.badRequest("CLAIM_DATE_RANGE_TOO_LARGE", action + "兑换码时最多选择 " + maximumDays + " 天");
        }
    }

    private void requireValidityOffsets(int fromOffset, int toOffset) {
        if (fromOffset < 0 || toOffset < fromOffset || toOffset > 365) {
            throw ApiException.badRequest("INVALID_VALID_TIME_RULE", "兑换码生效结束日不能早于生效开始日，且最多可延后 365 天");
        }
    }

    private String normalizeCode(String code) {
        String normalized = requiredText(code, "活动编码").toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z0-9][A-Z0-9_-]{1,79}")) {
            throw ApiException.badRequest("INVALID_CAMPAIGN_CODE", "活动编码仅支持大写字母、数字、下划线和连字符，长度为 2 到 80");
        }
        return normalized;
    }

    private String normalizeStatus(String status) {
        String normalized = requiredText(status, "活动状态").toUpperCase(Locale.ROOT);
        if (!CAMPAIGN_STATUSES.contains(normalized)) throw ApiException.badRequest("INVALID_CAMPAIGN_STATUS", "活动状态不合法");
        return normalized;
    }
    private BigDecimal normalizedAmount(BigDecimal value, String field) {
        DecimalUtils.requireNonNegative(field, value);
        return DecimalUtils.amount(value);
    }
    private void verifyVersion(Long actual, Long requested) {
        verifyVersion(actual, requested, "CAMPAIGN_VERSION_CONFLICT", "活动已被其他人修改，请刷新后重试");
    }
    private void verifyVersion(Long actual, Long requested, String code, String message) {
        if (requested == null || !Objects.equals(actual, requested)) throw ApiException.conflict(code, message);
    }
    private String requiredText(String value, String field) {
        String normalized = trimToNull(value);
        if (normalized == null) throw ApiException.badRequest("FIELD_REQUIRED", field + "不能为空");
        return normalized;
    }
    private String trimToNull(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    private List<List<Long>> normalizeTierLabelIds(RedemptionDtos.CodeGroupCreateRequest request, RedemptionCodeType redemptionType) {
        List<List<Long>> labels = request.tierLabelIds();
        if (labels.size() != request.tiers().size()) {
            throw ApiException.badRequest("INVALID_TIER_AUDIENCES", "每个充值档位都必须提供一个用户类型");
        }
        List<String> userTypes = request.tierUserTypes();
        boolean explicitUserTypes = userTypes != null && !userTypes.isEmpty();
        if (explicitUserTypes && userTypes.size() != request.tiers().size()) {
            throw ApiException.badRequest("INVALID_TIER_AUDIENCES", "每个充值档位都必须提供一个用户类型");
        }
        List<List<Long>> normalized = new ArrayList<>();
        for (int index = 0; index < request.tiers().size(); index++) {
            List<Long> tierLabels = labels.get(index) == null ? List.of() : labels.get(index);
            String userType = explicitUserTypes ? userTypes.get(index) : legacyUserType(redemptionType, request.tiers().get(index), tierLabels);
            if ("ALL_USERS".equals(userType)) {
                if (!tierLabels.isEmpty()) {
                    throw ApiException.badRequest("ALL_USERS_LABELS_NOT_ALLOWED", "全部用户档位不能同时配置标签 ID");
                }
                normalized.add(List.of());
                continue;
            }
            if (!"LABEL_USERS".equals(userType) || tierLabels.isEmpty() || tierLabels.stream().anyMatch(id -> id == null || id <= 0)) {
                throw ApiException.badRequest("REMOTE_TIER_LABEL_REQUIRED", "标签用户档位必须选择至少一个远端用户标签");
            }
            normalized.add(List.copyOf(tierLabels));
        }
        return normalized;
    }

    private String legacyUserType(RedemptionCodeType redemptionType, RedemptionDtos.TierRequest tier, List<Long> labels) {
        if (redemptionType == RedemptionCodeType.PREVIOUS_DAY_DEPOSIT
                && tier.minDepositAmount().signum() == 0 && labels.isEmpty()) return "ALL_USERS";
        return "LABEL_USERS";
    }

    private void validateLabelIds(RedemptionCodeType redemptionType, RedemptionCampaignTier tier, List<Long> labelIds) {
        if (labelIds != null && labelIds.stream().anyMatch(id -> id == null || id <= 0)) {
            throw ApiException.badRequest("REMOTE_TIER_LABEL_INVALID", "远端用户标签 ID 必须为正整数" + (tier.getDisplayName() == null ? "" : "：" + tier.getDisplayName()));
        }
    }
    private String serializeLabelIds(List<Long> labelIds) {
        try { return objectMapper.writeValueAsString(labelIds == null ? List.of() : labelIds); }
        catch (JsonProcessingException exception) { throw new IllegalStateException("无法保存远端用户标签", exception); }
    }
    private List<Long> parseLabelIds(String value) {
        if (value == null || value.isBlank()) return List.of();
        try { return objectMapper.readValue(value, new TypeReference<List<Long>>() { }); }
        catch (JsonProcessingException exception) { return List.of(); }
    }
}
