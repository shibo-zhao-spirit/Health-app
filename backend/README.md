# 健康管理后端

## 可选的准备度解释

仅通过服务器环境变量配置，Compose 已将下列变量传给后端。未配置时不发起模型请求。不要将实际凭据写入仓库或安卓应用。

| 变量 | 用途 |
| --- | --- |
| `AI_ENABLED` | 设为 false 可关闭解释。默认在以下三项齐全时启用 |
| `AI_API_KEY` | 仅在服务端读取，用于 Bearer 认证 |
| `AI_ENDPOINT` | 可信模型服务的完整 HTTPS Chat Completions 地址，含路径，不含查询参数 |
| `AI_MODEL` | 对应模型标识 |
| `AI_DAILY_LIMIT` | 按上海日期统计的全站请求上限，默认 20，设为 0 则只使用缓存或规则原文 |

今日接口返回 `aiEnabled`。用户点击后，客户端以 Bearer JWT 调用 `POST /api/v1/readiness/today/{id}/explanation`，无需请求体。跨用户、非今日或不存在的快照返回 404。响应有 `source` 和 `text` 两个字段。

- `DISABLED` 表示未启用，安卓隐藏入口。
- `AI` 是 100 字内的中文说明。只提供规则结构化结果，不含用户 ID、打卡备注、体重或原始样本。模型按重要性选句组段，后端逐句验证档位、总分、触发原因和快照事实，不写回评分。
- `RULE` 是快照规则原文。超限、请求异常、超过 5 秒、格式不合或超出允许内容时降级。

V9 用快照主键保证只发起一次请求。发送前在同一个短事务中登记快照并占用当天额度，模型调用在事务外执行。失败计入额度，后续相同快照复用已有结果或规则原文。并发生成期间其他请求直接返回规则原文。

## 体重记录

Flyway V8 增加独立的体重表，不参与准备度。以下路径均需 Bearer JWT，用户身份只取自令牌。

- `GET /api/v1/weights` 返回含今天在内的 90 个上海自然日内已有的记录，按日期升序排列。
- `PUT /api/v1/weights/{YYYY-MM-DD}` 接收 `{"weightKg":65.4}`，同一天覆盖修正，返回日期与体重。拒绝未来日期、非数字、超出 30–200 kg 和超过一位小数的输入。
- `DELETE /api/v1/weights/{YYYY-MM-DD}` 仅删除自己的记录，无论是否已有记录均返回 204。

## 14 天趋势

`GET /api/v1/trends` 仅使用已验签 JWT 的用户身份，按上海日期升序返回今天及前 13 天。只读查询，使用同一事务快照，不生成准备度或补写数据。字段如下。

| 字段 | 口径 |
| --- | --- |
| date | 上海自然日 |
| sleepSeconds、heart | 与准备度共用最长睡眠段及 01:00 至 06:00 的心率均值，排除软删除 |
| steps | 当日各来源有效步数的最大值 |
| sessions、volumeKg | 非休息训练次数、正式组重量乘次数之和，明确休息为 0 |
| tier | 同日 ID 最大的快照档位，UNKNOWN 表示已有快照但无法判断 |

无记录的指标返回 null。周报由客户端使用这 14 条记录计算，无需额外接口。

## 训练准备度参考

所有接口以 `/api/v1` 为前缀，只用已验签 JWT 的 `sub` 识别用户。日期按上海时间计算。

| 方法与路径 | 行为 |
| --- | --- |
| `GET /checkin/today` | 查今日打卡，未填写返回 204 |
| `PUT /checkin/today` | 保存或修正当天唯一打卡，同一事务中追加快照，返回今日页数据 |
| `GET /readiness/today` | 读取当前概览、打卡与最新快照，无快照时 snapshot 为 null，读取不写库 |
| `POST /readiness/today` | 按当前输入追加一份今日快照，返回今日页数据 |
| `GET /readiness/history?from=2026-12-01&to=2026-12-14` | 含首尾，最多 366 天，按日期与快照 ID 倒序返回全部版本 |
| `POST /readiness/recalculate?date=2026-12-14` | 按指定上海日期重新取数，追加并返回一条快照。缺少日期、无效日期和未来日期返回 400 |

打卡请求示例

```json
{"fatigue":2,"soreParts":["legs","abs"],"soreness":3,"sleepQuality":4,"notes":"晨间打卡"}
```

