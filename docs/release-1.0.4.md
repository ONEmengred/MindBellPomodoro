# 1.0.4 发布准备

版本号 `1.0.4`，versionCode `5`，applicationId `com.mindfulfocus`，支持 Android 8.0（API 26）及以上。

## 改动

- 番茄任务名随会话保存，暂停、恢复和切换阶段时保留，并写入专注历史；旧快照兼容空任务名。
- 增加番茄钟铃声、音量与阶段通知设置，声音、震动及阶段通知独立控制；设置原子更新，避免连续操作相互覆盖。
- 关闭系统云备份和设备迁移备份，任务名、设置和历史仅保留在当前设备。卸载或清除数据会移除这些数据。
- 从最近任务划掉应用后，停止会话、声音、震动、通知和待触发闹钟；按划掉时刻结算实际练习，保留历史与设置。迟到广播、重新打开和开机不会自动恢复被停止的会话。
- 用户再次开始或恢复会话时，先完成持久化状态恢复，再启动前台服务，避免状态恢复与服务启动交错导致计时缺少后台服务。
- 完成、手动停止和任务移除的历史结算采用稳定记录标识及持久化截止位置，避免历史已写入而会话快照未保存时重复记账。
- CI 增加 lint 与 release 构建；缺少签名配置时单独保存明确标注的未签名产物，持续运行周检和依赖更新检查。

## 构建验证

本次最终代码的 JVM 回归测试共 68 项，0 失败、0 错误、0 跳过：计时引擎 25 项、会话结算 15 项、番茄持久化 8 项、任务移除与服务生命周期 20 项。测试使用 JDK 17 / Gradle 8.9 / Android SDK 35，生命周期测试使用 Robolectric API 28。

已使用 JDK 17 / Gradle 8.9 / Android SDK 35 完成 `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease`，退出码 0，`BUILD SUCCESSFUL in 1m 31s`。lint 报告为 0 Error/Fatal、21 项 Warning；其中旧版 Navigation 自定义 lint 检查因 API 不兼容被跳过，构建还输出 Kotlin analysis API 与状态栏颜色弃用警告，因此不代表所有静态检查均已覆盖。

两份 APK 的版本元数据均为 `1.0.4` / versionCode `5`。本地构建产物：

| 产物 | 大小（字节） | SHA-256 |
| --- | ---: | --- |
| debug（调试签名） | 19,507,704 | `dfee2a46b196663c2549ee659decbf34707cd46698aa451361c73309fe19a15f` |
| release（未签名） | 13,349,585 | `809a20b3d3af5dd8b97ee3cf894c0b74cc7d4b88e146c1050f88a1af62a87051` |

设备端锁屏、Doze、厂商任务移除行为与硬件音频仍需真机回归，步骤见 [任务移除回归说明](task-removal-regression.md)。

## 签名与下载状态

当前仍未取得原版签名私钥；仓库 Actions 未配置签名 secrets。本次不发布声称可覆盖升级的正式签名包。

- `MindBellPomodoro-1.0.4-debug.apk`：调试签名的测试包，不能覆盖使用原版签名的 1.0.3。请在没有正式版数据的测试设备或模拟器上使用。
- `MindBellPomodoro-1.0.4-release-unsigned.apk`：供检查或使用原始密钥签名的 release 构建，未签名时不能直接安装。
- 当前稳定下载仍为 [1.0.3](https://github.com/ONEmengred/MindBellPomodoro/releases/tag/v1.0.3)。不要为了安装测试包而卸载保存有重要历史的正式版。

签名连续性基准来自已发布 1.0.3 APK 的签名证书 SHA-256：

```text
5c042f782bb5fdb8e41fd56c1234de7a0b4b6e165cb56994ee503e9c87073197
```

取得原始 keystore 后，使用原密钥签名，并核对证书、版本与保留数据升级行为，才能发布正式 1.0.4。新建密钥不能保持原安装的升级兼容性。
