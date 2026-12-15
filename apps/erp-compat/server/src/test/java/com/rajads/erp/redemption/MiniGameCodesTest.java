package com.rajads.erp.redemption;

import com.rajads.erp.shared.ApiException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class MiniGameCodesTest {
    @Test void dailyCapacityAndFormat() {
        var day = LocalDate.of(2026, 1, 5);
        var codes = MiniGameCodes.draw(day, 5000, Set.of("0105rajg1000"), Set.of("0105rajg1001"));
        assertThat(codes).hasSize(5000).doesNotHaveDuplicates().doesNotContain("0105rajg1000", "0105rajg1001")
                .allMatch(code -> code.matches("0105rajg[1-9][0-9]{3}"));
        assertThat(MiniGameCodes.draw(day, 1, Set.of(), Set.of())).hasSize(1);
        for (int n : new int[]{0,5001})
            assertThatThrownBy(() -> MiniGameCodes.draw(day, n, Set.of(), Set.of())).isInstanceOf(ApiException.class);
        for (var code : Set.of("0105raj0001", "0105raj999", "0106raj1000", "0105RAJ1000", "rajgame1234",
                "0105rajg0001", "0105rajg999", "0106rajg1000", "0105rajG1000", "0105rajg10000"))
            assertThatThrownBy(() -> MiniGameCodes.validateSavedCode(day, code)).isInstanceOf(ApiException.class);
        MiniGameCodes.validateSavedCode(day, "0105rajg1000");
        MiniGameCodes.validateSavedCode(day, "0105rajg9999");
    }

    @Test void dailyDepositAndSavedGameCodesKeepTheirOriginalIdentity() {
        var day = LocalDate.of(2026, 12, 15);
        assertThat(RedemptionCodeType.PREVIOUS_DAY_DEPOSIT.specialCode(day, BigDecimal.valueOf(3000)))
                .isEqualTo("1215raj3000");
        var batch = new RedemptionCodeBatch();
        batch.setRedemptionType(RedemptionCodeType.MINI_GAME);
        var issue = new RedemptionCodeIssue();
        issue.setClaimDate(day);
        for (String saved : Set.of("1215raj3000", "1215rajg3000")) {
            issue.setGameCode(saved);
            assertThat(batch.specialCode(issue)).isEqualTo(saved);
        }
    }
}
