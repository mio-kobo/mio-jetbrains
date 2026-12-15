# 发布手册：mio-jetbrains

本仓库独立发布，标签为 **`jetbrains-V<version>`**。保留现有 `.github/workflows/ci-jetbrains.yml`、`publish-jetbrains.yml` 和发布守卫，不依赖另一插件或编译器的版本号。审计结果和测试边界见 [CI_CD_AUDIT.md](CI_CD_AUDIT.md)。

## 触发与审批

- 普通 CI：push、pull_request、workflow_dispatch，仅构建、测试、打包。
- Release Workflow：仅 `jetbrains-V*` Tag push 可进入生产；`workflow_dispatch` 永远是 Dry Run，即使从 Tag 手动运行、生产开关为 true，也不会签名、调用市场认证、创建 GitHub Release 或上传发布附件。
- 正式版本仅接受 `X.Y.Z`，拒绝前导零、预发布后缀、build metadata、另一平台前缀和 `vX.Y.Z`。校验源码、最终包内版本和身份。
- 生产 Job 复查 `GITHUB_SHA`、Tag、checkout HEAD 完全一致，且提交位于远端 main 历史。禁止移动 Tag；main 和 Tag 应配 ruleset。
- 仓库变量 `MARKETPLACE_ENABLED=true` 才允许全部生产 Job。当前为 false，本次未改动。该变量必须是 repository variable，因为 Environment 尚未进入时就要判断 Job 条件。
- 生产 Job 使用已有 Environment **`marketplace-jetbrains`**，必须在 Settings → Environments 添加 Required Reviewers、禁止自行审批、限制部署 Tag 为 `jetbrains-V*`，按组织策略禁止绕过。YAML 中写 Environment 名称不等于已经开启审批。不同 Job 可能分别要求批准。
- 发布串行，不取消执行中的流程；Dry Run 使用独立并发组。GitHub 默认并发仅保留一个 pending run，连续发布多个版本时应等上一版本结束后再开始，避免 pending run 被替换。
- 默认 `contents: read`；仅 GitHub Release 附件和最终公开 Job 具有 `contents: write`。CI 不获取发布 Secrets；checkout 不持久化凭据。

## 制品与 GitHub Release

构建和测试一次，上传 Actions Artifact；审批后下载同一制品并重新检查身份和 SHA256。生产先自动创建 **Draft Release**、生成 Release notes、附加安装包和 `.sha256`，再上传 Marketplace，成功后公开 GitHub Release。

创建 Release 使用 `gh release create --verify-tag`，只允许引用已经存在的 Tag，不能自动创建 Tag。Draft 先准备附件，因此也适合发布后不可变的 GitHub Release。构建、市场上传或签名失败不会公开新的 GitHub Release。市场上传后 GitHub finalization 失败时，Draft 保留供修复后重跑。

同名附件逐字节检查：完全一致时跳过；不同则停止；没有 `--clobber`。部分上传失败可补齐缺失附件。已经公开的 Release 不自动追加缺失附件或覆盖现有文件。

Actions Artifact 保留 30 天；CI Artifact 保留 7 天。GitHub Release 附件长期保留。文件名为 `mio-jetbrains-<version>.zip` 及对应 `.sha256`。校验时在文件所在目录运行 `sha256sum --check *.sha256`（macOS 可用 `shasum -a 256 -c *.sha256`）。

## JetBrains 凭据、签名与 Stable

固定 xmlId **`com.exmikupro.mio`**、vendor **`exmikupro`** 和已有 Marketplace 数字 ID **`35197`**。

1. 在拥有原插件上传权限的 JetBrains Marketplace 账户生成 Token，存入 Environment Secret **`JETBRAINS_PUBLISH_TOKEN`**。工作流将其映射为 Gradle 原有的 `PUBLISH_TOKEN` 环境变量；不要把 Token 写入 Gradle 文件。
2. 配置 PEM 多行 Secrets **`PRIVATE_KEY`**、**`CERTIFICATE_CHAIN`**，加密私钥另配 **`PRIVATE_KEY_PASSWORD`**。实际生产证书由维护者安全生成保管，不使用本次测试的临时证书。
3. 生产默认要求签名；缺少凭据或只配置部分凭据会失败。若明确选择无签名分发，必须由维护者显式设置 repository variable **`SIGNING_REQUIRED=false`**。普通 CI 和手动 Dry Run 不读取私钥，不要求签名。
4. prepare Job 对已经测试过的 ZIP 执行 `signPlugin`、`verifyPluginSignature`，比较签名前后的所有 ZIP entry 字节，随后重新生成最终 SHA256。GitHub Release 和市场上传使用同一个最终签名文件。
5. 签名/发布 Step 禁用 configuration cache，密钥仅注入签名 Step，不输出密钥。`verifyPluginSignature` 显式读取 `build/release-signed.zip`；`publishPlugin` 覆盖 `archiveFiles`，排除 buildPlugin/signPlugin，只上传已下载的 ZIP。
6. 稳定版本频道是 **`default`**（市场显示 Stable）。保留 Gradle 对含 `-` 版本的 eap 映射，但本工作流拒绝预发布版本，不能自动走 eap。

