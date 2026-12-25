# M2.4 · Health Connect 读取探查

独立 Kotlin + Jetpack Compose 工程。应用名为「健康读取探查」，包名为 `com.shibozhao.health.probe`。仅在前台按键读取。没有网络、写入、后台或扩展历史权限，没有登录、后端地址、数据库、队列或同步任务。探查数据只在内存和页面中，未写入日志。

## 安装到真机

使用支持 Health Connect 的 Android 9 或以上手机。Android 14 及以上从系统设置打开 Health Connect，Android 9–13 先安装或更新 [Health Connect](https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata)。让 Gadgetbridge 向 Health Connect 写入数据，在 Health Connect 里检查数据来源和最近的记录。

用 Android Studio 打开本目录，安装 SDK Platform 36、Build Tools 36.0.0 和 Platform Tools，Gradle JDK 选 21。手机打开开发者选项和 USB 调试，用数据线连接并确认调试授权。选中手机运行 `app`，或在本目录执行以下 PowerShell 命令。命令行构建需要在 `ANDROID_HOME` 或本机 `local.properties` 中指定 SDK，以下示例使用环境变量。

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" devices
.\gradlew.bat :app:installDebug
```

也可执行 `.\gradlew.bat :app:assembleDebug`，将 `app/build/outputs/apk/debug/app-debug.apk` 传到手机后点开安装。首次构建需要联网下载 Gradle 和依赖。macOS / Linux 使用 `./gradlew`。

## 现场验收

1. 打开「健康读取探查」，点「申请缺少的权限」，核对步数、距离、活动消耗、总消耗、心率和睡眠。可以先拒绝一项。回来后点「读取 7 天并探查权限」。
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
