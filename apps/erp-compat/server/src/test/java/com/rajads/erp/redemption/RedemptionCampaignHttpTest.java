package com.rajads.erp.redemption;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajads.erp.config.RemoteOperationGate;
import com.rajads.erp.shared.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest
@AutoConfigureMockMvc
class RedemptionCampaignHttpTest {
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @MockBean private RemoteGiftCodeBackendClient remoteGiftCodeBackendClient;
    @MockBean private RemoteOperationGate remoteOperationGate;
    @Autowired private RedemptionCodeIssueRepository issueRepository;
    @Autowired private TransactionTemplate transactionTemplate;

    @Test
    void adminCanCreateTieredCampaign() throws Exception {
        MockHttpSession session = login();
        String request = """
                {"code":"deposit_7d_aug","name":"八月七天充值活动","lookbackDays":7,
                 "tiers":[
                   {"displayName":"入门档","minDepositAmount":100,"bonusAmount":17,"sortOrder":1},
                   {"displayName":"进阶档","minDepositAmount":500,"bonusAmount":57,"sortOrder":2}
                 ]}
                """;
        MvcResult created = mockMvc.perform(post("/api/v1/redemption-campaigns").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("DEPOSIT_7D_AUG"))
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.tiers.length()").value(2))
                .andReturn();
        JsonNode body = objectMapper.readTree(created.getResponse().getContentAsString());
        long id = body.at("/data/id").asLong();

        mockMvc.perform(get("/api/v1/redemption-campaigns/" + id).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tiers[0].minDepositAmount").value(100));
    }

    @Test
    void adminCanCreateAnActiveCodeGroupWithItsInitialRemoteBatch() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"GROUP_CREATE_MARKET","name":"兑换码组测试盘口","baseUrl":"https://group-create.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        long connectionId = data(mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"group-create-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        when(remoteGiftCodeBackendClient.tags(any())).thenReturn(List.of(
                new RemoteGiftCodeBackendClient.RemoteTag(901091, "近7天充值100-499"),
                new RemoteGiftCodeBackendClient.RemoteTag(901092, "近7天充值500-1999")));

        MvcResult groupResult = mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"group_create_aug","name":"八月兑换码组","claimDateFrom":"2026-08-20","claimDateTo":"2026-08-21","validFromDayOffset":1,"validToDayOffset":2,"lookbackDays":7,
                                 "tiers":[{"displayName":"近7天充值100-499","minDepositAmount":100,"bonusAmount":1,"bonusMaxAmount":3,"sortOrder":1},{"displayName":"近7天充值500-1999","minDepositAmount":500,"bonusAmount":5,"bonusMaxAmount":7,"sortOrder":2}],
                                 "remoteMarketId":%s,"redemptionType":"SEVEN_DAY_DEPOSIT","tierUserTypes":["LABEL_USERS","ALL_USERS"],"tierLabelIds":[[901091],[]],
                                 "remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,"activityRecharge":500,"activityRechargeCount":3,"activityId":456,"keyNumber":1,"singleUserLimit":1,"singleKeyLimit":2,"requireBindBankCard":false,"requireBindPhone":true,"checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,"checkRegisterIp":true,"registerIpRewardLimit":1}}
                                """.formatted(marketId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.status").value("CREATING"))
                .andExpect(jsonPath("$.data.batch.taskId").isNumber())
                .andExpect(jsonPath("$.data.batch.taskNumber").value(matchesPattern("\\d{12}")))
                .andExpect(jsonPath("$.data.batch.subtaskNumber").value(matchesPattern("\\d{12}-\\d{3}")))
                .andExpect(jsonPath("$.data.batch.operatorUsername").value("admin"))
                .andExpect(jsonPath("$.data.batch.expectedCodeCount").value(4))
                .andExpect(jsonPath("$.data.batch.validFromDayOffset").value(1))
                .andExpect(jsonPath("$.data.batch.validToDayOffset").value(2))
                .andExpect(jsonPath("$.data.batch.remoteConnectionId").value(connectionId))
                .andExpect(jsonPath("$.data.batch.remoteOptions.activityRecharge").value(500))
                .andExpect(jsonPath("$.data.batch.remoteOptions.activityRechargeCount").value(3))
                .andExpect(jsonPath("$.data.batch.remoteOptions.activityId").value(456))
                .andExpect(jsonPath("$.data.batch.remoteOptions.creationIntervalSeconds").value(5))
                .andExpect(jsonPath("$.data.issues[0].remoteLabelIds[0]").value(901091))
                .andExpect(jsonPath("$.data.issues[1].remoteLabelIds").isEmpty())
                .andReturn();

        long allUsersIssueId = data(groupResult).at("/issues/1/id").asLong();
        when(remoteGiftCodeBackendClient.create(any(), any())).thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("all-users-seven-day", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("all-users-seven-day-group");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + allUsersIssueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk());
        ArgumentCaptor<RemoteGiftCodeBackendClient.CreateConfigurationRequest> allUsersRequest = ArgumentCaptor.forClass(RemoteGiftCodeBackendClient.CreateConfigurationRequest.class);
        verify(remoteGiftCodeBackendClient).create(any(), allUsersRequest.capture());
        assertThat(allUsersRequest.getValue().allUsers()).isTrue();
        assertThat(allUsersRequest.getValue().labelIds()).isEmpty();
        assertThat(allUsersRequest.getValue().giftCode()).isEqualTo("0820raj7days500");
        assertThat(allUsersRequest.getValue().validFrom()).isEqualTo(java.time.LocalDate.of(2026, 8, 21));
        assertThat(allUsersRequest.getValue().validTo()).isEqualTo(java.time.LocalDate.of(2026, 8, 22));

        mockMvc.perform(get("/api/v1/redemption-campaigns").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].code").value("GROUP_CREATE_AUG"))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"));

        transactionTemplate.executeWithoutResult(status -> {
            var storedIssue = issueRepository.findById(allUsersIssueId).orElseThrow();
            storedIssue.setCodes(List.of("GROUP-CREATE-OVERVIEW-CODE"));
            storedIssue.setWorkflowStatus("CODE_IMPORTED");
            issueRepository.saveAndFlush(storedIssue);
        });
        long batchId = data(groupResult).at("/batch/id").asLong();
        JsonNode overviews = data(mockMvc.perform(get("/api/v1/redemption-campaigns/batches/overview").session(session))
                .andExpect(status().isOk()).andReturn());
        JsonNode overview = null;
        for (JsonNode item : overviews) if (item.path("batch").path("id").asLong() == batchId) overview = item;
        assertThat(overview).isNotNull();
        assertThat(overview.path("batch").path("importedCount").asInt()).isEqualTo(1);
        JsonNode overviewIssue = null;
        for (JsonNode item : overview.path("issues")) if (item.path("id").asLong() == allUsersIssueId) overviewIssue = item;
        assertThat(overviewIssue).isNotNull();
        assertThat(overviewIssue.path("redemptionCode").asText("")).isEmpty();
        assertThat(overviewIssue.path("redemptionCodes").size()).isZero();
        mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + batchId).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issues[1].redemptionCode").value("GROUP-CREATE-OVERVIEW-CODE"));
    }

    private long gameMarket(MockHttpSession session, int index) throws Exception {
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"GAME_MARKET_%d","name":"小游戏测试盘口%d","baseUrl":"https://game-market-%d.example.com","enabled":true}
                                """.formatted(index,index,index)))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"game-admin-%d","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(index,marketId)))
                .andExpect(status().isOk());
        return marketId;
    }

    @Autowired private MiniGameJobs gameJobs;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired private RedemptionRemoteOperationService operations;
    @Autowired private RedemptionDeletionService deletions;
    @Autowired private RedemptionCodeBatchRepository batches;

    @Test
    void backgroundGameReservesOneLanePerMarketAndDoesNotReplayUncertainWrites() throws Exception {
        var session = login();
        var ids = new java.util.ArrayList<Long>();
        for (int i=11;i<=14;i++) ids.add(gameMarket(session,i));
        var request = objectMapper.createObjectNode().put("dailyCount", 2);
        request.putObject("codes").putArray("2026-12-15").add("1215rajg1234").add("1215rajg6789");
        var groups = request.putArray("groups");
        for (var id : ids) {
            groups.add(objectMapper.readTree("""
                {"code":"bg_game_%d","name":"小游戏","claimDateFrom":"2026-12-15","claimDateTo":"2026-12-15","lookbackDays":7,
                 "tiers":[{"displayName":"全部用户","minDepositAmount":0,"bonusAmount":1,"bonusMaxAmount":3,"sortOrder":1}],
                 "remoteMarketId":%d,"redemptionType":"MINI_GAME","tierUserTypes":["ALL_USERS"],"tierLabelIds":[[]],
                 "exportGroupKey":"GAME_BACKGROUND","remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,
                 "keyNumber":1,"singleUserLimit":1,"singleKeyLimit":1,"requireBindBankCard":false,"requireBindPhone":true,
                 "checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,
                 "checkRegisterIp":true,"registerIpRewardLimit":1}}
                """.formatted(id,id)));
        }
        var plan = objectMapper.treeToValue(request, MiniGameCodes.Create.class);
        var actor = new com.rajads.erp.identity.AuthUser(1L, "game-operator", "", "Game", true, false,
                java.util.Set.of(), java.util.Set.of("REDEMPTION_MANAGE","REDEMPTION_GENERATE","REDEMPTION_VIEW","REDEMPTION_STATS_SYNC"));
        var security = org.springframework.security.core.context.SecurityContextHolder.getContext();
        security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                actor,null,actor.getAuthorities()));
        var worker = new MiniGameWorker(jdbc, transactionTemplate.getTransactionManager(),operations,
                deletions,issueRepository,batches,null);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gameJobs.start(
                    new MiniGameJobs.Start(plan,"00:00",true,false))).isInstanceOf(ApiException.class);
            long taskId = gameJobs.start(new MiniGameJobs.Start(plan,"00:00",true,true));
            assertThat(gameJobs.status(taskId).get("managed")).isEqualTo(true);
            gameJobs.control(taskId,"pause");
            assertThat(transactionTemplate.execute(s -> worker.claim()) == null).isTrue();
            gameJobs.control(taskId,"resume");
            var jobs = new java.util.ArrayList<MiniGameWorker.Job>();
            for (int i=0;i<4;i++) jobs.add(transactionTemplate.execute(s -> worker.claim()));
            assertThat(jobs).doesNotContainNull().extracting(MiniGameWorker.Job::batch).doesNotHaveDuplicates();
            assertThat(transactionTemplate.execute(s -> worker.claim()) == null).isTrue();
            var first = jobs.getFirst();
            assertThat(batches.findById(first.batch()).orElseThrow().isBackgroundGame()).isTrue();
            assertThat(issueRepository.gameReceiptExceptions(taskId)).isEmpty();
            jdbc.update("update erp_compat_redemption_code_issues set workflow_status='CREATING_REMOTE' where batch_id=?",first.batch());
            worker.execute(first);
            assertThat(jdbc.queryForObject("select state from erp_compat_game_jobs where id=?",String.class,first.id())).isEqualTo("BLOCKED");
            verify(remoteGiftCodeBackendClient,org.mockito.Mockito.never()).create(any(),any());
            var second = jobs.get(1);
            when(remoteGiftCodeBackendClient.create(any(),any()))
                .thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("39888", "game-bg"));
            when(remoteGiftCodeBackendClient.findGroupKey(any(),any(),any())).thenReturn("game-bg");
            worker.execute(second);
            assertThat(jdbc.queryForObject("select processed from erp_compat_game_jobs where id=?",Integer.class,second.id())).isEqualTo(1);
            assertThat(issueRepository.gameReceiptExceptions(taskId)).isEmpty();
            var target = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(second.batch()).stream()
                    .filter(i -> "39888".equals(i.getRemoteConfigurationId())).findFirst().orElseThrow();
            var repo = org.mockito.Mockito.mock(RedemptionCodeIssueRepository.class);
            var delete = org.mockito.Mockito.mock(RedemptionDeletionService.class);
            var cleanup = new MiniGameWorker(jdbc, transactionTemplate.getTransactionManager(), operations,delete,repo,batches,null);
            // Use a past business day regardless of the test machine clock.
            target.setClaimDate(java.time.LocalDate.of(2020,12,15));
            var job = new MiniGameWorker.Job(second.id(),second.batch(),1L,"CLEANUP",target.getClaimDate(),0,"unused",second.account(),second.market());
            when(repo.existsByReusedFromIssueId(target.getId())).thenReturn(true);
            assertThat(cleanup.cleanup(job,target)).isTrue();
            org.mockito.Mockito.verifyNoInteractions(delete);
            when(repo.existsByReusedFromIssueId(target.getId())).thenReturn(false);
            jdbc.update("""
                insert into erp_compat_game_cleanup(issue_id,job_id,configuration_id,group_key,issue_version,game_code)
                values(?,?,'39888','game-bg',?,?)
                """,target.getId(),job.id(),target.getRowVersion(),target.getGameCode());
            var snap = org.mockito.Mockito.mock(RedemptionRecoveryService.Snapshot.class);
            when(snap.ownerId()).thenReturn(target.getId());
            when(snap.issueVersion()).thenReturn(target.getRowVersion());
            when(snap.code()).thenReturn(target.getGameCode());
            when(snap.linkedIssueIds()).thenReturn(List.of(target.getId()));
            when(snap.sharedBatches()).thenReturn(List.of(new RedemptionRecoveryService.BatchVersion(second.batch(),1L)));
            var remote = objectMapper.createObjectNode().put("giftCode",target.getGameCode()).put("groupKey","game-bg");
            when(delete.preview(target.getId(),target.getRowVersion())).thenReturn(
                    new RedemptionDeletionService.View(1L,1L,"CHECKED","39888",snap,remote,null,null));
            when(delete.confirm(any(),any())).thenReturn(
                    new RedemptionDeletionService.View(1L,2L,"DELETED","39888",snap,remote,null,null));
            assertThat(cleanup.cleanup(job,target)).isFalse();
            verify(delete).confirm(target.getId(),new RedemptionDeletionService.Confirm(1L,1L,true,"39888",false));
            target.setRemoteDeletionState("UNKNOWN");
            final var held = job;
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> cleanup.cleanup(held,target)).isInstanceOf(ApiException.class);
            verify(delete).confirm(any(),any());
            cleanup.close();
            gameJobs.settings(taskId,new MiniGameJobs.Settings("00:30",false,0));
            assertThat(jdbc.queryForObject("select auto_delete from erp_compat_game_schedules where task_id=?",Boolean.class,taskId)).isFalse();
            jdbc.update("update erp_compat_game_jobs set state='CANCELLED' where task_id=?",taskId);
        } finally {
            worker.close();
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    void gameDrawCreatesOneFourMarketTaskAndOnlyExportsMatchingImportedCodes() throws Exception {
        var session = login();
        String base = "/api/v1/redemption-campaigns";
        var ids = new java.util.ArrayList<Long>();
        for (int i = 1; i <= 4; i++) ids.add(gameMarket(session, i));
        String draft = """
                {"from":"2026-12-15","to":"2026-12-16","dailyCount":2,"marketIds":%s}
                """.formatted(ids);
        var preview = data(mockMvc.perform(post(base + "/groups/mini-game/preview").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(draft))
                .andExpect(status().isOk()).andReturn());
        assertThat(preview.at("/check/checkedCodes").asInt()).isEqualTo(16);
        for (String date : List.of("2026-12-15", "2026-12-16")) {
            for (var code : preview.get("codes").get(date)) {
                assertThat(code.asText()).matches("12" + date.substring(8) + "rajg[1-9][0-9]{3}");
            }
        }
        var request = objectMapper.createObjectNode().put("dailyCount", 2);
        request.set("codes", preview.path("codes"));
        var groups = request.putArray("groups");
        for (var id : ids) {
            groups.add(objectMapper.readTree("""
                {"code":"game_%d","name":"小游戏","claimDateFrom":"2026-12-15","claimDateTo":"2026-12-16","lookbackDays":7,
                 "tiers":[{"displayName":"全部用户","minDepositAmount":0,"bonusAmount":1,"bonusMaxAmount":3,"sortOrder":1}],
                 "remoteMarketId":%d,"redemptionType":"MINI_GAME","tierUserTypes":["ALL_USERS"],"tierLabelIds":[[]],
                 "exportGroupKey":"GAME_TEST","remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,
                 "keyNumber":1,"singleUserLimit":1,"singleKeyLimit":1,"requireBindBankCard":false,"requireBindPhone":true,
                 "checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,
                 "checkRegisterIp":true,"registerIpRewardLimit":1}}
                """.formatted(id,id)));
        }
        var oldPreview = request.deepCopy();
        ((com.fasterxml.jackson.databind.node.ArrayNode) oldPreview.at("/codes/2026-12-15"))
                .set(0, objectMapper.getNodeFactory().textNode("1215raj3000"));
        mockMvc.perform(post(base + "/groups/mini-game").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(oldPreview.toString()))
                .andExpect(status().isBadRequest());
        var invalid = request.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)invalid.at("/groups/3")).put("validToDayOffset",1);
        mockMvc.perform(post(base + "/groups/mini-game").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(invalid.toString()))
                .andExpect(status().isBadRequest());
        var batches = data(mockMvc.perform(post(base + "/groups/mini-game").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isOk()).andReturn());
        assertThat(batches.size()).isEqualTo(4);
        var stale = request.deepCopy();
        for (var group : stale.get("groups")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode)group).put("exportGroupKey","STALE_GAME_TEST")
                    .put("code","game_again_" + group.path("remoteMarketId").asText());
        }
        mockMvc.perform(post(base + "/groups/mini-game").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(stale.toString()))
                .andExpect(status().isConflict());
        var expected = new java.util.HashSet<String>();
        for (var day : preview.get("codes")) for (var code : day) expected.add(code.asText());
        assertThat(expected).hasSize(4);
        String export = base + "/batches/export-groups/GAME_TEST/export";
        mockMvc.perform(get(export).session(session)).andExpect(status().isConflict());
        for (var batch : batches) {
            var rows = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batch.asLong());
            assertThat(rows).hasSize(4);
            assertThat(rows).extracting(RedemptionCodeIssue::getGameCode).containsExactlyInAnyOrderElementsOf(expected);
        }
        var first = issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batches.get(0).asLong()).getFirst();
        when(remoteGiftCodeBackendClient.create(any(), any()))
                .thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("39999", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("game-test");
        mockMvc.perform(post(base + "/code-tasks/" + first.getId() + "/remote-create-step").session(session)
                .with(SecurityMockMvcRequestPostProcessors.csrf())).andExpect(status().isOk());
        verify(remoteGiftCodeBackendClient).create(any(), argThat(input -> input.giftCode().equals(first.getGameCode())
                && input.description().equals("小游戏1215") && input.validFrom().equals(input.validTo())
                && input.options().refreshDaily() && input.options().singleKeyLimit() == 1 && input.allUsers()));
        transactionTemplate.executeWithoutResult(tx -> {
            for (var batch : batches) {
                for (var row : issueRepository.findByBatchIdOrderByClaimDateAscCampaignTierIdAsc(batch.asLong())) {
                    row.setRemoteConfigurationId(String.valueOf(row.getId()+40000));
                    row.setInventoryConfigurationId(row.getRemoteConfigurationId());
                    row.setWorkflowStatus("CODE_IMPORTED");
                    row.setState("GENERATED");
                    row.setCodes(List.of(row.getGameCode()));
                }
            }
        });
        byte[] file = mockMvc.perform(get(export).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(file))) {
            assertThat(book.getNumberOfSheets()).isEqualTo(1);
            var sheet = book.getSheet("小游戏");
            assertThat(sheet.getLastRowNum()).isEqualTo(2);
            var exported = new java.util.HashSet<String>();
            for (int col = 1; col <= 2; col++) for (int row = 1; row <= 2; row++)
                exported.add(sheet.getRow(row).getCell(col).getStringCellValue());
            assertThat(exported).isEqualTo(expected);
        }
        transactionTemplate.executeWithoutResult(tx -> issueRepository.findById(first.getId()).orElseThrow()
                .setCodes(List.of("1215raj0000")));
        mockMvc.perform(get(export).session(session)).andExpect(status().isConflict());
    }

    @Test
    void tgTemplateAllocatesStableNamesAndLimitsNewGroupSize() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"TG_TEMPLATE_MARKET","name":"TG测试盘口","baseUrl":"https://tg-template.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"tg-template-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk());
        String payload = """
                {"code":"%s","name":"TG投放专用","claimDateFrom":"2026-12-11","claimDateTo":"2026-12-11","lookbackDays":7,
                 "tiers":[{"displayName":"全部用户","minDepositAmount":0,"bonusAmount":17,"bonusMaxAmount":27,"sortOrder":1}],
                 "remoteMarketId":%s,"redemptionType":"TG_DELIVERY","tierUserTypes":["ALL_USERS"],"tierLabelIds":[[]],
                 "remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,"keyNumber":%s,
                 "singleUserLimit":1,"singleKeyLimit":1,"requireBindBankCard":false,"requireBindPhone":true,
                 "checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,
                 "checkRegisterIp":true,"registerIpRewardLimit":1}}
                """;
        mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(payload.formatted("tg_bad", marketId, 101)))
                .andExpect(status().isBadRequest());

        var first = mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(payload.formatted("tg_first", marketId, 100)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.redemptionType").value("TG_DELIVERY"))
                .andExpect(jsonPath("$.data.batch.remoteOptions.keyNumber").value(100))
                .andExpect(jsonPath("$.data.issues[0].remoteConfigurationName").value("TG投放专用121101"))
                .andReturn();
        mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(payload.formatted("tg_second", marketId, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issues[0].remoteConfigurationName").value("TG投放专用121102"));

        long issueId = data(first).at("/issues/0/id").asLong();
        when(remoteGiftCodeBackendClient.create(any(), any()))
                .thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("tg-config-1", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("tg-group-1");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-create")
                        .session(session).with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk());
        var captured = ArgumentCaptor.forClass(RemoteGiftCodeBackendClient.CreateConfigurationRequest.class);
        verify(remoteGiftCodeBackendClient).create(any(), captured.capture());
        assertThat(captured.getValue().description()).isEqualTo("TG投放专用121101");
        assertThat(captured.getValue().giftCode()).isNull();
        assertThat(captured.getValue().options().keyNumber()).isEqualTo(100);
        assertThat(captured.getValue().bonusMin()).isEqualByComparingTo("17");
        assertThat(captured.getValue().bonusMax()).isEqualByComparingTo("27");
        assertThat(captured.getValue().options().singleKeyLimit()).isEqualTo(1);
    }

    @Test
    void previousDayCodeGroupUsesDailyTagsAndAllUsersForItsZeroTier() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"PREVIOUS_DAY_MARKET","name":"前一天充值测试盘口","baseUrl":"https://previous-day.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"previous-day-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk());
        when(remoteGiftCodeBackendClient.tags(any())).thenReturn(List.of(
                new RemoteGiftCodeBackendClient.RemoteTag(901991, "日充值200-999")));

        MvcResult groupResult = mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"previous_day_aug","name":"前一天充值兑换码组","claimDateFrom":"2026-08-18","claimDateTo":"2026-08-18","lookbackDays":7,
                                 "tiers":[{"displayName":"前一天充值 0（所有用户）","minDepositAmount":0,"bonusAmount":1,"bonusMaxAmount":3,"sortOrder":1},{"displayName":"前一天充值 200–999","minDepositAmount":200,"bonusAmount":7,"bonusMaxAmount":9,"sortOrder":2}],
                                 "remoteMarketId":%s,"redemptionType":"PREVIOUS_DAY_DEPOSIT","tierUserTypes":["ALL_USERS","LABEL_USERS"],"tierLabelIds":[[],[901991]],
                                 "remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,"keyNumber":1,"singleUserLimit":1,"singleKeyLimit":3,"requireBindBankCard":false,"requireBindPhone":true,"checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,"checkRegisterIp":true,"registerIpRewardLimit":1}}
                                """.formatted(marketId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.redemptionType").value("PREVIOUS_DAY_DEPOSIT"))
                .andExpect(jsonPath("$.data.batch.lookbackDays").value(1))
                .andExpect(jsonPath("$.data.issues[0].depositWindowStart").value("2026-08-17"))
                .andExpect(jsonPath("$.data.issues[0].depositWindowEnd").value("2026-08-17"))
                .andExpect(jsonPath("$.data.issues[0].remoteLabelIds").isEmpty())
                .andExpect(jsonPath("$.data.issues[1].remoteLabelIds[0]").value(901991))
                .andReturn();

        long allUsersIssueId = data(groupResult).at("/issues/0/id").asLong();
        when(remoteGiftCodeBackendClient.create(any(), any())).thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("previous-day-zero", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("previous-day-group");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + allUsersIssueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk());
        ArgumentCaptor<RemoteGiftCodeBackendClient.CreateConfigurationRequest> createRequest = ArgumentCaptor.forClass(RemoteGiftCodeBackendClient.CreateConfigurationRequest.class);
        verify(remoteGiftCodeBackendClient).create(any(), createRequest.capture());
        assertThat(createRequest.getValue().description()).isEqualTo("NEW-818存款0");
        assertThat(createRequest.getValue().giftCode()).isEqualTo("0818rajfree");
        assertThat(createRequest.getValue().allUsers()).isTrue();
        assertThat(createRequest.getValue().labelIds()).isEmpty();

        long depositIssueId = data(groupResult).at("/issues/1/id").asLong();
        when(remoteGiftCodeBackendClient.create(any(), any())).thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("previous-day-200", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("previous-day-200-group");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + depositIssueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk());
        verify(remoteGiftCodeBackendClient).create(any(), argThat(request -> "0818raj200".equals(request.giftCode())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PREVIOUS_DAY_DEPOSIT", "SEVEN_DAY_DEPOSIT", "AGENT"})
    void sharedThresholdsAreRejectedForSpecialCodesAndPreservedForAgentCodes(String redemptionType) throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"SHARED_%s","name":"Shared threshold test %s","baseUrl":"https://shared-%s.example.com","enabled":true}
                                """.formatted(redemptionType, redemptionType, redemptionType.toLowerCase().replace('_', '-'))))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"shared-threshold-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk());
        when(remoteGiftCodeBackendClient.tags(any())).thenReturn(List.of(
                new RemoteGiftCodeBackendClient.RemoteTag(5001, "游戏总局数0")));

        var result = mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"shared_%s","name":"Shared threshold group","claimDateFrom":"2026-11-01","claimDateTo":"2026-11-02","lookbackDays":7,
                                 "tiers":[{"displayName":"全部用户","minDepositAmount":0,"bonusAmount":5,"bonusMaxAmount":7,"sortOrder":1},{"displayName":"游戏总局数0","minDepositAmount":0.00,"bonusAmount":5,"bonusMaxAmount":17,"sortOrder":2}],
                                 "remoteMarketId":%s,"redemptionType":"%s","tierUserTypes":["ALL_USERS","LABEL_USERS"],"tierLabelIds":[[],[5001]],
                                 "remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,"keyNumber":1,"singleUserLimit":1,"singleKeyLimit":3,"requireBindBankCard":false,"requireBindPhone":true,"checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,"checkRegisterIp":true,"registerIpRewardLimit":1}}
                                """.formatted(redemptionType, marketId, redemptionType)));
        if (!"AGENT".equals(redemptionType)) {
            result.andExpect(status().isBadRequest());
            verify(remoteGiftCodeBackendClient, never()).create(any(), any());
            return;
        }
        JsonNode created = data(result.andExpect(status().isOk()).andReturn());
        long batchId = created.at("/batch/id").asLong();
        long campaignId = created.at("/batch/campaignId").asLong();
        JsonNode campaign = data(mockMvc.perform(get("/api/v1/redemption-campaigns/" + campaignId).session(session))
                .andExpect(status().isOk()).andReturn());
        JsonNode tiers = campaign.path("tiers");
        assertThat(tiers.size()).isEqualTo(2);
        assertThat(tiers.get(0).path("id")).isNotEqualTo(tiers.get(1).path("id"));
        assertThat(tiers.get(0).path("displayName").asText()).isEqualTo("全部用户");
        assertThat(tiers.get(1).path("displayName").asText()).isEqualTo("游戏总局数0");

        JsonNode reloaded = data(mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + batchId).session(session))
                .andExpect(status().isOk()).andReturn());
        assertThat(reloaded.at("/batch/expectedCodeCount").asInt()).isEqualTo(4);
        assertThat(reloaded.path("issues").size()).isEqualTo(4);
        for (JsonNode issue : reloaded.path("issues")) {
            boolean allUsers = issue.path("campaignTierId").asLong() == tiers.get(0).path("id").asLong();
            assertThat(issue.path("campaignTierId").asLong()).isIn(
                    tiers.get(0).path("id").asLong(), tiers.get(1).path("id").asLong());
            assertThat(issue.path("minDepositAmount").decimalValue()).isEqualByComparingTo("0");
            assertThat(issue.path("bonusAmount").decimalValue()).isEqualByComparingTo("5");
            assertThat(issue.path("bonusMaxAmount").decimalValue()).isEqualByComparingTo(allUsers ? "7" : "17");
            assertThat(issue.path("tierName").asText()).isEqualTo(allUsers ? "全部用户" : "游戏总局数0");
            if (allUsers) assertThat(issue.path("remoteLabelIds").size()).isZero();
            else assertThat(issue.at("/remoteLabelIds/0").asLong()).isEqualTo(5001);
        }
        verify(remoteGiftCodeBackendClient, never()).create(any(), any());
    }

    @Test
    void agentCodeGroupUsesEffectiveStartDateForItsRemoteDescription() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"AGENT_MARKET","name":"代理测试盘口","baseUrl":"https://agent.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"agent-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk());
        when(remoteGiftCodeBackendClient.tags(any())).thenReturn(List.of(
                new RemoteGiftCodeBackendClient.RemoteTag(901027, "(901027)日充值200")));

        MvcResult groupResult = mockMvc.perform(post("/api/v1/redemption-campaigns/groups").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"agent_sep","name":"代理兑换码组","claimDateFrom":"2026-09-01","claimDateTo":"2026-09-01","lookbackDays":7,
                                 "validFromDayOffset":1,"validToDayOffset":1,
                                 "tiers":[{"displayName":"代理存款200","minDepositAmount":200,"bonusAmount":7,"bonusMaxAmount":9,"sortOrder":1}],
                                 "remoteMarketId":%s,"redemptionType":"AGENT","tierUserTypes":["LABEL_USERS"],"tierLabelIds":[[901027]],
                                 "remoteOptions":{"publishEnvironment":"test","flowTimes":5,"creationIntervalSeconds":5,"keyNumber":1,"singleUserLimit":1,"singleKeyLimit":3000,"requireBindBankCard":false,"requireBindPhone":true,"checkUuid":true,"uuidRewardLimit":1,"checkLoginIp":true,"loginIpRewardLimit":1,"checkRegisterIp":true,"registerIpRewardLimit":1}}
                                """.formatted(marketId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.redemptionType").value("AGENT"))
                .andReturn();

        long issueId = data(groupResult).at("/issues/0/id").asLong();
        when(remoteGiftCodeBackendClient.create(any(), any())).thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration("agent-200", null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("agent-group");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk());
        ArgumentCaptor<RemoteGiftCodeBackendClient.CreateConfigurationRequest> createRequest = ArgumentCaptor.forClass(RemoteGiftCodeBackendClient.CreateConfigurationRequest.class);
        verify(remoteGiftCodeBackendClient).create(any(), createRequest.capture());
        assertThat(createRequest.getValue().description()).isEqualTo("9-02代理存款200");
        assertThat(createRequest.getValue().allUsers()).isFalse();
        assertThat(createRequest.getValue().labelIds()).containsExactly(901027L);
    }

    @Test
    void rewardTierPresetMustBeResavedAfterAnOperatorSyncsRemoteTags() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"PRESET_MARKET","name":"预设测试盘口","baseUrl":"https://preset.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        long connectionId = data(mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"preset-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        when(remoteGiftCodeBackendClient.tags(any())).thenReturn(List.of(
                new RemoteGiftCodeBackendClient.RemoteTag(901092, "(901092)近7天充值总金额500-1999")));

        mockMvc.perform(post("/api/v1/redemption-remote-connections/" + connectionId + "/tags/sync").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tags[0].id").value(901092))
                .andExpect(jsonPath("$.data.presetStale").value(false));

        mockMvc.perform(put("/api/v1/redemption-remote-connections/" + connectionId + "/reward-tier-preset").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"tiers":[{"labelIds":[901092],"displayName":"近7天充值总金额500-1999","minDepositAmount":500,"bonusAmount":5,"bonusMaxAmount":7}],
                                 "tagSnapshot":[{"id":901092,"name":"(901092)近7天充值总金额500-1999"}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exists").value(true))
                .andExpect(jsonPath("$.data.stale").value(false))
                .andExpect(jsonPath("$.data.tiers[0].bonusMaxAmount").value(7));

        mockMvc.perform(post("/api/v1/redemption-remote-connections/" + connectionId + "/tags/sync").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.presetStale").value(true));
        mockMvc.perform(get("/api/v1/redemption-remote-connections/" + connectionId + "/reward-tier-preset").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exists").value(true))
                .andExpect(jsonPath("$.data.stale").value(true));
    }

    @Test
    void adminCanTrackTheManualRemoteCreationPublishDownloadAndImportWorkflow() throws Exception {
        MockHttpSession session = login();
        MvcResult campaignResult = mockMvc.perform(post("/api/v1/redemption-campaigns").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"manual_batch_aug","name":"人工领码活动","lookbackDays":7,
                                 "tiers":[
                                   {"displayName":"充值100","minDepositAmount":100,"bonusAmount":5,"bonusMaxAmount":17,"sortOrder":1},
                                   {"displayName":"充值500","minDepositAmount":500,"bonusAmount":11,"bonusMaxAmount":57,"sortOrder":2}
                                 ]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tiers[0].bonusMaxAmount").value(17))
                .andReturn();
        JsonNode campaign = data(campaignResult);
        long campaignId = campaign.path("id").asLong();

        mockMvc.perform(patch("/api/v1/redemption-campaigns/" + campaignId).session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\",\"rowVersion\":" + campaign.path("rowVersion").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));

        MvcResult batchResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"campaignId\":" + campaignId + ",\"claimDateFrom\":\"2026-08-20\",\"claimDateTo\":\"2026-08-21\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.expectedCodeCount").value(4))
                .andExpect(jsonPath("$.data.issues.length()").value(4))
                .andReturn();
        JsonNode detail = data(batchResult);
        long batchId = detail.at("/batch/id").asLong();
        for (int index = 0; index < 4; index++) {
            JsonNode issue = detail.at("/issues/" + index);
            MvcResult configurationResult = mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issue.path("id").asLong() + "/remote-configuration")
                            .session(session).with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"remoteConfigurationId\":\"remote-" + (index + 1) + "\",\"rowVersion\":" + issue.path("rowVersion").asLong() + "}"))
                    .andExpect(status().isOk())
                    .andReturn();
            detail = data(configurationResult);
        }
        assertThat(detail.at("/batch/status").asText()).isEqualTo("READY_TO_PUBLISH");

        MvcResult publishedResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + batchId + "/publish").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + detail.at("/batch/rowVersion").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.status").value("PUBLISHED"))
                .andReturn();

        MvcResult importResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + batchId + "/codes/import").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"rows":[
                                  {"remoteConfigurationId":"remote-1","redemptionCode":"CODE100A"},
                                  {"remoteConfigurationId":"remote-2","redemptionCode":"CODE500A"},
                                  {"remoteConfigurationId":"remote-3","redemptionCode":"CODE100B"},
                                  {"remoteConfigurationId":"remote-4","redemptionCode":"CODE500B"}
                                ]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.importedCount").value(4))
                .andExpect(jsonPath("$.data.batch.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.issues[0].redemptionCode").value("CODE100A"))
                .andReturn();
        assertThat(data(importResult).at("/batch/importedCount").asInt()).isEqualTo(4);

        mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + batchId + "/export").session(session))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsByteArray()).isNotEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5})
    void adminCanRunTheConfiguredRemoteCreatePublishAndDownloadSequence(int keyNumber) throws Exception {
        MockHttpSession session = login();
        MvcResult marketResult = mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"REMOTE_TEST_MARKET_%d","name":"Remote Test Market","baseUrl":"https://remote-%d.example.com","enabled":true}
                                """.formatted(keyNumber, keyNumber)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseUrl").value("https://remote-" + keyNumber + ".example.com"))
                .andReturn();
        long marketId = data(marketResult).path("id").asLong();
        MvcResult connectionResult = mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"remote-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("remote-admin"))
                .andExpect(jsonPath("$.data.hasPassword").value(true))
                .andExpect(jsonPath("$.data.hasTotpSecret").value(true))
                .andExpect(jsonPath("$.data.marketName").value("Remote Test Market"))
                .andReturn();
        long connectionId = data(connectionResult).path("id").asLong();

        MvcResult campaignResult = mockMvc.perform(post("/api/v1/redemption-campaigns").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"remote_flow_aug_%d","name":"自动远端领码","lookbackDays":7,
                                 "tiers":[{"displayName":"充值100","minDepositAmount":100,"bonusAmount":5,"bonusMaxAmount":17,"sortOrder":1}]}
                                """.formatted(keyNumber)))
                .andExpect(status().isOk()).andReturn();
        JsonNode campaign = data(campaignResult);
        long campaignId = campaign.path("id").asLong();
        mockMvc.perform(patch("/api/v1/redemption-campaigns/" + campaignId).session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\",\"rowVersion\":" + campaign.path("rowVersion").asLong() + "}"))
                .andExpect(status().isOk());

        long tierId = campaign.at("/tiers/0/id").asLong();
        MvcResult batchResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"campaignId\":" + campaignId + ",\"claimDateFrom\":\"2026-08-22\",\"claimDateTo\":\"2026-08-22\",\"redemptionType\":\"AGENT\",\"remoteConnectionId\":" + connectionId + ",\"tierLabelIds\":{\"" + tierId + "\":[901026]},\"remoteOptions\":{\"publishEnvironment\":\"test\",\"flowTimes\":5,\"creationIntervalSeconds\":5,\"keyNumber\":" + keyNumber + ",\"singleUserLimit\":1,\"singleKeyLimit\":2,\"requireBindBankCard\":false,\"requireBindPhone\":true,\"checkUuid\":true,\"uuidRewardLimit\":1,\"checkLoginIp\":true,\"loginIpRewardLimit\":1,\"checkRegisterIp\":true,\"registerIpRewardLimit\":1}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.remoteConnectionName").value("remote-admin"))
                .andExpect(jsonPath("$.data.batch.remoteOptions.flowTimes").value(5))
                .andExpect(jsonPath("$.data.batch.plannedCodeCount").value(keyNumber))
                .andExpect(jsonPath("$.data.batch.expectedCodeCount").value(1))
                .andReturn();
        JsonNode detail = data(batchResult);
        long issueId = detail.at("/issues/0/id").asLong();
        String configurationId = "1563-" + keyNumber;
        when(remoteGiftCodeBackendClient.create(any(), any())).thenReturn(new RemoteGiftCodeBackendClient.CreatedConfiguration(configurationId, null));
        when(remoteGiftCodeBackendClient.findGroupKey(any(), any(), any())).thenReturn("group-1563");
        MvcResult createdResult = mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issues[0].remoteConfigurationId").value(configurationId))
                .andExpect(jsonPath("$.data.batch.status").value("READY_TO_PUBLISH"))
                .andReturn();
        ArgumentCaptor<RemoteGiftCodeBackendClient.CreateConfigurationRequest> createRequest = ArgumentCaptor.forClass(RemoteGiftCodeBackendClient.CreateConfigurationRequest.class);
        verify(remoteGiftCodeBackendClient).create(any(), createRequest.capture());
        assertThat(createRequest.getValue().description()).isEqualTo("8-22代理存款100");
        assertThat(createRequest.getValue().giftCode()).isNull();
        assertThat(createRequest.getValue().options().keyNumber()).isEqualTo(keyNumber);
        JsonNode createdDetail = data(createdResult);
        when(remoteGiftCodeBackendClient.publishAll(any(), any(), anyBoolean(), any())).thenReturn("17687");
        String scheduledTime = LocalDateTime.now(ZoneId.of("Asia/Kolkata")).plusHours(1).withNano(0)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        MvcResult scheduledResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong() + "/remote-publish").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + createdDetail.at("/batch/rowVersion").asLong() + ",\"mode\":\"SCHEDULED\",\"scheduledTime\":\"" + scheduledTime + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.remotePublishTaskId").value("17687"))
                .andExpect(jsonPath("$.data.batch.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.batch.remotePublishMode").value("SCHEDULED"))
                .andReturn();
        JsonNode scheduledDetail = data(scheduledResult);
        MvcResult cancelledResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong() + "/remote-publish/cancel").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + scheduledDetail.at("/batch/rowVersion").asLong() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.status").value("READY_TO_PUBLISH"))
                .andExpect(jsonPath("$.data.batch.remotePublishNote").value(org.hamcrest.Matchers.containsString("已人工撤销定时发布，不再进行后续自动定时发布尝试")))
                .andReturn();
        JsonNode cancelledDetail = data(cancelledResult);
        verify(remoteGiftCodeBackendClient).cancelScheduledPublish(any(), any());

        MvcResult publishedResult = mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong() + "/remote-publish").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + cancelledDetail.at("/batch/rowVersion").asLong() + ",\"mode\":\"IMMEDIATE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.remotePublishTaskId").value("17687"))
                .andExpect(jsonPath("$.data.batch.remotePublishMode").value("IMMEDIATE"))
                .andExpect(jsonPath("$.data.batch.remotePublishNote").value("立即发布"))
                .andReturn();
        assertThat(data(publishedResult).at("/batch/status").asText()).isEqualTo("PUBLISHED");

        List<String> downloadedCodes = java.util.stream.IntStream.range(0, keyNumber)
                .mapToObj(index -> "REMOTE-CODE-" + keyNumber + "-" + index).toList();
        if (keyNumber > 1) {
            when(remoteGiftCodeBackendClient.downloadCode(any(), any())).thenReturn(downloadedCodes.getFirst());
            mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-download").session(session)
                            .with(SecurityMockMvcRequestPostProcessors.csrf()))
                    .andExpect(status().isBadRequest());
            mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong()).session(session))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.batch.status").value("PUBLISHED"))
                    .andExpect(jsonPath("$.data.batch.importedCodeCount").value(0));
        }
        when(remoteGiftCodeBackendClient.downloadCode(any(), any())).thenReturn(String.join("\n", downloadedCodes));
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-download").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batch.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.batch.importedCount").value(1))
                .andExpect(jsonPath("$.data.batch.importedCodeCount").value(keyNumber))
                .andExpect(jsonPath("$.data.issues[0].redemptionCodes.length()").value(keyNumber))
                .andExpect(jsonPath("$.data.issues[0].redemptionCode").value(String.join("\n", downloadedCodes)));

        var rows = downloadedCodes.stream().map(code -> java.util.Map.of(
                "remoteConfigurationId", configurationId, "redemptionCode", code)).toList();
        mockMvc.perform(post("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong() + "/codes/import")
                        .session(session).with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(java.util.Map.of("rows", rows))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.importedCount").value(0))
                .andExpect(jsonPath("$.data.batch.importedCodeCount").value(keyNumber));

        mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + createdDetail.at("/batch/id").asLong() + "/export").session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("filename*=UTF-8''redemption-codes-Remote%20Test%20Market-2026-08-22_to_2026-08-22.xlsx")));

        mockMvc.perform(delete("/api/v1/redemption-remote-connections/" + connectionId).session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + data(connectionResult).path("rowVersion").asLong() + "}"))
                .andExpect(status().isConflict());
    }

    @Test
    void blockedRemoteCreateIsRecordedAsFailedWithoutCallingTheRemoteBackend() throws Exception {
        MockHttpSession session = login();
        long marketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"GATE_BLOCKED_MARKET","name":"Gate Blocked Market","baseUrl":"https://gate-blocked.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        long connectionId = data(mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"gate-blocked-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();

        JsonNode campaign = data(mockMvc.perform(post("/api/v1/redemption-campaigns").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"gate_blocked_create","name":"远端开关拦截","lookbackDays":7,
                                 "tiers":[{"displayName":"充值100","minDepositAmount":100,"bonusAmount":5,"bonusMaxAmount":17,"sortOrder":1}]}
                                """))
                .andExpect(status().isOk()).andReturn());
        long campaignId = campaign.path("id").asLong();
        mockMvc.perform(patch("/api/v1/redemption-campaigns/" + campaignId).session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\",\"rowVersion\":" + campaign.path("rowVersion").asLong() + "}"))
                .andExpect(status().isOk());

        long tierId = campaign.at("/tiers/0/id").asLong();
        JsonNode detail = data(mockMvc.perform(post("/api/v1/redemption-campaigns/batches").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"campaignId\":" + campaignId + ",\"claimDateFrom\":\"2026-09-05\",\"claimDateTo\":\"2026-09-05\",\"remoteConnectionId\":" + connectionId + ",\"tierLabelIds\":{\"" + tierId + "\":[901026]},\"remoteOptions\":{\"publishEnvironment\":\"test\",\"flowTimes\":5,\"creationIntervalSeconds\":5,\"keyNumber\":1,\"singleUserLimit\":1,\"singleKeyLimit\":2000,\"requireBindBankCard\":false,\"requireBindPhone\":true,\"checkUuid\":true,\"uuidRewardLimit\":1,\"checkLoginIp\":true,\"loginIpRewardLimit\":1,\"checkRegisterIp\":true,\"registerIpRewardLimit\":1}}"))
                .andExpect(status().isOk()).andReturn());
        long batchId = detail.at("/batch/id").asLong();
        long issueId = detail.at("/issues/0/id").asLong();

        doThrow(ApiException.forbidden("ERP 兼容模块的远端操作尚未启用：remote_create"))
                .when(remoteOperationGate).requireEnabled("remote_create");
        mockMvc.perform(post("/api/v1/redemption-campaigns/code-tasks/" + issueId + "/remote-create").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/redemption-campaigns/batches/" + batchId).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issues[0].workflowStatus").value("FAILED"))
                .andExpect(jsonPath("$.data.issues[0].state").value("FAILED"))
                .andExpect(jsonPath("$.data.issues[0].remoteError").value(org.hamcrest.Matchers.containsString("remote_create")));
        verifyNoInteractions(remoteGiftCodeBackendClient);
    }

    @Test
    void adminCanDeleteAnUnusedRemoteAccount() throws Exception {
        MockHttpSession session = login();
        MvcResult marketResult = mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"DELETE_ACCOUNT_MARKET","name":"删除账号测试盘口","baseUrl":"https://delete-account.example.com","enabled":true}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        long marketId = data(marketResult).path("id").asLong();
        MvcResult connectionResult = mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"delete-account-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode connection = data(connectionResult);

        mockMvc.perform(delete("/api/v1/redemption-remote-connections/" + connection.path("id").asLong()).session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowVersion\":" + connection.path("rowVersion").asLong() + "}"))
                .andExpect(status().isOk());
    }

    @Test
    void remoteUsernameIsUniqueWithinItsMarketOnly() throws Exception {
        MockHttpSession session = login();
        long firstMarketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"USERNAME_SCOPE_A","name":"账号范围盘口 A","baseUrl":"https://username-scope-a.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
        long secondMarketId = data(mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"USERNAME_SCOPE_B","name":"账号范围盘口 B","baseUrl":"https://username-scope-b.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();

        String firstAccount = """
                {"username":"shared-remote-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                """.formatted(firstMarketId);
        String secondAccount = """
                {"username":"shared-remote-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                """.formatted(secondMarketId);
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(firstAccount))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(secondAccount))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content(firstAccount))
                .andExpect(status().isConflict());
    }

    @Test
    void remoteConnectionCheckPersistsLoginAndCheckStateTogether() throws Exception {
        MockHttpSession session = login();
        MvcResult marketResult = mockMvc.perform(post("/api/v1/redemption-remote-markets").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"code":"CHECK_ACCOUNT_MARKET","name":"检测账号盘口","baseUrl":"https://check-account.example.com","enabled":true}
                                """))
                .andExpect(status().isOk()).andReturn();
        long marketId = data(marketResult).path("id").asLong();
        MvcResult connectionResult = mockMvc.perform(post("/api/v1/redemption-remote-connections").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()).contentType(MediaType.APPLICATION_JSON).content("""
                                {"username":"check-account-admin","marketId":%s,"password":"test-password","totpSecret":"JBSWY3DPEHPK3PXP","enabled":true}
                                """.formatted(marketId)))
                .andExpect(status().isOk()).andReturn();
        long connectionId = data(connectionResult).path("id").asLong();
        when(remoteGiftCodeBackendClient.check(any())).thenReturn("连接正常");

        mockMvc.perform(post("/api/v1/redemption-remote-connections/" + connectionId + "/check").session(session)
                        .with(SecurityMockMvcRequestPostProcessors.csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.connected").value(true));
        mockMvc.perform(get("/api/v1/redemption-remote-connections").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + connectionId + ")].lastCheckedAt").isNotEmpty());
    }

    private JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private MockHttpSession login() throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
}