当前源码 `build.gradle.kts project.version=0.6.1`，市场也已有 `0.6.1`。正式更新前必须选择尚未发布的更高版本并更新 changeNotes，不能重新上传 0.6.1。`gradle.properties` 不另存插件版本；`printReleaseVersion` 读取实际 Gradle project.version，插件描述符由 Gradle patch。

## 本地验证与 Verifier

使用 JDK 21、Gradle Wrapper 9.1.0、Kotlin 2.2.20、IntelliJ Platform Gradle Plugin 2.19.0。Wrapper 下载有固定 SHA256，CI 另验证 Wrapper JAR。

```sh
python3 -B .github/scripts/test_plugin_release.py -v
bash ./gradlew --no-daemon clean test buildPlugin verifyPluginStructure verifyPluginProjectConfiguration verifyPlugin
bash ./gradlew --no-daemon -q printReleaseVersion
python3 -B .github/scripts/plugin-release.py jetbrains jetbrains-V0.6.1 --gradle-version 0.6.1 --stable --archive build/distributions/mio-language-support-0.6.1.zip --checksum
```

Linux 构建/测试前加 `xvfb-run -a`。CI、手动 Release Dry Run 和正式构建都完整执行 `verifyPlugin`，目标为 IDEA、GoLand **2025.3.2**。兼容声明 `since-build=253`、无上限，但这不表示已经验证了所有未来 IDE；扩展兼容目标应单独测试。报告在 `build/reports/pluginVerifier`，测试结果在 `build/test-results`。

参考：[Token 和发布](https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html)、[签名](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html)、[Gradle 发布任务](https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-tasks.html)。

## 维护者上线步骤

1. 审查并合入本次本地修改，通过远端 CI 和 Release Workflow 手动 Dry Run，下载 Artifact 安装检查。手动运行无 publish/dry_run 选项，始终只验证。
2. 配置 `marketplace-jetbrains` 审批和 Tag 部署策略、main 分支审核/必需检查、`jetbrains-V*` Tag ruleset（限制创建，禁止移动/删除）。本次未修改服务端设置。
3. 完成上述市场凭据／policy；检查市场公开版本和账户内待审核队列。公开 API 无法证明没有不可见的待审核上传，网络或 schema 错误会让守卫失败。
4. 确认准备完毕后由维护者将 `MARKETPLACE_ENABLED` 改为 true。先更新插件版本、锁文件／changeNotes 并合入 main，再由维护者创建并推送 `jetbrains-V<version>`。它会自动准备 Draft Release，审批后上传市场并公开 Release；无需预先手工创建 Release。
5. 上传成功后检查安装、兼容性和市场审核状态。JetBrains 审核是异步过程，工作流成功只代表上传成功，GitHub Release 公开不代表市场已批准。

## 失败和安全重试

- 构建失败保留日志和诊断 Artifact；不使用 continue-on-error、skip-duplicate 隐藏错误。网络故障修复后优先 **Re-run failed jobs**，复用本次构建和签名 Artifact，避免 Re-run all jobs 生成不同字节。
- 市场上传前和审批后均检查重复版本；审批后再次验证 checksum、身份和 Tag 历史。检查失败不尝试上传。
- 附件部分上传失败：只补缺失文件；相同文件可重试，不同文件停止调查。finalize 失败时，只重跑 Release Job，它会重新核对附件。
- 市场上传结果不确定时，先查市场版本和待审核队列。已成功上传的版本会被重复守卫拒绝，不自动再次上传。若市场已成功而 GitHub Release 仍是 Draft，核对附件和上传结果后由维护者单独完成 GitHub Release，不能绕过守卫重发市场包。
- 同时跨 GitHub 和市场的原子事务不存在。失败时 Draft 和 Actions 日志保留用于恢复；不会因失败删除市场版本、移动 Tag 或覆盖资产。Artifact 过期后不重建覆盖同一已发布版本。
- 回滚使用更高补丁版本；必要时由插件拥有者处理市场隐藏／下架，不自动 unpublish 整个插件。

本次只修改本地文件及运行离线／只读检查，未 Push、未创建 Tag 或真实 Release、未发布 Marketplace、未修改 Mio 编译器仓库。
