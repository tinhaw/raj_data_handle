package com.rajads.erp.redemption;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Exact group_desc and remark sent to the remote redemption configuration API. */
final class RedemptionRemoteDescription {
    private RedemptionRemoteDescription() { }

    static String forIssue(RedemptionCodeBatch batch, RedemptionCodeIssue issue, List<Long> labelIds) {
        return forFields(batch, issue.getClaimDate(), issue.getTgSequence(), issue.getMinDepositAmount(), labelIds.isEmpty());
    }

    static String forFields(RedemptionCodeBatch batch, LocalDate date, Integer sequence, BigDecimal deposit, boolean allUsers) {
        if (batch.getRedemptionType() == RedemptionCodeType.MINI_GAME) {
            return "小游戏" + MiniGameCodes.monthDay(date);
        }
        if (batch.getRedemptionType() == RedemptionCodeType.TG_DELIVERY) {
            if (sequence == null) throw new IllegalStateException("TG template sequence is missing");
            return "TG投放专用%02d%02d%02d".formatted(date.getMonthValue(),
                    date.getDayOfMonth(), sequence);
        }
        if (batch.getRedemptionType() == RedemptionCodeType.AGENT) {
            LocalDate effectiveDate = date.plusDays(batch.getValidFromDayOffset() == null ? 0 : batch.getValidFromDayOffset());
            String audience = allUsers ? "全部" : "存款" + deposit.stripTrailingZeros().toPlainString();
            return "%d-%02d代理%s".formatted(effectiveDate.getMonthValue(), effectiveDate.getDayOfMonth(), audience);
        }
        if (batch.getRedemptionType() == RedemptionCodeType.PREVIOUS_DAY_DEPOSIT) {
            return "NEW-" + compactMonthDay(date) + "存款" + deposit.stripTrailingZeros().toPlainString();
        }
        LocalDate depositEnd = date.minusDays(1);
        LocalDate depositStart = depositEnd.minusDays(batch.getLookbackDays().longValue() - 1);
        return "NEW-" + compactMonthDay(depositStart) + "到" + compactMonthDay(depositEnd) + "存款"
                + deposit.stripTrailingZeros().toPlainString();
    }

    private static String compactMonthDay(LocalDate date) { return "%d%02d".formatted(date.getMonthValue(), date.getDayOfMonth()); }
}
