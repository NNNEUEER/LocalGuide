# TravelMind

项目使用 Maven 和 Spring Boot。源码位于 `src/main/java`，数据库脚本、
MyBatis 映射和 Redis Lua 脚本位于 `src/main/resources`。JMeter 压测配置位于
`jmeter/`。

[HTTP 接口文档](docs/api/README.md)包含路由、鉴权和请求响应说明。

## 编译

```powershell
mvn clean compile
```

根项目的业务后端使用 Java 21 和 Spring Boot 3.5.16。编译无需连接 MySQL 或 Redis。

## 本地配置

启动业务服务前，配置下表中的环境变量。也可以从仓库根目录启动，将本机配置写入 `config/application.yaml`。Git 会忽略该文件。

| 环境变量 | 用途 |
| --- | --- |
| `SPRING_DATASOURCE_PASSWORD` | MySQL 密码，必填。默认连接本机的 `hmdp2`，用户名为 `root`。 |
| `SPRING_DATA_REDIS_PASSWORD` | Redis 密码，必填。Spring Data Redis 与 Redisson 共用。 |
| `SPRING_DATA_REDIS_HOST` | Redis 主机，默认 `localhost`。 |
| `SPRING_DATA_REDIS_PORT` | Redis 端口，默认 `6379`。 |
| `SPRING_RABBITMQ_PASSWORD` | RabbitMQ 应用用户密码。默认使用 `hmdp` 连接 `127.0.0.1:5672` 的 `/` 虚拟主机。 |
| `TRAVELMIND_IMAGE_DIR` | 上传图片的根目录，默认 `frontend/imgs`。使用其他 Nginx 站点目录时，设置为该站点的 `imgs` 绝对路径。 |

本机配置使用 `spring.data.redis`。已有的 `spring.redis` 主机、端口和密码配置，以及 `SPRING_REDIS_*` 环境变量可作为回退。`jmeter/prepare_users.py` 仍直接读取 `SPRING_REDIS_*`。

## 本地启动

以下命令在仓库根目录的 PowerShell 7 中执行，使用 Java 21、Maven、MySQL 8、Redis 6.2+、RabbitMQ 和 Nginx。命令示例假定相关客户端已加入 `PATH`。

### 1. 初始化 MySQL、Redis 和 RabbitMQ

在空白的本地 `hmdp2` 数据库中导入演示数据。脚本包含 `DROP TABLE`，已有数据的库应另行准备。

```powershell
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS hmdp2 CHARACTER SET utf8mb4;"
mysql -u root -p --default-character-set=utf8mb4 -e "SOURCE src/main/resources/db/hmdp.sql"
```

脚本包含虚构用户和博客。演示用户用于页面展示，登录联调使用自己控制的测试手机号。登录令牌由应用生成并保存在 Redis 中。

启动带密码的 Redis。业务服务和 Agent 使用同一 Redis 实例和逻辑库，默认连接本机的 0 号库。

在 RabbitMQ 创建应用用户 `hmdp`，给它授予 `/` 虚拟主机内的 `configure`、`write`、`read` 权限，三项可使用 `^hmdp\.seckill\.order\.(exchange|queue)$`。业务服务会声明持久化 Direct 交换机 `hmdp.seckill.order.exchange` 和队列 `hmdp.seckill.order.queue`，用 `hmdp.seckill.order` 绑定。

### 2. 启动业务服务

在第一个终端设置本机凭据并启动。已配置本地 `config/application.yaml` 时，可直接执行 Maven 命令。

```powershell
$env:SPRING_DATASOURCE_PASSWORD = Read-Host 'MySQL password' -MaskInput
$env:SPRING_DATA_REDIS_PASSWORD = Read-Host 'Redis password' -MaskInput
$env:SPRING_RABBITMQ_PASSWORD = Read-Host 'RabbitMQ hmdp password' -MaskInput
mvn spring-boot:run
```

默认端口是 `8081`。可请求 `http://127.0.0.1:8081/shop-type/list` 验证业务服务和示例数据。

### 3. 启动 Agent 服务

在第二个终端配置与业务服务相同的 Redis，以及自己的 OpenAI 兼容模型服务和密钥。

```powershell
$env:SPRING_DATA_REDIS_PASSWORD = Read-Host 'Redis password' -MaskInput
$env:AGENT_MODEL_PROVIDER = 'openai-compatible'
$env:AGENT_MODEL_BASE_URL = Read-Host 'Model API base URL'
$env:AGENT_MODEL_API_KEY = Read-Host 'Model API key' -MaskInput
$env:AGENT_MODEL_NAME = Read-Host 'Model name'
mvn -f agent-service/pom.xml spring-boot:run
```

默认端口是 `8001`。可请求 `http://127.0.0.1:8001/healthz` 验证 Agent 与 Redis 连通。

### 4. 启动 Nginx

在第三个终端使用仓库的 [Nginx 示例配置](deploy/nginx.conf)。它从 `frontend/` 提供页面，将 `/api/` 转发到业务服务，将 `/agent/` 转发到 Agent 并关闭 SSE 缓冲。

```powershell
New-Item -ItemType Directory -Force -Path logs, temp | Out-Null
$travelMindPrefix = (Get-Location).Path.Replace('\', '/') + '/'
nginx -p "$travelMindPrefix" -c deploy/nginx.conf -t
nginx -p "$travelMindPrefix" -c deploy/nginx.conf
```

打开 `http://localhost:8082/`。可用 `/api/shop-type/list` 和 `/agent/healthz` 分别核对两个代理，从页面底栏进入「智能助手」。需要停止这组 Nginx 进程时，运行 `nginx -p "$travelMindPrefix" -c deploy/nginx.conf -s quit`。

`frontend/imgs/blogs/` 存放本机上传图片，由 Git 忽略。演示博客引用随仓库提供的静态图标。

## 测试和迁移

`mvn test` 包含集成测试。它们会读取门店种子数据，并向 Redis 写入缓存、GEO 索引和 ID 计数。运行前将连接指向独立的测试 MySQL、Redis 和 RabbitMQ。

已有 Redis Stream 部署切换前，先停止旧版接单并让旧消费者处理完 `stream.orders`。用 `XINFO GROUPS stream.orders` 检查 `g1` 的 `pending` 和 `lag` 均为 0，再切换进程。

## Agent 可选配置

Agent 的业务查询工具通过 `AGENT_BUSINESS_BASE_URL` 指定业务服务，默认 `http://127.0.0.1:8081`。可用 `AGENT_BUSINESS_CONNECT_TIMEOUT`、`AGENT_BUSINESS_READ_TIMEOUT` 覆盖默认的 `2s` 超时。每轮工具实例由 `BusinessToolsFactory` 创建。

在 Agent 的启动环境设置高德 Web 服务 Key `AMAP_MAPS_API_KEY` 即可启用地图工具，已有的 `AGENT_MAP_API_KEY` 也可使用。Agent 通过 Streamable HTTP MCP 查询地理编码、逆地理编码、步行与公交路线。路线坐标使用 GCJ-02，工具按沈阳场景配置。 [高德 MCP 接入文档](https://lbs.amap.com/api/mcp-server/gettingstarted)
