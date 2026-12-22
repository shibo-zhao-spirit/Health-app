# 健康管理 App

## M1.1 · 在 CentOS 7 虚拟机上验收

以下命令在 NAT 虚拟机 `192.168.200.128` 的 Bash 中执行。使用 Docker Engine 和
Compose v2，虚拟机需能访问 GitHub 私有仓库、Docker Hub 和 Maven Central。
JDK 21 和 Maven 在构建容器内运行，无需在虚拟机安装。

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

首次克隆使用已授权的 GitHub 账号。若虚拟机使用 SSH 密钥，可将 HTTPS 地址换成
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
已有数据时更改 `.env` 不会同步修改数据库角色密码。JWT 密钥仅注入后端，M1.1 尚未启用鉴权。

### 4. 构建、启动并等待健康检查

后端构建、运行和 PostgreSQL 16 均选用 Alpine 镜像。老内核如需要已有的
seccomp 等兼容设置，仅在虚拟机仓库根目录保留 `compose.override.yaml`。
Compose 会自动合并它，Git 已忽略该文件。仓库不提供放宽安全策略的配置。
若在镜像构建阶段报错，容器运行时的 override 不会作用于构建阶段。

```bash
docker compose config -q && docker compose up -d --build
for i in {1..36}; do
  states=$(docker compose ps -q postgres backend | xargs -r docker inspect -f '{{.State.Health.Status}}')
  [ "$(echo "$states" | grep -cx healthy)" = 2 ] && break
  sleep 5
done
docker compose ps
curl -fsS -i --max-time 10 http://127.0.0.1:8080/actuator/health
echo
docker compose exec -T postgres psql -U health_app -d health_app \
  -c 'SHOW server_version;' \
  -c "SELECT count(*) FROM pg_tables WHERE schemaname = 'public';"
```

首次构建需要下载镜像和 Maven 依赖。后续拉取新代码同样使用 `--build`。
后端使用 `prod` 配置，在容器内监听 `0.0.0.0:8080`，通过 `postgres:5432`
连接数据库。PostgreSQL 就绪后才启动后端。

验收通过应同时满足以下条件。

- `docker compose ps` 中 `postgres` 和 `backend` 均显示 `healthy`。
- HTTP 状态为 200，响应体为 `{"status":"UP"}`，包含数据库连通性判断。
- PostgreSQL 版本为 16.x，全新数据卷的 `public` 表数为 0。M1.1 暂不运行 Flyway。

需要从宿主机验证时，可访问 `http://192.168.200.128:8080/actuator/health`。

### 5. 排查启动问题

若服务未就绪，在虚拟机查看最近的日志。

```bash
docker compose ps -a
docker compose logs --tail=100 postgres backend
```

### 6. 停止服务

执行以下命令释放端口并保留数据库卷。

```bash
docker compose down
```
