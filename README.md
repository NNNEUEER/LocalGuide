# LocalGuide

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

在 RabbitMQ 创建应用用户 `hmdp`，给它授予 `/` 虚拟主机内的 `configure`、`write`、`read` 权限，三项可使用 `^hmdp\.seckill\.order\.(exchange|queue|dlq)$`。已有部署若使用旧正则，启动前需将 `dlq` 纳入授权。业务服务在持久化 Direct 交换机 `hmdp.seckill.order.exchange` 上绑定主队列 `hmdp.seckill.order.queue` 和最终死信队列 `hmdp.seckill.order.dlq`。落库失败的订单经本地重试和 Redis 延迟重投后仍失败时，进入死信队列等待人工核对。[秒杀重试规则](docs/api/business-rules.md#秒杀库存与订单)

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

将 Windows 版 `nginx.exe` 放到 `deploy/nginx/`，然后双击项目根目录的 `start-nginx.cmd`。也可以在项目根目录运行同名脚本。Git 会忽略 `deploy/nginx/`。

脚本使用仓库配置，从 `frontend/` 提供页面，将 `/api/` 转发到业务服务，将 `/agent/` 转发到 Agent 并关闭 SSE 缓冲。 [Nginx 配置](deploy/nginx.conf)

打开 `http://localhost:8082/`。可用 `/api/shop-type/list` 和 `/agent/healthz` 分别核对两个代理，从页面底栏进入「智能助手」。在项目根目录运行 `.\deploy\nginx\nginx.exe -p ./ -c deploy/nginx.conf -s quit` 可停止 Nginx。

`frontend/imgs/blogs/` 存放本机上传图片，由 Git 忽略。演示博客引用随仓库提供的静态图标。

## 测试和迁移

`mvn test` 包含集成测试。它们会读取门店种子数据，并向 Redis 写入缓存、GEO 索引和 ID 计数。运行前将连接指向独立的测试 MySQL、Redis 和 RabbitMQ。

已有 Redis Stream 部署切换前，先停止旧版接单并让旧消费者处理完 `stream.orders`。用 `XINFO GROUPS stream.orders` 检查 `g1` 的 `pending` 和 `lag` 均为 0，再切换进程。

## Agent 可选配置

Agent 的业务查询工具通过 `AGENT_BUSINESS_BASE_URL` 指定业务服务，默认 `http://127.0.0.1:8081`。可用 `AGENT_BUSINESS_CONNECT_TIMEOUT`、`AGENT_BUSINESS_READ_TIMEOUT` 覆盖默认的 `2s` 超时。每轮工具实例由 `BusinessToolsFactory` 创建。

在 Agent 的启动环境设置高德 Web 服务 Key `AMAP_MAPS_API_KEY` 即可启用地图工具，已有的 `AGENT_MAP_API_KEY` 也可使用。Agent 通过 Streamable HTTP MCP 查询地理编码、逆地理编码、步行与公交路线。路线坐标使用 GCJ-02，工具按沈阳场景配置。 [高德 MCP 接入文档](https://lbs.amap.com/api/mcp-server/gettingstarted)

## LocalGuide Agent 评测数据集

`evaluation/` 是独立的 Python 模块。数据集使用 UTF-8 JSONL，每行一个 `EvaluationCase`。每个用例按顺序包含一轮或多轮 `TurnCase`，每轮可分别声明工具轨迹、最终回答和上下文预期。[示例数据集](evaluation/datasets/examples.jsonl)

在仓库根目录使用 Python 3.10 或更新版本运行以下命令。

```powershell
python -m pip install -r evaluation/requirements.txt
python -m pytest evaluation/tests
```

```python
from evaluation.dataset_loader import load_dataset

cases = load_dataset("evaluation/datasets/examples.jsonl")
```

后续 Runner 可为每个用例准备独立会话，根据 `metadata` 准备环境，然后在同一会话内顺序发送 `turns`。省略 `expected` 或设为 `null` 的轮次仍执行并记录 Trace，质量评分跳过该轮。填写 `expected` 时须提供至少一项检查，空对象会触发校验错误。

### 工具调用预期

- `required_tools` 中的工具都要调用，顺序不限。`any_of_tools` 非空时，至少调用其中一个。例如推荐店铺时可填写 `["searchShopsByName", "searchShopsByType"]`，允许按店名或分类检索。
- `tool_arguments` 中的每个工具至少有一次调用须同时匹配所列参数，允许额外参数。最终回答的城市、预算和数量等业务约束写在 `answer.constraints`。
- `context.reference` 使用 `source_turn` 和从 1 开始的 `index` 定位历史最终回答中的实体。填写 `target_tool` 和 `target_argument` 时，要求本轮调用目标工具并传入该实体的标识。仅验证回答中的指代时可省略这两个字段。
- `max_tool_calls` 限制本轮工具调用总次数，重复调用逐次计数，`0` 表示禁止调用。一条调用可以同时满足多项要求。Schema 会检查调用上限能否容纳必要调用，以及必需、候选和引用目标工具与禁用规则是否冲突。

### 上下文预期

`context.expected_state` 写出要验证的状态值，证据来自本轮最终回答或工具调用参数。可用 `context.criteria` 说明具体判据。例如预算从 100 元提高到 150 元后，恢复话题时让用户询问当前上限，要求回答明确给出 150 元。仅推荐人均 80 元的店铺无法区分这两个上限。

追问历史门店的关门时间时，可以使用历史最终回答中已有工具结果支持的营业时间，也可以重新查询。校验 `answer.must_ground_in_tool_results` 时应关联同一用例中相应轮次的工具结果。

### 单轮 SSE 采集

在仓库根目录使用已安装 `evaluation/requirements.txt` 的 Python 环境。使用登录后的 `GET /api/assistant/session` 返回的同一对 `data.agentToken` 和 `data.sessionId`，分别设置环境变量 `LOCALGUIDE_AGENT_TOKEN` 和 `LOCALGUIDE_SESSION_ID`。命令行从环境变量读取凭证。

```powershell
python -X utf8 -m evaluation.collect_turn --base-url http://127.0.0.1:8082/agent --session-id $env:LOCALGUIDE_SESSION_ID --input '帮我推荐五家沈阳烧烤店，人均不超过100元。' --trace-path temp/traces/turn_001.jsonl
```

直接访问 Java 服务时可使用默认地址 `http://127.0.0.1:8001`。`--client-message-id` 默认生成 UUID。每轮使用新的输出路径，已有 Trace 或同名结果文件时采集器会在发请求前退出。`--connect-timeout`、`--read-timeout`、`--total-timeout` 分别控制建连、一次网络读取和整轮时限，默认值依次为 5、115、125 秒。

```python
import os
from evaluation.core.collector import collect_turn

async def collect_one():
    return await collect_turn(
        base_url="http://127.0.0.1:8001",
        session_id=os.environ["LOCALGUIDE_SESSION_ID"],
        client_message_id="turn-002",
        input_text="第三家有什么优惠券？",
        agent_token=os.environ["LOCALGUIDE_AGENT_TOKEN"],
        trace_path="temp/traces/turn_002.jsonl",
    )
```

`collect_turn` 返回 `CollectionResult`。可传入 `client=httpx.AsyncClient(...)` 复用连接池，调用方负责关闭该客户端。采集器自行创建的客户端会随请求关闭。每轮只发送一次，禁用自动重定向。调用方取消时，采集器会尽量保存 `cancelled` 结果，并继续抛出 `asyncio.CancelledError`。

`POST /turns` 使用 `X-Agent-Token`、`Accept: text/event-stream` 和 `Content-Type: application/json`，请求体形如 `{"client_message_id":"turn-002","input":{"type":"text","text":"第三家有什么优惠券？"}}`。Nginx 对外路径为 `/agent/turns`。Java 从 Token 对应的会话取得 `sessionId`，从 Redis 读取 `city`、`language`、`location` 和 `zoneId`。采集器的 `session_id` 仅用于本地关联。`--metadata` 接受 JSON 对象，传入非空对象会提示当前接口使用服务端会话值，客户端无法通过本轮请求覆盖这些值。

- `turn_001.jsonl` 每行一条 `RawSSEEvent`，记录 `seq`、`event`、`elapsed_ms`、`data`、`raw_data`、`event_id`。保留 `progress`、`ai_message`、`tool_result`、终止事件和未知事件。`raw_data` 是 SSE 解码后的 data 原文，JSON 解析失败时 `data` 同样保存原文。
- `text_delta` 只参与计数和计时。`ttft_ms` 记录从发起请求到收到第一个非空字符串 `delta` 的时间，空格和换行有效。缺少此类增量时为 `null`。所有事件都占用 `seq`，因此落盘序号可能跳号。
- `turn_001.result.json` 保存用户输入原文 `user_input`、会话与客户端消息编号、Trace 路径、接收和落盘计数、TTFT、总耗时、HTTP 状态码、终止事件、采集状态和错误信息。每条事件写入后立即刷新文件，网络异常和本地错误信息写入结果。创建文件失败时以调用返回值或命令行输出为准。
- 仅 `done.status == "completed"` 判为完成。当前 Java 通过 `completeWithError` 处理执行异常，流可能提前结束。正常 EOF 缺少终止事件时为 `incomplete`，传输异常为 `connection_error`，客户端超时为 `timeout`。采集器也兼容显式 `error` 事件，将其记为 `agent_error`。

### 离线重建执行轨迹

在仓库根目录运行以下命令，解析器会读取 `turn_001.jsonl` 和同目录的 `turn_001.result.json`，新建 `turn_001.trace.json`。可通过 `--output` 指定新的输出文件。

```powershell
python -X utf8 -m evaluation.parse_trace temp/traces/turn_001.jsonl --turn-id 1
```

旧版结果缺少 `user_input` 时，解析器会指出文件和缺失字段。知道原句时可通过 `--legacy-user-input` 或 Python 的 `legacy_user_input` 传入，仅在重建时补齐缺失值。JSONL 要求每行一个完整的 `RawSSEEvent`，校验失败会报告文件路径和行号，消息字段错误还会标出事件名和 `seq`。

```python
from evaluation.core.parser import load_trace, parse_trace, save_trace
from evaluation.schemas import ConversationTrace

first = parse_trace("temp/traces/turn_001.jsonl")
second = parse_trace("temp/traces/turn_002.jsonl", turn_id=2)
conversation = ConversationTrace(
    case_id="shop-follow-up",
    session_id=first.collection_result.session_id,
    turns=[first, second],
)
output = save_trace(conversation, "temp/traces/conversation.trace.json")
restored = load_trace(output)
```

`save_trace` 和 `load_trace` 支持单轮 `TurnTrace` 和多轮 `ConversationTrace`。会话至少包含一轮，轮次从 1 连续递增，且每轮的会话编号必须一致。每轮的 `messages` 以一条 `UserMessage` 开始，后续按文件顺序将 `ai_message` 和 `tool_result` 转为 `AIMessage` 和 `ToolMessage`。读取时根据 `type` 恢复具体消息类型。原始 `seq` 可跳号，工具返回通过 `turn.tool_results_for(call_id)` 查找。

`turn.final_answer` 取最后一条 `final=true` 的模型回复文本，缺失时为 `None`。`llm_rounds`、`tool_call_count`、`tool_result_count` 分别统计模型消息、发起的工具调用和收到的工具返回。`tool_success_count` 只统计 `result.success` 为布尔值 `true` 的返回。采集中断时保留已有消息和未返回的调用，原始状态、TTFT 和耗时可从 `turn.collection_result` 读取。
