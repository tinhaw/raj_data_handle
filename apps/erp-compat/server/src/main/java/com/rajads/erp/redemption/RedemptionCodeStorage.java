package com.rajads.erp.redemption;

import com.rajads.erp.shared.ApiException;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Atomic, idempotent storage of the complete set of codes belonging to one remote configuration. */
@Component
@RequiredArgsConstructor
public class RedemptionCodeStorage {
    private final EntityManager entityManager;

    public int store(RedemptionCodeIssue issue, RedemptionCodeBatch batch, List<String> values) {
        return store(issue, batch, values, false);
    }

    /** Only the verified native download path may admit the same code under a different remote configuration. */
    int storeDownloaded(RedemptionCodeIssue issue, RedemptionCodeBatch batch, List<String> values) {
        return store(issue, batch, values, true);
    }

    private int store(RedemptionCodeIssue issue, RedemptionCodeBatch batch, List<String> values, boolean downloaded) {
        RedemptionRewardCheck.requireReady(issue);
        if (issue.getReusedFromIssue() != null) throw new IllegalArgumentException("Only a canonical owner may store codes");
        int expected = RedemptionRemoteOperationService.effectiveKeyNumber(issue, batch);
        List<String> codes = values.stream().map(String::trim).toList();
        if (batch.getRedemptionType() == RedemptionCodeType.MINI_GAME
                && !codes.equals(List.of(batch.specialCode(issue)))) {
            throw ApiException.conflict("MINI_GAME_CODE_MISMATCH", "小游戏兑换码与创建时的码串不一致，不能入库");
        }
        if (codes.size() != expected) throw ApiException.badRequest("REDEMPTION_CODE_COUNT_MISMATCH",
                "每组应有 " + expected + " 个兑换码，实际收到 " + codes.size() + " 个");
        if (codes.stream().anyMatch(code -> code.isBlank() || code.length() > 255 || code.contains("\n") || code.contains("\r"))) {
            throw ApiException.badRequest("INVALID_REDEMPTION_CODE", "兑换码格式无效");
        }
        List<String> normalized = codes.stream().map(code -> code.toLowerCase(Locale.ROOT)).toList();
        if (new HashSet<>(normalized).size() != codes.size()) throw ApiException.badRequest("DUPLICATE_REDEMPTION_CODE", "兑换码文件包含重复号码");
        var recovery = issue.getCurrentRecovery();
        boolean generationImport = recovery != null && "COMPLETED".equals(recovery.getStatus())
                && !"GENERATED".equals(issue.getState()) && recovery.getNewConfigurationId().equals(issue.getRemoteConfigurationId());
        if (!generationImport && !issue.getCodes().isEmpty()) {
            if (!new HashSet<>(issue.getCodes()).equals(new HashSet<>(codes))) {
                throw ApiException.conflict("REDEMPTION_CODE_LOCKED", "该远端配置已导入其他兑换码，不能覆盖");
            }
            return 0;
        }
        lockInventoryCodes(issue.getRemoteMarketId(), normalized);
        var conflicts = entityManager.createQuery("""
                select i.id, coalesce(i.inventoryConfigurationId,i.remoteConfigurationId), lower(c.value)
                from RedemptionCodeIssue i join i.codes c
                where i.remoteMarketId = :market and i.id <> :id and lower(c.value) in :codes
                union
                select i.id, coalesce(i.inventoryConfigurationId,i.remoteConfigurationId), lower(i.redemptionCode)
                from RedemptionCodeIssue i
                where i.remoteMarketId = :market and i.id <> :id and lower(i.redemptionCode) in :codes
                union
                select h.ownerIssueId, h.configurationId, lower(h.code) from RedemptionHistoricalCode h
                where h.remoteMarketId = :market and h.ownerIssueId <> :id and lower(h.code) in :codes
                """, InventoryMatch.class)
                .setParameter("codes", normalized).setParameter("id", issue.getId())
                .setParameter("market", issue.getRemoteMarketId()).getResultList();
        for (var match : conflicts) {
            String configuration = issue.getRemoteConfigurationId();
            if (!downloaded || !nativeId(configuration) || !nativeId(match.configuration())
                    || configuration.equals(match.configuration()) || issue.getRemoteMarketId() <= 0
                    || (batch.getRedemptionType().usesSpecialCode() && expected != 1)
                    || !eligibleCode(issue, batch, match.code())) throw collision();

            var other = entityManager.find(RedemptionCodeIssue.class, match.owner());
            if (other == null || other.getReusedFromIssue() != null || other.getBatchId() == null
                    || !eligibleCode(other, entityManager.find(RedemptionCodeBatch.class, other.getBatchId()), match.code()))
                throw collision();
        }
        // Bind the inventory to the exact configuration before Hibernate writes the head and collection.
        // Recovery retains the old generation in history; aliases never receive their own copy.
        issue.setInventoryConfigurationId(issue.getRemoteConfigurationId());
        issue.setCodes(codes);
        return codes.size();
    }
    // Serialize the ownership check with other downloads and manual imports. The database
    // triggers use the same locks; take them in code order before reading existing owners.
    private void lockInventoryCodes(Long market, List<String> codes) {
        entityManager.unwrap(org.hibernate.Session.class).doWork(connection -> {
            if (!connection.getMetaData().getDatabaseProductName().equals("PostgreSQL")) return;
            var values = connection.createArrayOf("text", codes.toArray(String[]::new));
            try (var statement = connection.prepareStatement("""
                    select pg_advisory_xact_lock(hashtextextended(? || ':' || code, 0))
                    from (select unnest(cast(? as text[])) as code order by code) ordered_codes
                    """)) {
                statement.setString(1, market.toString());
                statement.setArray(2, values);
                statement.execute();
            } finally {
                values.free();
            }
        });
    }

    record InventoryMatch(Long owner, String configuration, String code) {}

    private static boolean eligibleCode(RedemptionCodeIssue issue, RedemptionCodeBatch batch, String code) {
        if (batch == null) return false;
        if (batch.getRedemptionType() == RedemptionCodeType.AGENT
                || batch.getRedemptionType() == RedemptionCodeType.TG_DELIVERY) return true;
        return batch.getRedemptionType().usesSpecialCode()
                && Objects.equals(batch.getRemoteKeyNumber(), 1) && issue.getClaimDate() != null
                && issue.getMinDepositAmount() != null
                && batch.specialCode(issue).equalsIgnoreCase(code);
    }

    private static boolean nativeId(String value) { return value != null && value.matches("[1-9][0-9]*"); }

    private static ApiException collision() {
        return ApiException.conflict("REDEMPTION_CODE_EXISTS", "发现已有同码库存，请核对盘口、远端配置 ID 和兑换码类型后重试下载");
    }
}