三项评分为 1–5 的整数，疲劳和酸痛从轻到重，睡眠质量从差到好。部位可多选 push、pull、legs、abs，
无酸痛单选 none。备注可省略，最多 1000 字符。不要传日期或用户 ID。
今日页的 asOf 是查询时间，overview 含原始摘要及各项同步覆盖时间。AVAILABLE、UNSYNCED、NO_PERMISSION、
EMPTY 分别表示有数据、未同步、未授权、无数据。同步跳过时可能保留旧值，until 仍表示已入库范围的上界。
快照的 inputUntil 表示计算窗口截止时间，generatedAt 是实际生成时间。每次成功提交或生成都会新增一版。

补同步后重算历史日期时，沿用该用户当日最后一版的 inputUntil，使用截至该时刻发生、目前已入库的最新数据。
当日从未生成过快照时采用当日上海时间 12:00，避免计入晚间训练。重算今天使用当前时刻。
查询同日所有版本可将 from、to 设为同一天。客户端收到响应前若断网，可先查历史确认新版本是否已创建。

### v1 计分

`application.yml` 的 `readiness.weights` 可分别配置五个正整数权重，也可用 Spring 环境变量覆盖
（如 `READINESS_WEIGHTS_SLEEP`）。各项及加权总分四舍五入到 0–100。

| 维度 | 默认权重 | 规则 |
| --- | ---: | --- |
| checkin | 35 | 疲劳、酸痛反向计分，睡眠质量正向计分，三项等权线性换算 |
| sleep | 25 | 取目标日结束、早 6 点前开始的最长一段，3 小时为 0 分，每多 1 小时加 20 分。分期不参与 |
| heart | 20 | 取 01:00（含）至 06:00（不含）样本均值，超过个人基线每 1% 扣 5 分，低于基线不额外加分 |
| training | 12 | 截止前 48 小时已结束的训练每个正式组扣 3 分。无起止时间按此前两个完整自然日计，明确休息计 0 组，无记录视为缺失 |
| activity | 8 | 只取昨日步数，多来源取最大值，超过 8000 的部分每 150 步扣 1 分 |

个人基线取目标日前 14 天，至少 10 晚有效睡眠且其中至少 7 晚有夜间心率，按夜均值等权平均。
未满足时心率不计分。缺项得分为 null，有效权重为 0，其余按可用权重之和重新归一。
前 14 天有效睡眠不足 7 晚或缺至少两项时置信度低，缺一项为中，齐全为高。

总分 ≥75 为可正常训练，50–74 为建议减量，低于 50 为建议休息。疲劳或酸痛 5 级、昨夜睡眠不足 5 小时
均强制进入休息档，保留计算分数并显示触发原因。局部酸痛可换部位。睡眠时长和打卡都缺失时返回 UNKNOWN，
总分为 null。以上只用于日常训练安排参考。

`POST /api/v1/sync/batches` 的同步表、请求和响应见[项目 README](../README.md)。
部署请按项目 README 中的虚拟机 Docker Compose 步骤执行。以下是可选的 Windows 开发检查，
使用 JDK 21 和 Maven 3.9。PowerShell 命令均从项目根目录执行。

## 登录接口

请求使用 `Content-Type: application/json`。健康检查、登录和刷新允许匿名调用，其余请求要求
`Authorization: Bearer <accessToken>`。受保护接口只从已验签 JWT 的 `sub` 取用户 ID，
不使用请求体、查询参数或自定义请求头声明的身份。

| POST 路径 | JSON 字段 | 成功响应 |
| --- | --- | --- |
| `/api/v1/auth/login` | `username`、`password` | 200，返回令牌对 |
| `/api/v1/auth/refresh` | `refreshToken` | 200，返回新令牌对，旧 refresh token 立即失效 |
| `/api/v1/auth/password` | `oldPassword`、`newPassword`，另需 Bearer 认证 | 204，吊销本人全部 refresh token，已签发 JWT 自然过期 |
| `/api/v1/auth/logout` | `refreshToken`，另需 Bearer 认证 | 204，只吊销本人提交的 refresh token，重复登出仍返回 204 |

令牌对包含 `tokenType`（Bearer）、`accessToken`、`expiresIn`（900 秒）和 `refreshToken`。
JWT 使用 HS256，签发者为 `health-app`，过期无宽限期。登出后，已签发的 JWT 仍可用至过期。
refresh token 由 32 字节随机数生成，数据库只存 SHA-256 摘要，每次签发有效期 30 天。
刷新时直接发送 refresh token，由数据库记录确定归属。不要附加过期的 JWT。
如果附带 JWT，需有效且属于同一用户。客户端应串行刷新并保存新令牌对。

改密时旧密码不符返回 400 和 `WRONG_PASSWORD`。新密码至少 10 个字符，含字母和数字，UTF-8 最多 72 字节，否则返回 400 和 `WEAK_PASSWORD`。已有账号仍可用原密码登录后修改。

