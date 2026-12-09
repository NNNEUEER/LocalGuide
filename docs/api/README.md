# TravelMind HTTP API

默认直连地址为 `http://localhost:8081`。下列路径以 hmdp 的 Spring MVC 映射为准。浏览器经本地 Nginx 调用 hmdp 时使用 `/api` 前缀。业务接口以提交 `9d2b6ab` 为基线，Agent 会话及鉴权按 2026-11-27 工作树更新。

- [接口明细和字段字典](endpoints.md)
- [鉴权、缓存与异步业务规则](business-rules.md)
- [OpenAPI 3.0.3 契约](openapi.yaml)

## 路由概览

| 模块 | 路径前缀 | GET | POST | PUT | DELETE | 合计 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 用户与签到 | `/user` | 4 | 4 | 0 | 0 | 8 |
| Agent 会话 | `/assistant` | 1 | 0 | 0 | 1 | 2 |
| 商铺 | `/shop` | 3 | 1 | 1 | 0 | 5 |
| 商铺分类 | `/shop-type` | 1 | 0 | 0 | 0 | 1 |
| 笔记 | `/blog` | 6 | 1 | 1 | 0 | 8 |
| 关注 | `/follow` | 2 | 0 | 1 | 0 | 3 |
| 优惠券 | `/voucher` | 1 | 2 | 0 | 0 | 3 |
| 秒杀订单 | `/voucher-order` | 0 | 1 | 0 | 0 | 1 |
| 文件 | `/upload` | 1 | 1 | 0 | 0 | 2 |
| 笔记评论 | `/blog-comments` | 0 | 0 | 0 | 0 | 0 |
| **总计** | | **19** | **10** | **3** | **1** | **33** |

统计范围为 hmdp Controller 的显式业务映射。GET 可能有 Spring MVC 隐式 HEAD 支持，OPTIONS 和框架错误端点由运行配置决定。文件删除注册为 GET。查询参数 `/blog/of/user?id=...` 和动态路径 `/blog/{id}` 独立，固定路径如 `/user/me`、`/blog/hot` 优先于对应的动态路由。动态 ID 由 Long 绑定。

## 鉴权

从 `POST /user/login` 的 `data` 取得不透明 Token，后续发送 `authorization: <token>`，直接传原值。浏览器 Session 不是该拦截器识别用户的根据。

`RefreshTokenInterceptor` 优先执行，从 Redis `login:token:{token}` 读取 Hash，构造 `UserDTO` 并放入 `UserHolder` 的 ThreadLocal，同时更新有效期。随后 `LoginInterceptor` 检查 ThreadLocal。放行规则为：

- `/user/code`、`/user/login`、`/blog/hot`
- `/shop/**`、`/shop-type/**`、`/voucher/**`，覆盖这些前缀下的写操作
- `/assistant/**`、`/voucher-order/**`、`/upload/**` 和其余注册接口都经过登录检查

公开请求主动携带有效业务 Token 也会刷新 TTL。登录时为 30 分钟，刷新后为 36,000 分钟（25 天）。`RefreshTokenInterceptor.afterCompletion()` 负责清理 ThreadLocal，公开路径也经过该拦截器。业务登录和注销见 [身份与签到](business-rules.md#身份与签到)。

- `GET /assistant/session` 使用业务 `authorization`。可选的 `X-Agent-Token` 用于复用同一账号已有凭证并续期。签发的 Agent Token 在 Redis 中关联用户和会话，TTL 为 7 天。
- `DELETE /assistant/session` 同时要求业务 `authorization` 和 `X-Agent-Token`。缺凭证返回 `401`，跨账号吊销返回 `403`。本人吊销以及对已过期或已吊销的 Token 重试都返回 `200`。最近会话指针保留。 [Agent 会话接口明细](endpoints.md#agent-会话)

来源 [MvcConfig](../../src/main/java/com/travelmind/config/MvcConfig.java) · [RefreshTokenInterceptor](../../src/main/java/com/travelmind/utils/RefreshTokenInterceptor.java) · [LoginInterceptor](../../src/main/java/com/travelmind/utils/LoginInterceptor.java) · [UserHolder](../../src/main/java/com/travelmind/utils/UserHolder.java)。

## 响应和状态码

| 字段 | 类型 | 序列化与含义 |
| --- | --- | --- |
| `success` | boolean | 业务处理结果 |
| `errorMsg` | string | 业务失败原因，成功时省略 |
| `data` | 任意 JSON | 字段形状见接口明细，null 时省略 |
| `total` | int64 | `Result` 定义的可选列表总数。当前路由均未使用带 `total` 的工厂方法 |

```json
{"success":true,"data":{"id":7,"nickName":"示例用户"}}
```

```json
{"success":false,"errorMsg":"库存不足"}
```

| HTTP | 客户端如何解释 | 证据 |
| --- | --- | --- |
| 200 | 解析 `success`。正常业务失败和 Advice 捕获的 RuntimeException 均可能返回 200。后者记录异常并返回 `{"success":false,"errorMsg":"服务器异常"}`。 | 运行验证通过（MVC） |
| 401 | 业务登录校验失败，或吊销时缺少 `X-Agent-Token`。响应体为空。 | 运行验证通过（MVC） |
| 400 | 已验证缺少必填 Query 参数或 multipart 文件 part。框架生成的正文不保证符合 `Result`。 | 运行验证通过（MVC） |
| 415 | 已验证 JSON 接口拒绝 `text/plain` 请求体。 | 运行验证通过（MVC） |
| 403 | 当前用户尝试吊销属于其他账号的 Agent Token，响应体为空。 | 运行验证通过（MVC） |
| 404 / 405 / 406 / 其他 | 路由未命中、方法或协商失败等由框架和部署配置处理。拦截器、错误转发和代理可能影响外部状态与正文。 | 部署行为待确认 |

错误类型不一定能从 HTTP 码推断。此次隔离验证中，不可解析的 Long 路径值及损坏 JSON 均由 Advice 返回 HTTP 200 和“服务器异常”。受保护路径可能先被鉴权挡下，尚未进入参数绑定。文件大小超限、真实 Redis 故障、客户端断开等场景的外部响应待确认。

来源 [Result](../../src/main/java/com/travelmind/dto/Result.java) · [WebExceptionAdvice](../../src/main/java/com/travelmind/config/WebExceptionAdvice.java) · [application.yaml](../../src/main/resources/application.yaml)。

## 证据与维护

- **静态代码确认**覆盖 33 条 Controller 路由。既有业务接口的细节以基线源码核查为准，Agent 会话以当前 Controller、拦截器和 Service 为准。
- **运行验证通过（MVC）**对应隔离 MockMvc 检查。既有 31 条路由已在基线核对。Agent 两条路由另用实际 Controller、拦截器和会话服务配合模拟 Redis，验证 `401`、`403`、7 天 TTL、续期和会话复用。离线编译和 2 条身份清理单测通过。
- **本机手工验收**覆盖 Agent Token 签发、本人吊销、重复吊销及重新签发。旧 Token 无法复用，新 Token 使用原 `sessionId`。真实 Redis 键 TTL 尚未独立读回，其他业务的端到端结果以各接口标注为准。
- 更新时，先核对指定提交后的 Controller 映射及 `MvcConfig`，再根据实际返回路径更新接口明细和 OpenAPI。路由或映射发生改变时，比较 Controller、可注册路由和 OpenAPI 的 method/path 集合。新增运行证据需写明使用的依赖和测试覆盖范围。[接口明细](endpoints.md) · [OpenAPI](openapi.yaml)
