# 健康管理后端 · M1.2

正式验收请按[虚拟机 Docker Compose 步骤](../README.md)执行。以下是可选的 Windows 开发检查，
使用 JDK 21 和 Maven 3.9。PowerShell 命令均从项目根目录执行。

## 本地集成测试

```powershell
mvn -f backend/pom.xml clean verify
```

测试通过 Zonky 在本机随机端口启动临时 PostgreSQL 16.16，分别以 `dev` 和 `prod` 启动应用并请求
`/actuator/health`。覆盖 Flyway 首次及重复迁移、账号初始化、BCrypt 校验、唯一约束和外键。
缺少有效初始密码的测试预期会出现启动失败日志。结束后自动关闭应用和临时数据库。
首次运行需要从 Maven Central 下载依赖，无需安装 Docker 或预建数据库。

预期结果为 `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0` 和 `BUILD SUCCESS`。

## 连接已有 PostgreSQL

准备一个可连接的数据库和登录角色。默认的 `dev` 配置使用本机 5432 端口，库名和用户名均为
`health_app`。启动会运行 PostgreSQL 迁移，请使用专用数据库。首次启动时输入数据库密码和
自用账号的独立密码。已建立账号后无需再设置 `INITIAL_USER_PASSWORD`。

```powershell
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:DB_URL = "jdbc:postgresql://127.0.0.1:5432/health_app"
$env:DB_USERNAME = "health_app"
$env:DB_PASSWORD = (Get-Credential -UserName $env:DB_USERNAME -Message "请输入 PostgreSQL 密码").GetNetworkCredential().Password
try {
    $env:INITIAL_USER_PASSWORD = (Get-Credential -UserName owner -Message "请设置自用账号初始密码").GetNetworkCredential().Password
    & "$env:JAVA_HOME\bin\java.exe" -jar backend/target/health-backend-0.0.1-SNAPSHOT.jar
} finally {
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