Flyway V7 按用户名持久化登录失败计数。未知用户名与密码错误前四次均返回 401 和 `INVALID_CREDENTIALS`，第五次和其后 15 分钟内均返回 423 和 `LOGIN_LOCKED`，期间尝试不延长锁定。成功或锁定到期后重新计数。

按直连 IP 在单个后端进程内限流，每 60 秒最多 10 次登录尝试，含成功请求。
超限返回 429 和 `Retry-After: 60`，重启会清空计数。请勿在日志中记录密码或令牌。

## 训练记录

以下路径均以 `/api/v1` 开头，需携带 Bearer JWT。动作库由所有登录用户共享，训练记录仅本人可见。

| 请求 | 成功响应 |
| --- | --- |
| `GET /exercises` | 200，动作数组，每项含 `id`、`name`、`bodyPart`、`equipmentType`。可选 `?bodyPart=legs`，支持 `push`、`pull`、`legs`、`abs` |
| `POST /training/sessions` | 201，返回新记录及全部组 |
| `GET /training/sessions/{id}` | 200，返回单条记录及全部组 |
| `PUT /training/sessions/{id}` | 200，整体替换记录及全部组，保留原 ID |
| `DELETE /training/sessions/{id}` | 204，同时删除所属组 |
| `GET /training/sessions?from=2026-12-01&to=2026-12-07` | 200，含首尾日期的记录数组，无记录返回 `[]` |
| `GET /training/sessions/latest?type=legs_abs&before=2026-12-07` | 200，返回指定日期之前最近一次同类型记录及全部组。省略 `type` 时查询全部类型（含休息），省略 `before` 时包含所有日期 |
| `GET /training/summary?date=2026-12-03` | 200，返回当天正式组总组数、总容量和各部位明细 |

创建和替换共用请求格式。下例的动作 ID 对应 V4 初始动作库的腿举和器械卷腹，实际使用时从动作列表获取 ID。

```json
{
  "date": "2026-12-03",
  "type": "legs_abs",
  "startAt": "2026-12-03T18:00:00+08:00",
  "endAt": "2026-12-03T19:00:00+08:00",
  "notes": "腿腹",
  "sets": [
    {"exerciseId": 18, "setOrder": 1, "weightKg": 40, "reps": 12, "rir": 5, "warmup": true},
    {"exerciseId": 18, "setOrder": 2, "weightKg": 82.5, "reps": 8, "rir": 2, "warmup": false},
    {"exerciseId": 22, "setOrder": 3, "weightKg": 25, "reps": 10, "rir": 1, "warmup": false}
  ]
}
```

- `type` 为 `push`、`pull`、`legs_abs` 或 `rest`。推、拉各选对应部位，腿腹同一次，可选 `legs` 和 `abs`。
  训练至少有一组。休息日传空数组，例如 `{"date":"2026-12-04","type":"rest","sets":[]}`。
- `date` 为上海自然日，创建和修改均不能填未来日期。开始和结束时间可一起省略，填写时用带时区偏移或 Z 的 ISO 8601 时间，精度最多微秒。
  开始时间换算成上海日期后须与 `date` 相同，结束时间须晚于开始时间，允许跨午夜。`notes` 可省略。
- 每组字段均必填。`setOrder` 为整次训练内唯一的正整数，返回时按升序排列。
  `weightKg` 为 0–500 千克，最多两位小数。`reps` 为 1–100 的整数，`rir` 为 0–5 的整数。
  `warmup` 用布尔值区分热身组和正式组。下次训练可按 `exerciseId` 找到上次各组的重量和次数。
- 返回记录多一个服务端生成的 `id`。列表和最近一次查询都按日期、开始时间、ID 依次倒序，同日未填时间的排在最后。
  创建和替换在事务中执行，任意一组失败会回滚整次写入。
- 参数非法返回 400，JWT 缺失或失效返回 401。记录不存在、属于其他用户或查不到上次训练均返回 404。

单日汇总按本人的训练日期合并当天所有记录，排除热身组。`workingSets` 为正式组数，`volumeKg` 为各正式组重量乘次数之和。
腿腹合练按动作部位分别累计。休息日和无记录日期各项均为 0。若当天只保存了上面的示例，汇总如下。

```json
{
  "date": "2026-12-03",
  "workingSets": 2,
  "volumeKg": 910,
  "byBodyPart": {
    "push": {"workingSets": 0, "volumeKg": 0},
    "pull": {"workingSets": 0, "volumeKg": 0},
    "legs": {"workingSets": 1, "volumeKg": 660},
    "abs": {"workingSets": 1, "volumeKg": 250}
  }
}
```

## 本地集成测试

```powershell
mvn -f backend/pom.xml clean verify
```

