# 健康管理后端 · M1.1

正式验收请按[虚拟机 Docker Compose 步骤](../README.md)执行。以下是可选的 Windows 开发检查，
使用 JDK 21 和 Maven 3.9。PowerShell 命令均从项目根目录执行。

## 本地集成测试

```powershell
mvn -f backend/pom.xml clean verify
```

测试通过 Zonky 在本机随机端口启动临时 PostgreSQL，分别以 `dev` 和 `prod` 启动应用并请求
`/actuator/health`。测试会核对数据库端口、会话时区、空库状态和响应内容。结束后自动关闭应用和临时数据库。
首次运行需要从 Maven Central 下载依赖，无需安装 Docker 或预建数据库。

预期结果为 `Tests run: 2, Failures: 0, Errors: 0, Skipped: 0` 和 `BUILD SUCCESS`。

## 连接已有 PostgreSQL

准备一个可连接的数据库和登录角色。默认的 `dev` 配置使用本机 5432 端口，库名和用户名均为
`health_app`。需要连接其他实例时，替换下方的地址和用户名。密码在当前终端交互输入。

```powershell
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:DB_URL = "jdbc:postgresql://127.0.0.1:5432/health_app"
$env:DB_USERNAME = "health_app"
$env:DB_PASSWORD = (Get-Credential -UserName $env:DB_USERNAME -Message "请输入 PostgreSQL 密码").GetNetworkCredential().Password
try {
    & "$env:JAVA_HOME\bin\java.exe" -jar backend/target/health-backend-0.0.1-SNAPSHOT.jar
} finally {
    Remove-Item Env:DB_PASSWORD -ErrorAction SilentlyContinue
}
```

应用默认仅监听本机。另开一个终端检查服务和数据库连接。

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health | ConvertTo-Json -Depth 5
```

- `dev` 应返回 HTTP 200，`status` 和 `components.db.status` 均为 `UP`。
- `prod` 需要显式设置 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`，健康检查仅返回总体状态。
- 启动时执行 `SELECT 1`，无法连接数据库时进程以非零状态退出。按 Ctrl+C 停止正常运行的服务。

数据库会话和 Jackson 时区均为 `Asia/Shanghai`。本阶段禁用 Flyway 迁移和 SQL 初始化，不创建任何表。
