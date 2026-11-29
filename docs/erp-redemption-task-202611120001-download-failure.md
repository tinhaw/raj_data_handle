# 任务 202611120001 下载失败排查与本地修复

日期：2026-11-12。通过用户已有登录页面只读查看任务，再在本地 H2 数据库及模拟远端执行器中复现和验证。没有连接 ECS、读取生产数据库、执行生产下载重试、发布、迁移或远端业务写操作。

## 已确认事实

任务覆盖 2026-11-13 至 2026-11-30、5 个日充值档位、4 个盘口，每个盘口 90 条，共 360 条配置。页面已记录各盘口“发布完成、下载异常”，下载失败行显示 `Could not initialize proxy [com.rajads.erp.redemption.RedemptionCodeIssue#…] - no session`。这些行复用历史任务的配置。

| 盘口 | 配置条数 | 页面已下载 | 同类会话异常 |
| --- | ---: | ---: | ---: |
| RajWin | 90 | 10 | 80 |
| RajLuck | 90 | 10 | 80 |
| RajSpin | 90 | 10 | 80 |
| RajRace | 90 | 10 | 80 |
| 合计 | 360 | 40 | 320 |

数量来自逐一打开四个任务页签后的明细行统计。RajWin 页显示的发布核验时间为当天 11:49（北京时间）。本轮没有重新执行远端核验，不能把页面保存的发布状态视为本轮独立远端事实核验。

## 根因与链路

- case：复用已有配置的兑换码下载；状态分类 `business_regression`，层级 `tool_or_backend`；业务域为 ERP 兑换码下载。
- audit depth：full，覆盖用户点击、前端串行调用、Java 下载入口、JPA 读取、错误持久化与页面展示；在第一个已证实断点处停止，不通过生产重试补证。
- first broken link：`RedemptionRemoteOperationService.downloadCode` 在事务之外 `findById`，随后调用 `getEffectiveWorkflowStatus()`。关联 `reusedFromIssue` 是 LAZY，仓库读取事务已结束，此时读取原所有者字段触发 `LazyInitializationException`。错误发生在远端发布核验及导出调用之前。
- node containment：not_applicable，无 LLM 节点；改动范围为 Java 下载入口及其本地回归测试。
- root cause：复用关联跨越数据库会话边界；此前测试配置未显式关闭 Open EntityManager In View，Spring 测试默认值掩盖问题，生产配置为 `spring.jpa.open-in-view: false`。
- presentation：前端按配置逐条调用下载，失败后继续下一条并逐次显示消息；通用异常处理把每次异常映射为 HTTP 500 和“服务器处理失败”，因此形成截图里的连续提示。后端 `failDownload` 把原始异常写入所请求明细的错误字段，任务列表因此显示“下载异常”。

| 环节 | 预期 | 实际与证据 | 结论 |
| --- | --- | --- | --- |
| 点击下载 | 按待下载配置逐条执行 | 前端 `downloadPublishedCodes` 循环调用 `downloadRemoteCode` | pass |
| 解析复用所有者 | 在会话内读取有效状态和配置 ID | 下载入口先取脱管实体，再读取懒加载关联；离线 HTTP 请求复现 500 与 `LazyInitializationException` | fail，首个断点 |
| 远端核验与导出 | 核验原发布任务和配置，再导出 | 该异常发生在调用执行器之前；本轮未生产重试 | not_checked（生产）；本地模拟覆盖 |
| 本地库存与导出 | 仅所有者入库，全部完成后导出 | 页面已有 40 条下载，320 条失败；未直接查询生产库 | not_checked（生产）；本地回归验证单份库存和重复请求幂等 |
| 展示 | 区分发布和下载结果 | 页面保留发布完成，下载标记异常；循环产生多次提示 | pass（忠实反映下载失败） |

## 修复前检查与实现

- main goal：修复复用配置的会话外读取，让已发布配置可以继续正常下载。
- acceptance points：生产相同会话配置下通过下载；继续核验原发布任务和配置；远端请求不占数据库事务；只为原所有者入库；重复请求不重复导出；成功后清除本次请求遗留的下载错误。
- impact scope：`RedemptionRemoteOperationService` 与 `RedemptionReuseHttpTest`。保留工作区已有其他改动，不扩大修改发布、创建或账号流程。
- risk level：中，涉及兑换码下载入库；本轮验证全部本地模拟，没有生产数据变更。
- rollback strategy：本地修改已提取为独立补丁，可以单独反向撤回；后续生产发布须另行核对线上基线，备份当前应用源码、配置和镜像，并通过项目发布脚本回退。
- regression plan：`query_readback`、`error_boundary`、`confirmation_flow`（核验门禁）及库存幂等；先复用主题，再完整 Java 回归。

下载入口现在用短事务读取复用所有者与发布批次，仅将标量快照传出事务；执行器的核验和导出继续在事务之外执行。成功入库仍只更新所有者库存，并清除请求行的历史下载错误；已入库的复用行直接读取已有库存，不再发起导出。