测试通过 Zonky 在本机随机端口启动临时 PostgreSQL 16.16，分别以 `dev` 和 `prod` 启动应用并请求
`/actuator/health`。覆盖 Flyway 首次及重复迁移、账号初始化、BCrypt 校验、唯一约束和外键。
同步表测试从带用户和令牌的 V1 库升级到 V2，写入心率样本后升级到 V3，验证旧样本仍有效。
覆盖五张表的唯一键、来源和用户隔离、日指标类型与单位、
软删除和恢复、分期未知值以及同一采样时刻的时区换算。
鉴权测试通过 HTTP 覆盖登录、统一报错、限流、哈希存储、令牌过期与篡改、轮换、吊销和用户隔离。
还会并发刷新同一令牌并模拟签发失败，检查事务回滚。无效初始密码或 JWT 密钥会触发预期的启动失败日志，
模拟写库失败时会出现预期的数据库约束异常和 HTTP 500。结束后自动关闭应用和临时数据库。
首次运行需要从 Maven Central 下载依赖，无需安装 Docker 或预建数据库。

批次上传测试使用 HTTP 登录取得 JWT，上传后直接查询 PostgreSQL 核对数据和窗口。
覆盖原始字节幂等、并发重试与版本竞争、修正和恢复、连续空读、权限撤销、部分读取、
身份与来源隔离。明细替换验证睡眠和心率的差集软删除、恢复、重复计数保护、跨日修正、时间边界、
空数组和版本冲突保护。回滚测试分别在写入和差集删除时让第二个范围触发约束异常，检查整批回滚后原请求可重试。
单独运行这组测试可执行 `mvn -f backend/pom.xml -Dtest=SyncIntegrationTest test`。

训练测试使用真实 HTTP 请求覆盖动作库、增删改查、腿腹合练、休息日、日期范围、指定类型或全部类型的最近一次查询、
跨用户隔离、数值边界、未来日期、动作筛选、单日分部位汇总与事务回滚。迁移测试在 V3 临时库中写入 7 天模拟步数，验证升级至最新版本后原值不变且动作只预置一次。
单独运行训练接口测试可执行 `mvn -f backend/pom.xml -Dtest=TrainingIntegrationTest test`。

全量预期结果为 `Tests run: 45, Failures: 0, Errors: 0, Skipped: 0` 和 `BUILD SUCCESS`。

## 连接已有 PostgreSQL

准备一个可连接的数据库和登录角色。默认的 `dev` 配置使用本机 5432 端口，库名和用户名均为
`health_app`。启动会运行 PostgreSQL 迁移，请使用专用数据库。首次启动时输入数据库密码和
自用账号的独立密码。已建立账号后无需再设置 `INITIAL_USER_PASSWORD`。
下面的开发命令临时生成 JWT 密钥，每次重启都会使旧 JWT 失效。虚拟机使用固定的 `.env` 密钥。

```powershell
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:DB_URL = "jdbc:postgresql://127.0.0.1:5432/health_app"
$env:DB_USERNAME = "health_app"
$env:DB_PASSWORD = (Get-Credential -UserName $env:DB_USERNAME -Message "请输入 PostgreSQL 密码").GetNetworkCredential().Password
try {
    $key = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($key) } finally { $rng.Dispose() }
    $env:JWT_SECRET = [BitConverter]::ToString($key).Replace("-", "")
    $env:INITIAL_USER_PASSWORD = (Get-Credential -UserName owner -Message "请设置自用账号初始密码").GetNetworkCredential().Password
    & "$env:JAVA_HOME\bin\java.exe" -jar backend/target/health-backend-0.0.1-SNAPSHOT.jar
} finally {
    Remove-Item Env:JWT_SECRET -ErrorAction SilentlyContinue
    Remove-Variable key -ErrorAction SilentlyContinue
    Remove-Item Env:INITIAL_USER_PASSWORD -ErrorAction SilentlyContinue
    Remove-Item Env:DB_PASSWORD -ErrorAction SilentlyContinue
}
```

应用默认仅监听本机。另开一个终端检查服务和数据库连接。

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health | ConvertTo-Json -Depth 5
```

- `dev` 应返回 HTTP 200，`status` 和 `components.db.status` 均为 `UP`。
- `prod` 需要显式设置 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`，健康检查仅返回总体状态。
- 无法连接数据库或迁移失败时进程以非零状态退出。按 Ctrl+C 停止正常运行的服务。

数据库会话和 Jackson 时区均为 `Asia/Shanghai`。Flyway 只维护一套 PostgreSQL 迁移，
脚本位于 `src/main/resources/db/migration`。初始化程序在迁移完成后检查用户表，只在空表时创建 `owner`。
