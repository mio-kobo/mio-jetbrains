# CI/CD 审计与修复结果（2026-10-21，日本时间）

审计对象：[`mio-kobo/mio-jetbrains`](https://github.com/mio-kobo/mio-jetbrains)。本次沿用现有 CI、publish workflow 和 `.github/scripts/plugin-release.py`，以本地增量修改交付；没有 Push、创建 Tag、真实 GitHub Release 或 Marketplace 发布，没有修改开发者的 Mio 编译器仓库。

开始时工作区已有未提交的 workflow、脚本、依赖／Gradle 改动；审计同时比较已提交 HEAD 和工作区，不把已有改动算成全部由本次新增。相关改动保留，仅纠正与本次要求冲突的发布行为。原始 tracked diff 备份在本机临时目录 `/var/folders/19/kmpz3dtn0bb4kkrhfbphds340000gn/T/mio-release-audit-ukp967nt/`；最终改动以 git diff 为准。没有自动提交包含已有工作的混合 commit。

## 逐项审计

| 检查项 | 审计发现与处理 |
| --- | --- |
| 干净 Runner 构建／测试 | 远端最近 CI 构建成功，但完整 Plugin Verifier 被跳过。现在所有 CI／Release 构建都运行 verifyPlugin。JDK 21 本地 clean 构建及 IDEA／GoLand 完整验证通过；已有 Gradle dependency/task cache 被复用，不声称本地做过完全断缓存构建。 |
| 市场认证／身份 | 恢复现有 JETBRAINS_PUBLISH_TOKEN Secret 名称，映射为 Gradle PUBLISH_TOKEN。固定 Marketplace 35197、com.exmikupro.mio 和 exmikupro；生产 Token 当前未配置，不能认证试发。 |
| 签名／Stable／Verifier | 生产默认要求签名，校验 signature、签名前后 payload 和最终 SHA256。修正 verifyPluginSignature 的自定义输入为 release-signed.zip。保留 default Stable，稳定 Tag 不接受 EAP 后缀。Verifier 验证 IDEA 和 GoLand 2025.3.2。 |
| Tag／源码／市场版本 | 继续 jetbrains-V<version>，actual Gradle project.version 和包内版本均为 0.6.1，公开市场已有 0.6.1，必须先升版。gradle.properties 无另一个插件版本源。 工作区曾改成 vX.Y.Z，已纠正。两个独立仓库目前均无远端 Tags／Releases，未伪造历史标签。 |
| GitHub Release／附件 | 原已提交 workflow 没有创建 Release；已有工作区脚本仅支持给预先发布的 Release 补附件。现在 Tag 流程自动生成 notes、准备 Draft 和安装包＋SHA256，市场成功后公开；--verify-tag 禁止合成 Tag。签名后同一最终包用于两处上传。 |
| 审批／重复／失败重试 | 原有 Environment 存在但没有审批规则或部署限制，当前 MARKETPLACE_ENABLED=false。保留原 Environment，未修改服务端。增加提交 SHA/Tag/main 守卫、构建前及审批后重复检查。附件一致则复用、冲突则失败；不覆盖已公开 Release。失败保留 Draft、日志和 Artifact，无自动删除市场版本或盲目重试上传。 |
| 手动 Dry Run | 新增／保留 workflow_dispatch，只能进入 build，所有生产 Job 均限定 Tag push＋开关；脚本自身拒绝 workflow_dispatch 的 Release 写入。手动运行不需要发布 Secret、不进入生产 Environment。 |
| 工具兼容性 | Actions 升级到查证过的 Node 24 runtime 版本并固定 SHA，见下表；保留 Gradle 9.1.0／Kotlin 2.2.20／IntelliJ Platform Plugin 2.19.0／JDK 21，实测成功。Gradle 下载 SHA256 与官方值一致，另加 Wrapper validation。 |

## 服务端只读核对

- 默认分支 main，公开仓库；仓库发布开关 `MARKETPLACE_ENABLED=false`。
- Environment `marketplace-jetbrains` 已存在，但 `protection_rules=[]`、`deployment_branch_policy=null`。
- 仓库及该 Environment 的 Actions Secrets 均为空；Environment variables 为空。组织级 Secrets 的授权和外部市场后台配置没有据此推定。
- Repository rulesets 列表为空；未声称已经具备 Tag 防移动或审批保护。
- 基线 CI：[运行记录](https://github.com/mio-kobo/mio-jetbrains/actions/runs/39421829455)。这是已提交基线，不是本次未 Push 修改的远端验证。其中 Full IDE compatibility verification 步骤为 skipped，因此本次补跑完整 Verifier。

## 测试结果

- 发布守卫：本仓库 **13 个测试方法全部通过**，覆盖严格 Tag／版本／身份、错误 repo/ref/SHA、手动事件拒绝、网络错误、历史 API 分页中的重复版本、签名 payload 改写、Draft 创建、部分附件重试、冲突拒绝及不完整附件不能公开 Release。所有 GitHub 写入在测试中用 mock 替代。
- 四个 workflow 使用 **actionlint 1.7.12** 校验通过；运行时禁用外部 shellcheck 检查，因为本机未安装 shellcheck。`git diff --check` 通过。
- JDK 21 `clean test buildPlugin verifyPluginStructure verifyPluginProjectConfiguration verifyPlugin` 成功（53 秒）；XML 报告统计 **66 tests，0 failures，0 errors，0 skipped**。Gradle 复用了已有 cache；不将 FROM-CACHE 报告描述为本次全部重新执行。
- IDEA **IU-253.30387.90** 和 GoLand **GO-253.30387.193**：Verifier 均 **Compatible**。工具报告一些 IDE 布局缺失条目警告，最终兼容结论和 Gradle 任务成功，无忽略错误参数。
- 用即时生成、一天有效期、随后删除的测试证书执行 signPlugin 和 verifyPluginSignature 成功。签名后的 ZIP 与测试过的 ZIP 所有 entry 字节相同；临时密钥未写入仓库，不是生产凭据。
- `publishPlugin --dry-run -PreleaseArchive=... -x buildPlugin -x signPlugin` 仅出现 `:publishPlugin SKIPPED`，验证发布任务图不会重新构建／签名；没有执行实际 publishPlugin 上传。
- 普通 ZIP 和签名 ZIP 的 ID／vendor／兼容区间／版本及 SHA256 检查通过。当前 0.6.1 的在线重复检查按预期拒绝上传。

新的 Actions 主版本／SHA 尚未在远端 Runner 执行：本次禁止 Push。维护者合入后应先运行 CI 和手动 Release Dry Run。真实 OIDC policy、Token 权限、生产证书有效性与审核队列需要拥有者核对；本次没有进行端到端真实发布。

## Actions 固定版本

| Action | 版本 | Runtime |
| --- | --- | --- |
| [actions/checkout](https://github.com/actions/checkout/releases/tag/v7.0.1) | v7.0.1，workflow 固定完整提交 SHA | Node 24 |
| [actions/setup-java](https://github.com/actions/setup-java/releases/tag/v6.1.0) | v6.1.0，workflow 固定完整提交 SHA | Node 24 |
| [actions/upload-artifact](https://github.com/actions/upload-artifact/releases/tag/v7.0.2) | v7.0.2，workflow 固定完整提交 SHA | Node 24 |
| [actions/download-artifact](https://github.com/actions/download-artifact/releases/tag/v8.0.2) | v8.0.2，workflow 固定完整提交 SHA | Node 24 |
| [gradle/actions](https://github.com/gradle/actions/releases/tag/v6.4.0) | v6.4.0，workflow 固定完整提交 SHA | Node 24 |

上述 action.yml 的 using 字段已与固定提交核对；GitHub-hosted runner 使用 Node 24 Actions runtime。VS Code 的 Node 工具链和 JetBrains 的 JDK 工具链独立配置。没有为了追新同时升级产品依赖或改变插件版本。

具体上线步骤、Secrets 名称、Marketplace policy、重试和回滚操作见 [PUBLISHING.md](PUBLISHING.md)。维持开关关闭，直到维护者完成审批规则和市场配置。

## gh 复查：历史失败与当前注解

通过 `gh run list` 和 Check Runs annotations API 复查全部现有运行：JetBrains 当前没有 conclusion=failure 的运行，只有 success 和 cancelled。最新 [39421829455](https://github.com/mio-kobo/mio-jetbrains/actions/runs/39421829455) 为 success，但保留两条 warning：Node 20 Actions 被强制使用 Node 24，以及 setup-java v4 弃用。本地 workflow 已升级并固定 Node 24 Actions；这些修改尚未 Push，旧运行注解仍会保留。

该成功运行跳过了完整 Plugin Verifier；本地 workflow 已改为完整执行，且本次本地 IDEA／GoLand 验证通过。没有用成功的普通构建替代兼容性结论。