不通过打开 Open EntityManager In View 或把整个网络流程包进长事务修复。已有 `reuse-enabled` 开关仅控制新增关联，不能修复已有复用行，因此不采用关闭复用作为恢复方式。生产灰度应先选一条待下载复用配置核对核验、入库及关联任务展示，再继续余下配置；生产发布和下载操作均待明确授权。

## 本地验证

1. 修复前，以生产相同的 `spring.jpa.open-in-view=false` 运行原有已入库复用行下载测试，1 项失败，HTTP 500，异常为 `LazyInitializationException`。
2. 新增“通过复用行下载原发布配置”和“原配置缺失时拒绝下载”两项回归；修复前两项均因同样的懒加载异常失败。
3. 修复后，11 项复用主题测试全部通过；固定该测试类关闭 Open EntityManager In View。
4. 完整 Java 回归使用 `mvn -q -Dspring.jpa.open-in-view=false test`，36 个测试类、194 项测试全部通过，失败/错误/跳过均为 0。此统计属于当前工作区，不代表尚未构造的生产基线发布包。
5. 新增断言验证核验和下载时没有活动数据库事务、库存只保存到原所有者、成功清除请求行错误、二次请求不重复导出、缺失配置不触发下载且原所有者数据不变、没有创建或发布远端配置。

证据目录：`output/diagnostics/task-202611120001/`。包括修复前日志 `reproduction-before.log`、`alias-before.log`，修复后日志 `reuse-after.log`、`java-suite-after.log`，逐用例结果 `verification-summary.json`，及仅含本次修改的 `download-session-fix.patch`。补丁已通过反向应用检查；`before/` 保存此次修改前的两个本地文件，包含它们此前已有的工作区内容。

## 获批生产发布结果

用户随后明确要求“部署到生产”。目标为 `analysis.ailuckdg.com`，当前立即执行，先保存应用源码、配置与六服务镜像回退副本；不执行数据库迁移。备份目录为 `/opt/raj_data_handle/release-backups/20261112-redemption-download-session/`，私有运行配置只保存在主机权限受限目录中。

本轮重新获取并核对线上 538 个源码文件，以当前生产版本构造独立发布包，仅修改上述一个 Java 运行时文件和对应测试类。修复补丁应用时生成的 `.orig` 备份经核对后从发布包移除；最终文件清单只有这两项差异。生产基线完整 Java 180 项测试全部通过，显式关闭 Open EntityManager In View。此统计与前述工作区 194 项属于不同源码快照，不合并计算。

经发布包内 `push-rajluck.sh --upload-source --stage-only --remote-deploy` 暂存，核对源码和运行配置后，经 `deploy-rajluck.sh --skip-git` 构建与切换。北京时间 2026-11-12 12:08:40 开始构建，12:16:54 完成切换，未运行 schema-only。运行配置的指纹与发布前一致。

### 构建期间的可用性事件

Web 构建在 `rendering chunks` 阶段耗时明显增加，期间新建 SSH 握手和源站健康请求超时；同域 Cloudflare 边缘诊断请求仍返回 200。后续 SSH 自行恢复，Web 构建完成后脚本继续切换，切换过程中公网曾返回 521，最终恢复 200。没有手工重启 ECS 或操作其他项目。

分类为 `capacity` / `environment` 的构建阶段可用性事件，疑似主机资源压力，未取得发生当时的 CPU/内存采样，不能将内存耗尽作为已证实根因。恢复后读取主机内存约 3495 MiB、可用约 1249 MiB、无 swap，磁盘剩余约 12 GiB。当前 Chrome 阿里云账号在香港无目标实例，因此未通过控制台执行任何主机操作；SSH 恢复后沿原通道完成发布。后续发布流程可评估只构建变更服务及构建资源限制，本次未追加未经验证的部署脚本修改。

### 验收与剩余操作

- 六服务运行正常，API、ERP、Web、Redis 为 healthy；本机 HTTP、源站 HTTPS、公网 HTTPS 健康检查均为 200。
- 从实际运行容器取出的 Jar 确认包含 `DownloadPreflight`、`clearDownloadError` 及相应标量快照字段，ERP 镜像已切换为新版本。
- 数据库仍为 `20261111_0056`。56 个任务、114 个批次、8302 条配置、57633 条库存的完整行摘要与发布前一致；没有自动改写任务或库存。
- 使用原管理员浏览器会话重新加载生产兑换码页面，正常显示 56 个任务，目标 `202611120001` 可见。
- 任务仍保留此前 40 条已入库、320 条历史失败记录，符合本轮仅部署的范围。本轮未自动执行批量下载或远端创建、重新发布。需要在任务明细点击“重试下载”继续；成功请求会清除对应历史错误。

发布证据：`output/releases/redemption-download-session-20261112/` 中的 `EXECUTION-PLAN.md`、`validation.json`、`change-manifest.json`、`production-fix.patch`、`rollout.log`、`verify-services.log`、`data-verification.json`。原运行版本及配置回退副本保留在上述生产备份目录中。
