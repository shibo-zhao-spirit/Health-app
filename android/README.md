# M3.2 · 安卓训练记录与手动同步

独立 Kotlin + Jetpack Compose 工程。应用名为「健康手动同步」，沿用包名 `com.shibozhao.health.probe`。用同一签名可覆盖 M2.5。登录后可切换「手动同步」「训练」「探查」。只有手动按键才会读取并上传健康批次，没有自动队列、定时任务、WorkManager 或 Health Connect 写入权限。

## 训练记录

使用已升级至 V5 的 [M3.1 后端](../backend/README.md#训练记录)。训练与手动同步共用服务地址、登录和 401 轮换逻辑，训练不需要 Health Connect 权限。

1. 点「训练」，选择推、拉或腿腹开始记录。点「休息」直接保存当天的空组记录。
2. 点「添加动作」。腿腹页可同时选腿部和腹部动作。每个动作下方显示最近一次同类型训练中的相应重量和次数，未找到显示「上次无记录」。
3. 填入重量（0–500 kg，最多两位小数）、次数（1–100）、RIR（0–5），按需打开热身开关。在某组下方点「加组」插入空白组，点「复制上一组」沿用该组数值和热身状态。「删组」后自动重排整次训练的组序。
4. 点「保存训练」整单提交。按上海日期记录，选择类型和首次有效提交分别作为开始和结束时间。成功后清空表单并提示。切换到同步页或旋转屏幕时保留草稿。
5. 每次提交前，加密保存一份待确认记录。失败可在训练页继续编辑、手动重试。若收到响应前断网，服务端仍可能已保存，请核对后再重试，避免重复创建。重启后只恢复最后一次尝试提交的内容。成功、放弃、主动退出或改用其他账号或地址登录时清除此副本。

## 安装到真机

使用支持 Health Connect 的 Android 9 或以上手机。Android 14 及以上从系统设置打开 Health Connect，Android 9–13 先安装或更新 [Health Connect](https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata)。让 Gadgetbridge 向 Health Connect 写入数据，在 Health Connect 里检查数据来源和最近的记录。

用 Android Studio 打开本目录，安装 SDK Platform 36、Build Tools 36.0.0 和 Platform Tools，Gradle JDK 选 21。手机打开开发者选项和 USB 调试，用数据线连接并确认调试授权。选中手机运行 `app`，或在本目录执行以下 PowerShell 命令。命令行构建需要在 `ANDROID_HOME` 或本机 `local.properties` 中指定 SDK，以下示例使用环境变量。

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" devices
.\gradlew.bat :app:installDebug
```

也可执行 `.\gradlew.bat :app:assembleDebug`，将 `app/build/outputs/apk/debug/app-debug.apk` 传到手机后点开安装。首次构建需要联网下载 Gradle 和依赖。macOS / Linux 使用 `./gradlew`。

## 登录与上传

1. 启动后端服务，确保手机网络能访问后端。地址初始为空。输入完整服务根地址，不带 `/api/v1`，点「保存地址」。重新打开应用检查是否保留。也可直接登录并自动保存地址。
2. 局域网示例为 `http://192.168.1.20:8080`，请替换为手机可达的主机地址及端口。虚拟机 NAT 地址可能只对宿主机可达。HTTP 会明文传输密码、令牌和健康数据，仅供受信任的私网调试。cpolar 使用自己控制的 `https://<域名>`，只转发后端端口，不暴露数据库。客户端不跟随重定向，不绕过 TLS 证书检查。
3. 输入已有用户名和密码，点「登录」。要更换服务器，点「清除本机登录 / 更换地址」。此操作删除本机会话和未确认批次，不撤销服务器上的其他会话。
4. 点「申请缺少的权限」，允许步数、距离、活动消耗、基础代谢、心率和睡眠。旧版已授权的原始总消耗仅用于本地探查。先在 Gadgetbridge 完成一次同步，再点「读取 7 天并上传」，保持页面在前台。
5. 核对批次 ID、是否为重复回放、范围应用和跳过数、整批新增/更新/删除/跳过记录数。逐行检查日期、指标、提交条数、`APPLIED` 或 `SKIPPED`、原因和服务端 `revision`。提交条数来自请求，后端只提供整批增改删计数。空记录范围跳过时记录计数可以是 0。

### 读取与版本约定

- 严格过滤来源 `nodomain.freeyourgadget.gadgetbridge`。按上海自然日读今天和前六天，截止本次读取开始时刻，左闭右开。按 [M2.3 契约](../README.md) 每天最多 8 个范围，通常共 56 个。每次新读生成新的 UUID，安装实例使用本地随机设备 ID。
- 步数和距离用同来源按日聚合。活动消耗单独上传。`total_kcal` 仅在当天有同来源有效基础代谢原始记录，且能取得同一时间窗口的 [基础消耗聚合值](https://developer.android.com/reference/kotlin/androidx/health/connect/client/records/BasalMetabolicRateRecord) 时与活动消耗相加。基础代谢率不能直接当成当日已消耗的千卡。缺少可靠数据时传 `PARTIAL`，权限缺失传 `NO_PERMISSION`。
- 心率与睡眠向前多查询一天以捕获跨日记录，只上传窗口内的样本和在窗口内结束的完整睡眠。心率时间戳按后端微秒精度统一，同刻保留读取顺序最后一条，按去重结果计算 `hr_avg` 和 `hr_max` 并上传 `heart_rate_sample`。睡眠 `recordKey` 使用 metadata ID，按结束日上传，未出现的分期显式传 `null`。
- 没有权限的指标独立传 `NO_PERMISSION`。已读无数据用 `EMPTY`，分页中途失败会丢弃不完整集合。返回结果逐一校验后，按服务器、用户名、来源、日期和指标保存所有范围的版本，包括跳过的范围。遇到 `REVISION_CONFLICT`，再次点「读取 7 天并上传」以新版本重新读取。

### 复测清单

| 操作 | 预期 |
| --- | --- |
| 成功上传后重启应用，再次手动同步 | 保持登录，新批次 ID，相同已应用范围的版本继续递增 |
| 仅撤销心率权限后同步 | 心率样本、均值及最大值均为 `SKIPPED / NO_PERMISSION`，其他范围独立处理 |
| 授权基础代谢，但 Gadgetbridge 当天没有相应记录 | `total_kcal` 为 `SKIPPED / PARTIAL`，无虚构的基础消耗 |
| 已登录后断网点上传，再恢复网络，重新打开应用 | 显示未确认批次，等待手动点「重试原批次」，ID 与请求字节保持不变。如果服务端已经处理过，显示重复批次回放 |
| 在重试前撤销原批次含数据的权限 | 不发送原批次，可恢复授权或放弃后重新读取 |
| 登录约 16 分钟后再同步，服务端返回 401 | 只调用一次 refresh，保存新令牌对后用原请求重试一次。轮换失败或再次 401 回登录页，原地址和账号登录可重试 |

令牌对和唯一一份未确认请求体通过 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 密钥和 [AES-GCM](https://developer.android.com/privacy-and-security/cryptography) 加密保存在应用的非备份目录。密码不持久化。收到有效回执并保存版本后清除重试副本。放弃批次、主动清除本机登录或改用其他地址或账号成功登录也会清除副本。不要在截图中分享密码、令牌或完整健康明细。

## M2.4 本地探查复测

1. 点「探查」或登录页的「打开本地探查（不上传）」，点「申请缺少的权限」，核对步数、距离、活动消耗、总消耗、心率和睡眠。可以先拒绝一项。回来后点「读取 7 天并探查权限」。
2. 读取窗口按 `Asia/Shanghai` 取今天和前六天，从首日零点到本次读取时刻，左闭右开。每类已授权记录读完全部分页。来源下的数量是记录数。点「查看原始记录」核对 UTC 起止时间、`metadata.id`、`dataOrigin.packageName`、`lastModifiedTime` 和指标值。心率、睡眠可逐条展开看样本及分期原值。
3. 在同一页面点「重读并比较 ID」。也可等 Gadgetbridge 补写或修正数据后重读。按类型、包名、开始时间配对，分别统计相同、变化、无法唯一配对或 ID 为空、仅一次出现的键。开始时间也变了的记录无法靠该方法配对。两次相同只代表本次观测。重新创建页面、进程退出、该类读取失败或权限丢失会清除对应基线。
4. 核对全窗及每段睡眠内的心率样本数、重复时间戳数和最短、中位、最长间隔。每个心率来源单独跨记录排序，间隔按不同时间戳计算。睡眠区间与读取窗口取交集，包含会话内清醒期。缺权限、无样本、只有一个时间戳分别显示。分期列出实际代码、名称和段数，空列表不推断睡眠阶段。
5. 每日步数取全来源 `StepsRecord.COUNT_TOTAL`。输入 Gadgetbridge 同日显示的步数，页面显示是否一致及差值（Health Connect 减 Gadgetbridge）。建议先核对昨天，留意时区、来源优先级和同步延迟。未填、无聚合值和零步分开处理。重读后需重新输入。
6. 到「权限设置」撤销任意一项，返回后再次点读取。系统可能终止应用进程，重新打开即可。未授权项仅发一次 `pageSize = 1` 的 `readRecords`，展示实际异常或首页条数并丢弃内容。已授权项继续独立读取。权限列表变化后旧结果清空。若系统不再弹授权框，可在 Health Connect 的应用权限中调整。

## 本地检查

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

单元测试使用构造的边界值。真实 ID、来源、采样间隔、分期、步数差和拒权行为均以手机页面为准。

Android 官方文档涵盖 [权限与设备支持](https://developer.android.com/health-and-fitness/health-connect/get-started)、[分页读取](https://developer.android.com/health-and-fitness/health-connect/read-data) 和 [步数聚合](https://developer.android.com/health-and-fitness/health-connect/aggregate-data)。
