# 原版签名材料恢复记录

记录日期：2026-12-10；CI 与本地边界检查于 2026-12-13 复核。仓库：`ONEmengred/MindBellPomodoro`。本记录区分已核验事实与无法覆盖的搜索范围；没有找到原始私钥，不代表所有磁盘或备份都已穷尽。

## 结论

尚未恢复原版 Android release 私钥，不能生成或发布可覆盖正式版 1.0.3 的签名 1.0.4。当前稳定版仍是 1.0.3。不会生成替代发布密钥，也不会把 debug 或 unsigned APK 称为正式升级包。

官方 1.0.0 与 1.0.3 APK 均实际通过 `apksigner` 验签，各含一个签名者，证书 SHA-256 均为：

```text
5c042f782bb5fdb8e41fd56c1234de7a0b4b6e165cb56994ee503e9c87073197
```

本地当前 1.0.4 debug APK 可验签但证书不匹配；release APK 未签名。签名 guard 接受官方 1.0.0/1.0.3 APK，拒绝这两个当前 1.0.4 产物作为官方发布包。

## 搜索范围与限制

- 预期位置 `D:/DSHwork/keystore/mindbell-release.jks` 和 `D:/DSHwork/keystore-backup` 不存在。此前对 `D:/DSHwork` 的完整目录列举只看到 `tmp/joblog`、`tmp/joblog.zip`、`tmp/merge.json`、`tmp/pr.json`。
- 已对可访问的相关副本做有限检查，未发现密钥候选；当前用户回收站的有限元数据审计也未发现候选。
- 其他 Windows 用户的回收站无法访问；卷影副本检查需要管理员权限。
- 曾进行的 D: 广泛搜索达到文件数量上限，不能据此声称 D: 已完整搜索；本次不重复该广泛扫描。
- 2026-12-10 发布前只读远端审计确认：仓库 Actions secrets 数量为 0、环境数量为 0，主分支为 `84b472088bfc7a00e391dde2b4b570ccc8ac240c`；当时签名连续性修复分支尚不存在。该审计记录是发布前快照；修复分支和新工作流是否生效，以后续 PR、提交与 Actions 记录为准。

## CI 签名边界

CI 在读取 secrets 前运行合成数据测试与签名策略检查。仅官方仓库中受信任的 `main` push/手动运行或稳定版本标签可进入密钥恢复步骤；PR、计划任务和普通修复分支不得恢复密钥。稳定标签或手动明确要求签名时必须签名，缺失任一 secret、错误证书或无私钥条目都会失败关闭。普通 main 构建允许上传明确标注的未签名 release APK。签名 APK 还必须恰有一个签名者、匹配上述证书，并通过 APK v2 验证；临时材料由工作流清理。

Gradle 本地配置必须完整提供 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`；若指定必须存在且可读的普通文件。要求签名时不能降级为 unsigned。guard 的 23 项合成回归测试通过；另以真实 Gradle 8.9 执行抽取自当前构建配置的五项签名边界检查：必须签名但缺少配置、非法布尔参数、不完整配置、storeFile 不是普通文件均按预期失败，未要求签名且缺少配置时成功。这些检查使用 C: 上的合成独立工程，不生成密钥。Android 本地构建报告确认 68 项 JVM 测试通过、lint 0 Error/Fatal 和 21 Warning。Navigation 自定义 lint 检查因 API 不兼容被跳过。最新完整构建通知仅保留退出码 0，原始完整日志不可用，因此不声称其耗时或引用未核验日志。以上均为本地证据，远端 PR CI 与合并后 main CI 必须另行验证。2026-12-13 已重新运行 23 项 guard 测试和五项真实 Gradle 8.9 边界检查，全部符合预期。

PR #14 初始提交 `510e8f1f7e49b7193c812672249a26ff4c5d8628` 的两次 CI 均停在 Android SDK 初始化，尚未执行 lint、JVM 测试或 APK 构建。失败日志明确为 `Failed to find package 'tools'`：setup-android v3 默认请求的旧 `tools` 包已被移除。工作流现显式指定 `packages: 'platform-tools'`，继续单独安装 Android SDK 35 与 Build Tools 35.0.0；修复提交及合并后的 CI 结果应以对应提交的 [Actions 记录](https://github.com/ONEmengred/MindBellPomodoro/actions/workflows/android.yml)为准。

## 恢复所需材料

需要原始 JKS/PKCS12 keystore 文件，其中含有对应别名的 `PrivateKeyEntry`，并有正确的 keystore 密码、alias 和 key 密码；或者该原始 keystore 的完整、无损 Base64 备份及上述配置。恢复后仍必须验证证书指纹与官方证书一致，再受限配置到仓库 secrets。

APK、公开证书、证书指纹、alias 或密码都不能反向重建私钥。使用新密钥签出的 APK 无法作为原安装的兼容升级包。
