package com.rajads.erp.redemption;

import com.rajads.erp.shared.ApiException;
import com.rajads.erp.redemption.RedemptionDtos.CodeGroupCreateRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

/** A single daily draw is shared by the four markets. The draw is never repeated on retry. */
final class MiniGameCodes {
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MMdd", Locale.ROOT);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String MARKER = "rajg";
    private static final Pattern SUFFIX = Pattern.compile("[1-9][0-9]{3}");

    record Draft(@NotNull LocalDate from, @NotNull LocalDate to, @Min(1) @Max(5000) int dailyCount,
                 @NotNull @Size(min=4, max=4) Set<@NotNull @Positive Long> marketIds, boolean checkRemote) {}
    record Preview(Map<LocalDate, List<String>> codes, RedemptionDuplicateCheckService.Result check,
                   Map<Long,Integer> creatorCounts) {}
    record Create(@NotNull @Size(min=4, max=4) List<@NotNull @Valid CodeGroupCreateRequest> groups,
                  @Min(1) @Max(5000) int dailyCount,
                  @NotEmpty @Size(max=366) Map<LocalDate, @NotEmpty @Size(max=5000) List<@NotNull String>> codes) {}

    static String monthDay(LocalDate date) { return date.format(MONTH_DAY); }

    private static boolean matches(String code, String prefix) {
        return code != null && code.startsWith(prefix)
                && SUFFIX.matcher(code).region(prefix.length(), code.length()).matches();
    }

    // Only persisted tasks can carry the original "raj" marker. Never rename them on retry.
    static void validateSavedCode(LocalDate day, String code) {
        String date = monthDay(day);
        if (!matches(code, date + MARKER) && !matches(code, date + "raj"))
            throw ApiException.badRequest("MINI_GAME_CODE", "已保存的小游戏码串格式或兑换日期不正确");
    }

    static List<String> draw(LocalDate day, int count, Set<String> used, Set<String> pending) {
        if (count < 1 || count > 5000) throw ApiException.badRequest("MINI_GAME_COUNT", "每天数量须为 1–5000");
        String prefix = monthDay(day) + MARKER;
        List<String> fresh = new ArrayList<>(9000);
        List<String> previous = new ArrayList<>();
        for (int i = 1000; i <= 9999; i++) {
            String code = prefix + i;
            if (!pending.contains(code)) (used.contains(code) ? previous : fresh).add(code);
        }
        Collections.shuffle(fresh, RANDOM);
        // Historical records are advisory. If needed, present them through the normal review.
        if (fresh.size() < count) {
            Collections.shuffle(previous, RANDOM);
            fresh.addAll(previous);
        }
        if (fresh.size() < count)
            throw ApiException.conflict("MINI_GAME_RESERVED", day + " 的可选号码不足，部分码串已分配给待创建任务");
        return List.copyOf(fresh.subList(0, count));
    }

    static void validate(Create request) {
        var first = request.groups().getFirst();
        var markets = new HashSet<Long>();
        for (var group : request.groups()) {
            if (group.redemptionType() != RedemptionCodeType.MINI_GAME || !markets.add(group.remoteMarketId())
                    || !group.claimDateFrom().equals(first.claimDateFrom()) || !group.claimDateTo().equals(first.claimDateTo())
                    || group.exportGroupKey() == null || group.exportGroupKey().isBlank()
                    || !group.exportGroupKey().equals(first.exportGroupKey())
                    || !Objects.equals(group.duplicateReview(), first.duplicateReview())
                    || !group.tiers().equals(first.tiers()) || !group.remoteOptions().equals(first.remoteOptions())
                    || Objects.requireNonNullElse(group.validFromDayOffset(), 0) != 0
                    || Objects.requireNonNullElse(group.validToDayOffset(), 0) != 0) {
                throw ApiException.badRequest("MINI_GAME_MARKETS", "小游戏须选择四个不同盘口，共用同一任务和兑换日期，仅限当天有效");
            }
            var options = group.remoteOptions();
            if (group.tiers().size() != 1 || group.tiers().getFirst() == null
                    || group.tiers().getFirst().minDepositAmount().signum() != 0
                    || !List.of("ALL_USERS").equals(group.tierUserTypes())
                    || !List.of(List.of()).equals(group.tierLabelIds())
                    || options.activityRecharge() != null || options.activityRechargeCount() != null || options.activityId() != null
                    || options.singleKeyLimit() != 1 || options.singleUserLimit() != 1
                    || !options.checkUuid() || options.uuidRewardLimit() != 1
                    || !options.checkLoginIp() || options.loginIpRewardLimit() != 1
                    || !options.checkRegisterIp() || options.registerIpRewardLimit() != 1) {
                throw ApiException.badRequest("MINI_GAME_OPTIONS", "小游戏须面向全部用户，无充值门槛，每码、用户、设备及登录和注册 IP 均限一次");
            }
            var tier = group.tiers().getFirst();
            if (tier.bonusAmount().stripTrailingZeros().scale() > 0 || tier.bonusMaxAmount() == null
                    || tier.bonusMaxAmount().stripTrailingZeros().scale() > 0 || tier.bonusMaxAmount().compareTo(tier.bonusAmount()) < 0)
                throw ApiException.badRequest("MINI_GAME_REWARD", "请填写有效的整数兑换金额上下限");
        }
        long days = ChronoUnit.DAYS.between(first.claimDateFrom(), first.claimDateTo()) + 1;
        if (days != request.codes().size()) throw ApiException.badRequest("MINI_GAME_DATES", "小游戏码串日期不完整");
        for (var day = first.claimDateFrom(); !day.isAfter(first.claimDateTo()); day = day.plusDays(1)) {
            var codes = request.codes().get(day);
            if (codes == null || codes.size() != request.dailyCount() || new HashSet<>(codes).size() != codes.size())
                throw ApiException.badRequest("MINI_GAME_COUNT", "小游戏码串数量不符或同日重复");
            String prefix = monthDay(day) + MARKER;
            for (String code : codes) {
                if (!matches(code, prefix))
                    throw ApiException.badRequest("MINI_GAME_CODE", "新小游戏码串须为兑换日 MMdd + rajg + 四位数字（1000–9999），请重新生成");
            }
        }
    }
}
