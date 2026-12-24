# 健康管理 App

## M1.3 · 在 Ubuntu 虚拟机上验收

以下命令在 Ubuntu 虚拟机的 Bash 中执行。使用 Docker Engine 和
Compose v2，虚拟机需能访问 GitHub、Docker Hub 和 Maven Central。
JDK 21 和 Maven 在构建容器内运行，无需在虚拟机安装。

已完成 M1.2 的用户保留原目录、`.env` 和 PostgreSQL 卷。执行第 2 步的更新命令后，
直接运行 `docker compose up -d --build`，按第 4 步检查健康状态，再执行第 6 步。
本次沿用原有两张业务表，不新增迁移。程序只在用户表为空时创建自用账号 `owner`，不开放注册。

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
SELECT id, username, timezone, created_at, updated_at,
       password_hash LIKE '$2%' AND length(password_hash) = 60 AS bcrypt_format
FROM sys_user;
SELECT count(*) AS tokens FROM refresh_token;
SELECT conrelid::regclass AS table_name, pg_get_constraintdef(oid) AS definition
FROM pg_constraint
WHERE conrelid IN ('sys_user'::regclass, 'refresh_token'::regclass)
ORDER BY 1, 2;
SQL
}
check_schema
```

预期 PostgreSQL 为 16.x，版本 1 只有一条成功记录。仅有一名用户 `owner`，时区为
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

同一 IP 在滚动 60 秒内最多登录 10 次。若多次运行遇到 429，等待 60 秒后重试。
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
