package com.rajads.erp.redemption;

import com.rajads.erp.shared.ApiException;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class MiniGameCodesTest {
    @Test void dailyCapacityAndFormat() {
        var day = LocalDate.of(2026, 1, 5);
        var codes = MiniGameCodes.draw(day, 5000, Set.of("0105raj1000"), Set.of("0105raj1001"));
        assertThat(codes).hasSize(5000).doesNotHaveDuplicates().doesNotContain("0105raj1000", "0105raj1001")
                .allMatch(code -> code.matches("0105raj[1-9][0-9]{3}"));
        assertThat(MiniGameCodes.draw(day, 1, Set.of(), Set.of())).hasSize(1);
        for (int n : new int[]{0,5001})
            assertThatThrownBy(() -> MiniGameCodes.draw(day, n, Set.of(), Set.of())).isInstanceOf(ApiException.class);
        for (var code : Set.of("0105raj0001","0105raj999","0106raj1000","0105RAJ1000","rajgame1234"))
            assertThatThrownBy(() -> MiniGameCodes.validateCode(day, code)).isInstanceOf(ApiException.class);
        MiniGameCodes.validateCode(day, "0105raj1000");
    }
}
