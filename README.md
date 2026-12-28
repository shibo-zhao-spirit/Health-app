# 健康管理 App

## M6 产品功能

- [账号安全](backend/README.md#登录接口)与[晨间提醒](android/README.md#晨间提醒)可在安卓「设置」管理。
- [体重趋势](android/README.md#体重趋势)按最近 90 个上海自然日展示，独立于准备度评分。
- [准备度 AI 解释](backend/README.md#可选的准备度解释)默认未配置。仅用户点按后才发送该快照的规则结果到指定模型服务。
- 后端升级前按下文备份。Flyway V7 至 V9 分别增加登录失败计数、体重记录、解释缓存和每日用量。

## Ubuntu 生产部署

以下在干净的 Ubuntu 24.04 LTS 上用有 sudo 权限的用户执行，默认 SSH 端口 22。生产使用独立项目 `health-prod`，下方旧版虚拟机章节仅供局域网开发。两个项目不共享数据卷，切换前请备份原库并用下文恢复流程迁移。

### 网络与 Docker

为自有域名（示例 `health.example.org`）添加指向服务器公网 IPv4 的 A 记录。只有能通过 IPv6 访问同一台机器时才添加 AAAA。使用直接 DNS 解析，关闭 CDN 代理和上游 TLS 终止，保证公网 TCP 443 直达 Caddy，无其他进程占用。允许出站 DNS、HTTPS，系统时间正确，CAA 如有限制需允许 Let's Encrypt。Caddy 通过 [TLS-ALPN-01](https://caddyserver.com/docs/automatic-https#tls-alpn-challenge) 自动签发和续期，证书保存在独立卷。防火墙与云安全组入站只允许 TCP 22、80、443，建议将 SSH 限制到管理 IP。这里不在 80 上启动服务，不提供 HTTP 跳转。

先确认 SSH 端口再开启 UFW。按 [Docker 官方安装步骤](https://docs.docker.com/engine/install/ubuntu/) 添加软件源。

```bash
sudo apt update
sudo apt install -y ca-certificates curl git openssl ufw cron util-linux
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow 22/tcp
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
sudo ufw status verbose

sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
. /etc/os-release
sudo tee /etc/apt/sources.list.d/docker.sources >/dev/null <<EOF
Types: deb
URIs: https://download.docker.com/linux/ubuntu
Suites: $VERSION_CODENAME
Components: stable
Architectures: $(dpkg --print-architecture)
Signed-By: /etc/apt/keyrings/docker.asc
EOF
sudo apt update
sudo apt install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
sudo systemctl enable --now docker cron
sudo docker compose version
```

Docker 发布端口可能绕过 UFW。生产文件只向宿主机发布 Caddy 的 TCP 443。8080 和 5432 仅在 Compose 网络内可用。以下命令在 root 的 Bash 会话执行，仓库与定时脚本都由 root 管理。

### 首次启动和 owner 初始化

```bash
sudo -i
git clone --branch main https://github.com/shibo-zhao-spirit/Health-app.git /opt/health-app
cd /opt/health-app
umask 077
unset DB_PASSWORD JWT_SECRET INITIAL_USER_PASSWORD DOMAIN
read -rp '输入已解析的域名（不含 https://） ' domain
(
  set -eu
  [[ "$domain" =~ ^[a-zA-Z0-9.-]+$ && "$domain" == *.* ]]
  set -o noclobber
  printf 'DOMAIN=%s\nDB_PASSWORD=%s\nJWT_SECRET=%s\n' "$domain" "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > .env
)
chmod 600 .env
prod() { docker compose -f docker-compose.prod.yaml --profile edge "$@"; }
prod config -q
(
  set -e
  IFS= read -rs -p '设置 owner 初始密码（非空，UTF-8 最多 72 字节） ' INITIAL_USER_PASSWORD
  echo
  export INITIAL_USER_PASSWORD
  prod up -d --build --wait --wait-timeout 180 postgres backend
)
prod exec -T postgres psql -U health_app -d health_app -c 'SELECT id,username,timezone FROM sys_user'
```

确认出现唯一的 `owner`。若已有数据，应用不会重置密码。用不含初始密码的容器替换首次容器，再启动代理。保管好登录密码和两份独立密钥，勿提交 .env 或分享完整配置。

```bash
prod up -d --no-deps --force-recreate --wait backend
prod up -d --wait
prod ps
prod logs --tail=30 caddy
curl --retry 12 --retry-all-errors --retry-delay 5 -fsS "https://$domain/actuator/health"
```

预期后端和数据库均为 healthy，公网返回 `{"status":"UP"}`。手机首次填写 `https://你的域名`，登录后自动保存，重开无需重填。默认不启用 edge 的本地测试可去掉 `--profile edge`，在后端容器内用 `busybox wget -qO- http://127.0.0.1:8080/actuator/health` 检查。

### 每日备份与恢复

在 root 会话使用下列命令。脚本对运行中的 PostgreSQL 执行自定义格式 pg_dump，成功后才轮转，保留最近 7 份。文件名使用 UTC，cron 按服务器本地时间每日 03:15 执行。备份含个人健康数据和账号信息，请加密异地保存，并另存 .env。

```bash
cd /opt/health-app
bash deploy/backup.sh
echo '15 3 * * * root cd /opt/health-app && /bin/bash deploy/backup.sh >> /var/log/health-backup.log 2>&1' > /etc/cron.d/health-backup
chmod 644 /etc/cron.d/health-backup
```

从旧虚拟机迁移时，先暂停手机同步，在旧仓库目录执行以下命令，将文件通过 SSH 安全传至新服务器。将最后一行中的 SSH 用户及主机换成实际值。在新服务器上用 sudo 将文件移至仅 root 可读的目录，下面恢复命令中的 `archive` 使用该文件的绝对路径。迁移完成后手机改用新地址重新登录。

```bash
umask 077
docker compose -f compose.yaml exec -T postgres pg_dump -U health_app -d health_app -Fc --no-owner --no-acl > health-transfer.dump &&
scp health-transfer.dump admin@health.example.org:~/
```

先恢复到全新临时库核对。用指定路径替换自动选择的最新备份即可恢复其他版本。

```bash
cd /opt/health-app
prod() { docker compose -f docker-compose.prod.yaml --profile edge "$@"; }
archive=$(ls -1t backups/health-*.dump | head -1)
prod exec -T postgres createdb -U health_app health_restore &&
prod exec -T postgres pg_restore -U health_app -d health_restore --no-owner --no-acl --exit-on-error --single-transaction < "$archive" &&
prod exec -T postgres psql -U health_app -d health_restore -c 'SELECT count(*) FROM sys_user' -c 'SELECT version,success FROM flyway_schema_history'
```

需要正式切换时，先停止写入、另做最终备份，确认临时库是目标版本且没有其他客户端连接。下列命令保留原库，若已存在 `health_before_restore` 请先改用其他未占用的名字。只做演练时跳过切换，核对后可执行 `prod exec -T postgres dropdb -U health_app health_restore` 清理演练库。

```bash
prod stop caddy backend
bash deploy/backup.sh &&
prod exec -T postgres psql -X -v ON_ERROR_STOP=1 -U health_app -d postgres \
  -c 'ALTER DATABASE health_app RENAME TO health_before_restore' \
  -c 'ALTER DATABASE health_restore RENAME TO health_app' &&
prod up -d --wait
```

### 升级

在同一路径和项目名下升级。数据库卷随容器重建保留，Flyway 在启动时迁移。不要使用 `down -v`、清理卷或重新生成密钥。更新 .env 不会修改已有数据库角色的密码。

```bash
sudo -i
cd /opt/health-app
prod() { docker compose -f docker-compose.prod.yaml --profile edge "$@"; }
bash deploy/backup.sh &&
git pull --ff-only origin main &&
prod config -q &&
prod up -d --build --wait --wait-timeout 180 &&
prod up -d --no-deps --force-recreate caddy
prod ps
curl -fsS "https://$(sed -n 's/^DOMAIN=//p' .env)/actuator/health"
```

## M4 训练准备度参考

Flyway V6 新增每日打卡与追加式快照。打卡、生成、历史查询及权重配置见[后端说明](backend/README.md#训练准备度参考)。

## M3.1 训练记录后端

Flyway V4 新建 `exercise`、`training_session` 和 `training_set`，V5 将动作补齐至 27 个并收紧训练组数值范围。
支持推、拉、腿腹和休息记录，按日期范围查询，也能查上次同类型训练的各组重量及单日各部位正式组训练量。
请求示例与校验规则见[训练记录接口](backend/README.md#训练记录)。

## M2.3 批次上传与明细整窗替换

`POST /api/v1/sync/batches` 沿用 M2.1 的请求和响应结构，Flyway V3 为心率样本增加软删除时间。
每批在一个事务中处理，校验或写库失败时整批回滚，包括批次记录和已更新的版本。
下文约定的跳过属于正常结果，同批其他有效范围仍可应用。

| 表 | 唯一键 | 用途 |
| --- | --- | --- |
| `sync_batch` | 全局 `batch_id` | 归属用户、请求摘要、批次状态、结果计数、各范围的结果和创建时间 |
| `sync_window` | `user_id, date, metric, source` | 各范围的服务端版本、已覆盖的时间上界和更新时间 |
| `health_daily_metric` | `user_id, date, metric_type, source` | 每日汇总值和单位 |
| `sleep_session` | `user_id, source, record_key` | 整段睡眠的起止时间与可空的分期时长 |
| `heart_rate_sample` | `user_id, source, sample_at` | 带时间的心率样本，保留夜间明细 |

五张表均通过 `user_id` 引用 `sys_user.id`。日指标、睡眠和心率样本均有 `deleted_at`，
正常查询只取 `deleted_at IS NULL`。软删除保留唯一键，恢复时更新原行。

### 请求

使用 `Content-Type: application/json` 和 `Authorization: Bearer <accessToken>`。
身份只取已验签 JWT 的 `sub`，请求体各层均不允许 `userId`。以下是一个单日批次。

```json
{
  "batchId": "45c8f255-c96a-41c7-84a8-f927fbc81be4",
  "source": "example.watch",
  "deviceId": "device-01",
  "windowStart": "2026-01-02T00:00:00+08:00",
  "windowEnd": "2026-01-03T00:00:00+08:00",
  "timezone": "Asia/Shanghai",
  "readAt": "2026-01-03T08:30:00+08:00",
  "schemaVersion": 1,
  "scopes": [
    {
      "date": "2026-01-02",
      "metric": "steps",
      "readStatus": "SUCCESS",
      "baseRevision": 2,
      "dataUntil": "2026-01-03T00:00:00+08:00",
      "records": [{"value": 6350, "unit": "count"}]
    },
    {
      "date": "2026-01-02",
      "metric": "sleep_session",
      "readStatus": "SUCCESS",
      "baseRevision": 0,
      "dataUntil": "2026-01-03T00:00:00+08:00",
      "records": [{
        "recordKey": "sleep-001",
        "startAt": "2026-01-01T23:15:00+08:00",
        "endAt": "2026-01-02T06:45:00+08:00",
        "awakeSeconds": 600,
        "lightSeconds": null,
        "deepSeconds": 4200,
        "remSeconds": null
      }]
    },
    {
      "date": "2026-01-02",
      "metric": "heart_rate_sample",
      "readStatus": "SUCCESS",
      "baseRevision": 0,
      "dataUntil": "2026-01-03T00:00:00+08:00",
      "records": [{"sampleAt": "2026-01-02T01:05:00+08:00", "bpm": 62}]
    },
    {
      "date": "2026-01-02",
      "metric": "distance",
      "readStatus": "NO_PERMISSION",
      "baseRevision": 0,
      "dataUntil": null,
      "records": []
    }
  ]
}
```

- 顶层字段和每个 scope 的六个字段均必填。`schemaVersion` 为整数 1，独立于 Flyway 版本。
  `batchId` 是客户端生成的 UUID。`source` 是稳定的数据来源标识，每批一个来源。
  `deviceId` 标识上传设备，两者均为非空字符串，设备不参与数据唯一键或身份判断。
- `timezone` 固定为 `Asia/Shanghai`。`date` 是该时区的自然日，格式为 `YYYY-MM-DD`。
  时间戳用带偏移量或 Z 的 ISO 8601 格式，精度最多微秒。窗口为左闭右开
  `[windowStart, windowEnd)`，起点必须早于终点。`readAt` 仅记录客户端读取时间。
- `scopes` 为非空数组，批内每个 `date × metric` 只能出现一次，未提交的范围保持不变。
  每个 scope 覆盖自然日与批次窗口的非空交集。`dataUntil` 是已读到的排他上界，
  有值时须晚于交集起点且不超过交集终点。它可以早于 `windowEnd`，也不等于最后一条样本的时间。
- `baseRevision` 为非负整数，首次为 0，此后使用服务端上次返回的 `revision`。
  版本只在同一用户、日期、指标和来源内比较，不能用 `readAt` 覆盖较新的版本。

### records 结构

日指标只接受以下六种 `metric`，成功时每个范围恰好一条记录，包含 `value` 和 `unit`。
值为非负有限数，步数必须为整数。日指标的统计区间为 `[当天零点, dataUntil)`。

| metric | 含义 | unit |
| --- | --- | --- |
| `steps` | 步数 | `count` |
| `distance` | 距离 | `m` |
| `active_kcal` | 活动消耗 | `kcal` |
| `total_kcal` | 总消耗 | `kcal` |
| `hr_avg` | 平均心率 | `bpm` |
| `hr_max` | 最高心率 | `bpm` |

以下两个 `metric` 表示明细范围。客户端应上传窗口内的完整集合，只有增量或读取不完整时应标记 `PARTIAL`。

- `sleep_session` 以非空 `recordKey` 区分记录，`startAt < endAt`。
  按 `endAt` 所在本地日期归属，跨午夜保留完整起止时间。`awakeSeconds`、`lightSeconds`、
  `deepSeconds`、`remSeconds` 为可选非负整数秒。缺省或 `null` 表示未知，不能用 0 代替。
- `heart_rate_sample` 每条包含 `sampleAt` 和正整数 `bpm`，按 `sampleAt` 所在本地日期归属。
  等价偏移量表示的同一时刻只允许一条样本。

睡眠的 `endAt` 和心率的 `sampleAt` 必须落在对应范围起点（含）与 `dataUntil`（不含）之间。
同一范围内的记录键不得重复。

| readStatus | records 和 dataUntil | 约定 |
| --- | --- | --- |
| `SUCCESS` | 上界必填，日指标恰好一条，明细允许空数组 | 版本匹配后写入，非空明细做差集，空明细按 `EMPTY` 保护 |
| `EMPTY` | 空数组，上界必填 | 已读取但无记录，保留原数据，连续空读也不自动删除 |
| `NO_PERMISSION` | 空数组，`null` | 权限不足，保留原数据 |
| `READ_FAILED` | 空数组，`null` | 读取失败，保留原数据 |
| `PARTIAL` | 已读记录数组或 `[]`，上界为已确认的读取边界或 `null` | 读取不完整，跳过该范围，待完整重读 |

未提供可靠上界时 `PARTIAL` 只传空数组。非 `SUCCESS` 范围不写入、不删除、不推进版本和覆盖时间。
明细 `SUCCESS` 配合 `records: []` 同样受保护，`scopeResults` 返回 `status: SKIPPED`、`code: EMPTY`。

### 明细整窗替换

只有版本匹配的非空 `SUCCESS` 明细才会替换。范围限定为 JWT 用户、同一来源和指定的上海自然日，
从当天零点与 `windowStart` 中较晚者开始（含），到 `dataUntil` 为止（不含）。未读时段和未提交的范围不做差集。

- 睡眠按 `endAt` 归属窗口，以 `recordKey` 比对。心率按 `sampleAt` 的实际时刻比对，等价偏移量视为同一键。
- 先写入或恢复本批已接收的记录，再将窗口内仍有效、但本次缺失的明细置为软删除。已删除的记录不会重复计数。
- 日指标只按唯一键写入或恢复。版本冲突的范围不执行写入和差集删除。

例如，同一天已有夜间睡眠和午睡，完整重读只上传夜间睡眠时，午睡被软删除，`deleted` 增加 1。
随后完整重读再次上传两条睡眠，午睡恢复，计入 `updated`。

### 响应

以下响应假设原有步数被修正，睡眠和心率样本为新增记录。

```json
{
  "status": "PARTIAL",
  "duplicate": false,
  "inserted": 2,
  "updated": 1,
  "deleted": 0,
  "skipped": 0,
  "scopeResults": [
    {"date": "2026-01-02", "metric": "steps", "status": "APPLIED", "revision": 3, "dataUntil": "2026-01-03T00:00:00+08:00"},
    {"date": "2026-01-02", "metric": "sleep_session", "status": "APPLIED", "revision": 1, "dataUntil": "2026-01-03T00:00:00+08:00"},
    {"date": "2026-01-02", "metric": "heart_rate_sample", "status": "APPLIED", "revision": 1, "dataUntil": "2026-01-03T00:00:00+08:00"},
    {"date": "2026-01-02", "metric": "distance", "status": "SKIPPED", "code": "NO_PERMISSION", "revision": 0, "dataUntil": null}
  ],
  "serverTime": "2026-01-03T00:30:01Z"
}
```

- 已完成批次返回 HTTP 200。全部范围应用为 `SUCCESS`，部分应用为 `PARTIAL`，全部跳过为 `FAILED`。
  `PROCESSING` 仅用于数据库内部。`serverTime` 为本次响应的服务端时间。
- 四个计数均按记录统计。新增、更新（含恢复）、软删除、跳过的记录分别计数。
  空数组不增加 `skipped`，被跳过的范围仍返回结果。`deleted` 是本批新软删除的明细条数。
- `scopeResults` 与请求范围一一对应。每个 `APPLIED` 范围将版本加一。
  `SKIPPED` 的 `code` 为对应的读取状态或 `REVISION_CONFLICT`。版本不匹配时不写该范围，
  客户端按返回的服务端版本重新读取并用新批次提交。结果中的 `dataUntil` 为服务端已接收的上界。
- 网络重试复用原 `batchId` 和原 UTF-8 JSON 请求体字节，服务端计算 SHA-256 小写十六进制摘要。
  同一用户、同一批次且摘要一致时，返回原计数和原范围结果，`duplicate` 为 `true`，不重复写入。
  摘要不符或批次属于其他用户时统一返回 HTTP 409 和 `{"code":"BATCH_ID_CONFLICT"}`，不返回原结果。
  缺失或无效 JWT 返回 401，字段或窗口非法、`schemaVersion` 不支持时返回 400。
  写库失败返回 HTTP 500 和 `{"code":"BATCH_WRITE_FAILED"}`，可以用原批次原请求体重试。

## 在 Ubuntu 虚拟机上更新后端

以下命令在 Ubuntu 虚拟机的 Bash 中执行。使用 Docker Engine 和
Compose v2，虚拟机需能访问 GitHub、Docker Hub 和 Maven Central。
JDK 21 和 Maven 在构建容器内运行，无需在虚拟机安装。

已有部署保留原目录、`.env` 和 PostgreSQL 卷。执行第 2 步的更新命令后，
直接运行 `docker compose up -d --build`，按第 4 步检查健康状态。Flyway 自动升级到 V9。
后端[集成测试](backend/README.md#本地集成测试)使用独立临时数据库，不会改动虚拟机中的健康数据。

### 1. 检查环境和端口

启动前确认 8080 和 5432 端口未被占用。

```bash
docker version
docker compose version
git --version
openssl version
curl --version
ss -lnt | grep -E ':(8080|5432)[[:space:]]' || true
```

最后一行应无输出。后端发布 8080，PostgreSQL 发布 5432，均绑定虚拟机的全部接口。
仅在受信任的 NAT 网络使用，不要把这两个端口转发到公网。

### 2. 获取代码

首次克隆可直接使用公开仓库。若虚拟机使用 SSH 密钥，可将 HTTPS 地址换成
`git@github.com:shibo-zhao-spirit/Health-app.git`。不要将凭据写入仓库地址。

```bash
cd "$HOME"
git clone https://github.com/shibo-zhao-spirit/Health-app.git health-app
cd "$HOME/health-app"
git log -1 --oneline
```

已有工作副本时只执行下面这组命令。

```bash
cd "$HOME/health-app"
git pull --ff-only origin main
git log -1 --oneline
```

### 3. 配置虚拟机本地密钥

在仓库根目录执行。首次启动时自动填入两份独立的随机值。已有 `.env` 会保留。
如需手工填写，可复制 `.env.example` 为 `.env`，将两次 `openssl rand -hex 32`
的输出分别填到 `DB_PASSWORD=` 和 `JWT_SECRET=` 后，每个值单独一行。

```bash
unset DB_PASSWORD JWT_SECRET
if [ ! -e .env ]; then
  (
    set -e
    umask 077
    db_password=$(openssl rand -hex 32)
    jwt_secret=$(openssl rand -hex 32)
    sed -e "s/^DB_PASSWORD=.*/DB_PASSWORD=$db_password/" \
        -e "s/^JWT_SECRET=.*/JWT_SECRET=$jwt_secret/" .env.example > .env
  )
fi
chmod 600 .env
docker compose config -q
```

校验成功时没有输出。不要分享展开后的 Compose 配置。数据库密码用于初始化持久卷，
已有数据时更改 `.env` 不会同步修改数据库角色密码。后端要求 `JWT_SECRET` 为 64 位十六进制字符串。

### 4. 构建、启动并等待健康检查

仅在空库首次启动时，用以下命令输入自用账号密码并启动。输入不会回显，密码请自行妥善保存。
密码不能为空或全空白，UTF-8 编码最多 72 字节。不要使用数据库密码或 JWT 密钥。
应用仅将 BCrypt 哈希写入 `sys_user`。若首次未提供有效密码，迁移记录会保留，补填密码后重试即可。

```bash
(
  set -e
  IFS= read -r -s -p '请设置 owner 的初始密码: ' INITIAL_USER_PASSWORD
  echo
  export INITIAL_USER_PASSWORD
  docker compose config -q
  docker compose up -d --build
)
```

后续更新直接执行 `docker compose up -d --build`，无需再提供初始密码。
已有账号时更改该变量不会重置密码。临时输入的密码仍在首次创建的后端容器环境中，
请在第 5 步完成复验并重建后端容器。

```bash
for i in {1..36}; do
  states=$(docker compose ps -q postgres backend | xargs -r docker inspect -f '{{.State.Health.Status}}')
  [ "$(echo "$states" | grep -cx healthy)" = 2 ] && break
  sleep 5
done
docker compose ps
curl -fsS -i --max-time 10 http://127.0.0.1:8080/actuator/health
echo
```

首次构建需要下载镜像和 Maven 依赖。后续拉取新代码同样使用 `--build`。
后端使用 `prod` 配置，在容器内监听 `0.0.0.0:8080`，通过 `postgres:5432`
连接数据库。PostgreSQL 就绪后才启动后端。

两个容器均应显示 `healthy`，HTTP 状态为 200，响应体为 `{"status":"UP"}`。

### 5. 核对迁移和初始化结果

在同一个 Bash 会话中执行。查询只输出账号信息与检查结果，不显示密码哈希。

```bash
check_schema() {
  docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U health_app -d health_app <<'SQL'
SHOW server_version;
SELECT version, success FROM flyway_schema_history ORDER BY installed_rank;
SELECT body_part, count(*) FROM exercise GROUP BY body_part ORDER BY body_part;
SELECT table_name, column_name, data_type, is_nullable FROM information_schema.columns
WHERE table_schema = 'public' AND table_name IN ('sleep_session', 'heart_rate_sample')
  AND column_name = 'deleted_at';
SELECT id, username, timezone, created_at, updated_at,
       password_hash LIKE '$2%' AND length(password_hash) = 60 AS bcrypt_format
FROM sys_user;
SELECT count(*) AS tokens FROM refresh_token;
SELECT conrelid::regclass AS table_name, pg_get_constraintdef(oid) AS definition
FROM pg_constraint
WHERE conrelid IN ('sys_user'::regclass, 'refresh_token'::regclass,
                   'sync_batch'::regclass, 'sync_window'::regclass, 'health_daily_metric'::regclass,
                   'sleep_session'::regclass, 'heart_rate_sample'::regclass,
                   'exercise'::regclass, 'training_session'::regclass, 'training_set'::regclass,
                   'daily_checkin'::regclass, 'readiness_snapshot'::regclass)
ORDER BY 1, 2;
SQL
}
check_schema
```

预期 PostgreSQL 为 16.x，版本 1 至 9 各有一条成功记录。预置动作含 `push` 8 个、`pull` 6 个、
`legs` 7 个和 `abs` 6 个。两张同步明细表均有可空的 `deleted_at`。
五张同步表的主键与上方表格一致。
首次初始化仅有一名用户 `owner`，时区为
`Asia/Shanghai`，`bcrypt_format` 为 `t`。首次登录前令牌数为 0。两表各有主键，
`username` 和 `token_hash` 分别唯一，`user_id` 引用 `sys_user(id)`。

首次验收后确保 `.env` 中的 `INITIAL_USER_PASSWORD` 留空或不存在。重建后端，
复用同一个数据库，确认健康检查恢复、迁移记录和账号时间戳不变。

```bash
unset INITIAL_USER_PASSWORD
docker compose up -d --no-deps --force-recreate backend
curl --retry 24 --retry-delay 3 --retry-connrefused --max-time 10 -fsS http://127.0.0.1:8080/actuator/health
echo
check_schema
```

### 6. 验收登录、轮换和登出

在虚拟机交互式终端运行，使用 Python 3 标准库。输入 M1.2 设置的 `owner` 密码。
命令只显示路径和状态码。验收成功会留下两条已吊销的令牌记录。

```bash
python3 - <<'PY'
import getpass, json, secrets, urllib.error, urllib.request

def post(action, data, expected, access=None):
    headers = {"Content-Type": "application/json"}
    if access:
        headers["Authorization"] = "Bearer " + access
    req = urllib.request.Request("http://127.0.0.1:8080/api/v1/auth/" + action,
                                 json.dumps(data).encode(), headers)
    try:
        result = urllib.request.urlopen(req, timeout=10)
    except urllib.error.HTTPError as error:
        result = error
    with result:
        print(action, result.status)
        if result.status != expected:
            raise SystemExit(f"验收失败，预期 {expected}")
        return json.loads(result.read() or b"{}")

password = getpass.getpass("owner 密码: ")
wrong = post("login", {"username": "owner", "password": secrets.token_hex(16)}, 401)
unknown = post("login", {"username": secrets.token_hex(16), "password": "invalid"}, 401)
if wrong != unknown:
    raise SystemExit("两种登录失败响应不同")
first = post("login", {"username": "owner", "password": password}, 200)
old = {"refreshToken": first["refreshToken"]}
second = post("refresh", old, 200)
post("refresh", old, 401)
current = {"refreshToken": second["refreshToken"]}
post("logout", current, 401)
post("logout", current, 204, second["accessToken"])
post("refresh", current, 401)
print("M1.3 验收通过")
PY
```

同一用户名连续失败 5 次后锁定 15 分钟，返回 423 和 `LOGIN_LOCKED`。同一 IP 在滚动 60 秒内最多登录 10 次。若多次运行遇到 429，等待 60 秒后重试。
令牌期限、身份校验和过期测试见[后端说明](backend/README.md)。

### 7. 排查启动问题

若服务未就绪，在虚拟机查看最近的日志。

```bash
docker compose ps -a
docker compose logs --tail=100 postgres backend
```

### 8. 停止服务

执行以下命令释放端口并保留数据库卷。

```bash
docker compose down
```
