package com.rajads.erp.redemption;

import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RedemptionCodeExcelExporterTest {
    private final RedemptionCodeExcelExporter exporter = new RedemptionCodeExcelExporter();

    @Test
    void legacyMiniGameWorkbookKeepsTheOriginalCode() throws Exception {
        var day = LocalDate.of(2026, 12, 15);
        var markets = java.util.stream.LongStream.rangeClosed(1, 4).mapToObj(id -> {
            var issue = new RedemptionDtos.CodeIssueResponse(id, id, id, "全部用户", BigDecimal.ZERO,
                    BigDecimal.ONE, day, day, day, "1215raj3000", "GENERATED", null, null,
                    null, 0L, BigDecimal.ONE, id, "CODE_IMPORTED", Long.toString(id), null, List.of());
            return new RedemptionCodeExcelExporter.MarketSheet("market" + id, null,
                    RedemptionCodeType.MINI_GAME, List.of(issue), day, day);
        }).toList();
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportMultiMarket(markets)))) {
            assertThat(book.getSheet("小游戏").getRow(1).getCell(1).getStringCellValue()).isEqualTo("1215raj3000");
        }
    }

    @Test
    void partialExportContainsOnlyImportedCodesAndNamesMissingConfigurations() throws Exception {
        var day = LocalDate.of(2026, 9, 22);
        var imported = new RedemptionDtos.CodeIssueResponse(1L, 1L, 1L, "代理全部", BigDecimal.ZERO,
                BigDecimal.ONE, day, day, day, "READY-1\nREADY-2", "GENERATED", null, null,
                null, 0L, BigDecimal.ONE, 1L, "CODE_IMPORTED", "226", null, List.of(),
                "9-23代理全部", "9-23代理全部");
        var missing = new RedemptionDtos.CodeIssueResponse(2L, 1L, 2L, "代理存款100", BigDecimal.valueOf(100),
                BigDecimal.ONE, day, day, day, null, "PENDING", null, null,
                null, 0L, BigDecimal.ONE, 1L, "PUBLISHED", "223", null, List.of(5001L),
                "9-22代理存款100", "9-22代理存款100");

        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportAvailableOnly(List.of(imported, missing))))) {
            var codes = workbook.getSheet("已入库兑换码");
            assertThat(codes.getLastRowNum()).isEqualTo(2);
            assertThat(codes.getRow(1).getCell(5).getStringCellValue()).isEqualTo("READY-1");
            assertThat(codes.getRow(2).getCell(5).getStringCellValue()).isEqualTo("READY-2");
            var unresolved = workbook.getSheet("未补齐配置");
            assertThat(unresolved.getLastRowNum()).isEqualTo(1);
            assertThat(unresolved.getRow(1).getCell(2).getStringCellValue()).isEqualTo("223");
            assertThat(unresolved.getRow(1).getCell(3).getStringCellValue()).isEqualTo("9-22代理存款100");
            assertThat(unresolved.getRow(1).getCell(4).getStringCellValue()).isEqualTo("9-22代理存款100");
        }
    }

    @Test
    void exportsEveryCodeInSingleAndMultiMarketWorkbooks() throws Exception {
        var day = LocalDate.of(2026, 9, 5);
        var tier = new RedemptionDtos.TierResponse(7L, "首档", BigDecimal.valueOf(100),
                BigDecimal.valueOf(5), BigDecimal.valueOf(5), 1, 0L);
        var campaign = new RedemptionDtos.CampaignResponse(1L, "MULTI", "多码活动", "ACTIVE", 7,
                null, List.of(tier), 5, 0, 0L, null, null);
        var codes = List.of("CODE-A", "CODE-B", "CODE-C", "CODE-D", "CODE-E");
        var issue = new RedemptionDtos.CodeIssueResponse(9L, 1L, 7L, "首档", BigDecimal.valueOf(100),
                BigDecimal.valueOf(5), day, day.minusDays(7), day.minusDays(1), String.join("\n", codes),
                "GENERATED", null, null, null, 0L, BigDecimal.valueOf(5), 1L, "CODE_IMPORTED", "cfg-multi", null, List.of());
        for (var type : RedemptionCodeType.values()) {
            if (type == RedemptionCodeType.MINI_GAME) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        exporter.export(campaign, List.of(issue), day, day, "RajWin", type))
                        .isInstanceOf(com.rajads.erp.shared.ApiException.class)
                        .hasMessageContaining("四个盘口");
                continue;
            }
            byte[] file = exporter.export(campaign, List.of(issue), day, day, "RajWin", type);
            try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file))) {
                int firstRow = type == RedemptionCodeType.TG_DELIVERY ? 1 : type == RedemptionCodeType.AGENT ? 2 : type == RedemptionCodeType.PREVIOUS_DAY_DEPOSIT ? 3 : 4;
                int step = type == RedemptionCodeType.SEVEN_DAY_DEPOSIT ? 2 : 1;
                for (int index = 0; index < codes.size(); index++) {
                    assertThat(workbook.getSheetAt(0).getRow(firstRow + index * step).getCell(1).getStringCellValue())
                            .isEqualTo(codes.get(index));
                }
            }
        }
        var markets = List.of(
                new RedemptionCodeExcelExporter.MarketSheet("RajWin", campaign, RedemptionCodeType.SEVEN_DAY_DEPOSIT, List.of(issue), day, day),
                new RedemptionCodeExcelExporter.MarketSheet("RajLuck", campaign, RedemptionCodeType.PREVIOUS_DAY_DEPOSIT, List.of(issue), day, day));
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportMultiMarket(markets)))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(3);
            for (var sheet : workbook) {
                var exported = new java.util.ArrayList<String>();
                for (var row : sheet) {
                    var cell = row.getCell(1);
                    if (cell != null && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING
                            && cell.getStringCellValue().startsWith("CODE-")) exported.add(cell.getStringCellValue());
                }
                assertThat(exported).containsAll(codes).hasSize(sheet.getSheetName().equals("All") ? 10 : 5);
            }
        }
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportMultiMarket(List.of(markets.get(1), markets.get(0)))))) {
            assertThat(workbook.getSheet("All").getPhysicalNumberOfRows()).isGreaterThan(5);
        }
    }

    @Test
    void tgExportListsEveryCodeWithItsConfigurationAndMarket() throws Exception {
        var day = LocalDate.of(2026, 12, 11);
        var tier = new RedemptionDtos.TierResponse(7L, "全部用户", BigDecimal.ZERO,
                BigDecimal.valueOf(17), BigDecimal.valueOf(27), 1, 0L);
        var campaign = new RedemptionDtos.CampaignResponse(1L, "TG", "TG投放专用", "ACTIVE", 7,
                null, List.of(tier), 100, 0, 0L, null, null);
        var codes = java.util.stream.IntStream.rangeClosed(1, 100).mapToObj(i -> "CODE-" + i).toList();
        var issue = new RedemptionDtos.CodeIssueResponse(9L, 1L, 7L, "全部用户", BigDecimal.ZERO,
                BigDecimal.valueOf(17), day, day.minusDays(7), day.minusDays(1), String.join("\n", codes),
                "GENERATED", null, null, null, 0L, BigDecimal.valueOf(27), 1L, "CODE_IMPORTED", "123", null,
                List.of(), "TG投放专用121101", "TG投放专用121101");
        var markets = List.of(
                new RedemptionCodeExcelExporter.MarketSheet("RajWin", campaign, RedemptionCodeType.TG_DELIVERY, List.of(issue), day, day),
                new RedemptionCodeExcelExporter.MarketSheet("RajLuck", campaign, RedemptionCodeType.TG_DELIVERY, List.of(issue), day, day));
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportMultiMarket(markets)))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(3);
            var sheet = workbook.getSheet("RajWin");
            assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("兑换码");
            assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("TG投放专用121101");
            assertThat(sheet.getRow(1).getCell(3).getStringCellValue()).isEqualTo("RajWin");
            assertThat(sheet.getRow(100).getCell(1).getStringCellValue()).isEqualTo("CODE-100");
            assertThat(workbook.getSheet("All").getRow(1).getCell(1).getStringCellValue()).isEqualTo("CODE-1");
            assertThat(workbook.getSheet("All").getRow(105).getCell(3).getStringCellValue()).isEqualTo("RajLuck");
        }
    }

    @Test
    void writesTheReferenceFixedHeaderCopyWhileKeepingDepositHeadersDynamic() throws Exception {
        RedemptionDtos.TierResponse tier = new RedemptionDtos.TierResponse(7L, "首档", new BigDecimal("100"),
                new BigDecimal("5"), new BigDecimal("17"), 1, 0L);
        RedemptionDtos.TierResponse secondTier = new RedemptionDtos.TierResponse(8L, "次档", new BigDecimal("555"),
                new BigDecimal("7"), new BigDecimal("57"), 2, 0L);
        RedemptionDtos.CampaignResponse campaign = new RedemptionDtos.CampaignResponse(1L, "DEPOSIT_7D", "八月充值活动",
                "ACTIVE", 7, null, List.of(tier, secondTier), 1, 0, 0L, null, null);
        RedemptionDtos.CodeIssueResponse issue = new RedemptionDtos.CodeIssueResponse(9L, 1L, 7L, "首档",
                new BigDecimal("100"), new BigDecimal("5"), LocalDate.of(2026, 8, 14),
                LocalDate.of(2026, 8, 7), LocalDate.of(2026, 8, 13), "=ABC123", "GENERATED", null, null, null, 0L,
                new BigDecimal("17"), 1L, "CODE_IMPORTED", "1555", null, List.of());

        byte[] file = exporter.export(campaign, List.of(issue), LocalDate.of(2026, 8, 14), LocalDate.of(2026, 8, 15));

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getSheetName()).isEqualTo("Bonus Codes");
            assertThat(sheet.getMergedRegions()).hasSize(6);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Ek Deposit = 7 Free Bonuses! 🎉 (Har Din Sirf Ek Baar) 🎁");
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("Date");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("Deposit:>100");
            assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("Deposit:>555");
            assertThat(sheet.getRow(2).getCell(1).getStringCellValue()).isEqualTo("Daily Bonus:₹3-17");
            assertThat(sheet.getRow(2).getCell(2).getStringCellValue()).isEqualTo("Daily Bonus:₹7-57");
            assertThat(sheet.getRow(3).getCell(1).getStringCellValue())
                    .isEqualTo("Aaj ₹100 deposit karo,\naur agle din se 7 din tak\nfree bonus pao!\n₹21 - ₹119 🤑");
            assertThat(sheet.getRow(3).getCell(2).getStringCellValue())
                    .isEqualTo("Aaj ₹500 deposit karo,\naur agle din se 7 din tak\nfree bonus pao!\n₹49 - ₹399 🤑");
            assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).isEqualTo("Bonus Claim Time 14/08 ⏰");
            assertThat(sheet.getRow(5).getCell(0).getStringCellValue()).isEqualTo("Deposit time: (07/08—13/08)");
            assertThat(sheet.getRow(4).getCell(0).getCellStyle().getFillForegroundColor()).isEqualTo(IndexedColors.BRIGHT_GREEN.getIndex());
            assertThat(sheet.getRow(4).getCell(1).getStringCellValue()).isEqualTo("'=ABC123");
            assertThat(sheet.getRow(6).getCell(1).getStringCellValue()).isEqualTo("Pending");
        }
    }

    @Test
    void usesTheRemoteMarketNameForTheWorksheet() throws Exception {
        RedemptionDtos.TierResponse tier = new RedemptionDtos.TierResponse(7L, "首档", new BigDecimal("100"),
                new BigDecimal("5"), new BigDecimal("17"), 1, 0L);
        RedemptionDtos.CampaignResponse campaign = new RedemptionDtos.CampaignResponse(1L, "DEPOSIT_7D", "八月充值活动",
                "ACTIVE", 7, null, List.of(tier), 1, 0, 0L, null, null);

        byte[] file = exporter.export(campaign, List.of(), LocalDate.of(2026, 8, 14), LocalDate.of(2026, 8, 14), "RajSpin");

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            assertThat(workbook.getSheetAt(0).getSheetName()).isEqualTo("RajSpin");
        }
    }
}
