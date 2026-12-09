# HTTP 接口明细

[API 总览](README.md) · [业务规则](business-rules.md) · [OpenAPI](openapi.yaml)

每节的完整 URL 为 `http://localhost:8081` 加标题路径。示例中的 ID、手机号、验证码和令牌均为占位数据。路由已在隔离 MockMvc 核对。响应示例和业务链路以源码为准，运行验收范围见 [API 总览](README.md#证据与维护)。

路径参数必填。下文未列出的 Query、Body 和自定义 Header 均无声明。JSON Body 必传，使用 `Content-Type: application/json`。要求登录时传入原始 `authorization` 头，放行路径也会解析主动传入的 Token。无 data 即响应省略该字段。HTTP 状态码与异常参见[API 总览](README.md#响应和状态码)。

## 用户与签到

### `POST /user/code` · 申请登录验证码

[UserController.sendCode](../../src/main/java/com/travelmind/controller/UserController.java#L33) · 放行 · **运行验证通过（MVC）**：缺 phone 返回 400

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `phone` | String | 是 | — | 手机号，空白或正则不匹配时业务失败 |

```http
POST /user/code?phone=13800000000 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

**失败，HTTP 200。** `手机号校验失败`（phone 为空白或不匹配手机号正则）。

```json
{"success":false,"errorMsg":"手机号校验失败"}
```

**调用链与副作用。** UserServiceImpl.sendCode 校验手机号，生成六位数字，写入 Redis 和 HttpSession，并在 DEBUG 日志输出验证码。仓库中未发现短信供应商调用。Redis 有效期 2 分钟，无业务限频，每次重发覆盖前值。

### `POST /user/login` · 验证码登录或自动注册

[UserController.login](../../src/main/java/com/travelmind/controller/UserController.java#L42) · 放行 · **运行验证通过（MVC）**：损坏 JSON 返回 200 业务失败，错误媒体类型返回 415

字段见 [LoginForm](#loginform)。业务要求 phone 和 code，password 可绑定但被忽略。

```http
POST /user/login HTTP/1.1
Host: localhost:8081
Content-Type: application/json

{"phone":"13800000000","code":"123456"}
```

**成功，HTTP 200。** data 为 String / 原始令牌。

```json
{"success":true,"data":"<token>"}
```

**失败，HTTP 200。** `手机号校验失败`（phone 缺少、为空白或不匹配正则）。`错误验证码`（Redis 无验证码或 code 不等于缓存值）。

```json
{"success":false,"errorMsg":"手机号校验失败"}
```

**调用链与副作用。** UserServiceImpl.login 比较 Redis 中该手机号的验证码，按 phone 查 tb_user，缺失时插入随机昵称用户，再在 Redis 写入用户 Hash 并单独设置 30 分钟 TTL。HttpSession 参数未用于校验，成功后不消费验证码。每次成功创建新 Token，无跨库事务或请求幂等键。

### `POST /user/logout` · 登出占位

[UserController.logout](../../src/main/java/com/travelmind/controller/UserController.java#L51) · 要求登录 · **运行验证通过（MVC）**：带模拟身份返回 200 和“功能未完成”

```http
POST /user/logout HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**失败，HTTP 200。** `功能未完成`（所有已通过鉴权的请求）。

```json
{"success":false,"errorMsg":"功能未完成"}
```

**调用链与副作用。** 直接返回失败，目前没有令牌注销、Redis 删除或会话失效逻辑。有效身份仍可能触发通用 Token 续期。

### `GET /user/me` · 获取当前用户摘要

[UserController.me](../../src/main/java/com/travelmind/controller/UserController.java#L57) · 要求登录 · **运行验证通过（MVC）**：合法、缺失及无效业务 Token 的行为

```http
GET /user/me HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [UserDTO](#userdto)。

```json
{"success":true,"data":{"id":7,"nickName":"示例用户","icon":""}}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** 直接读取 UserHolder 中的 UserDTO，无数据库查询。

### `GET /user/info/{id}` · 查询用户详细资料

[UserController.info](../../src/main/java/com/travelmind/controller/UserController.java#L63) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 目标用户 ID |

```http
GET /user/info/7 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [UserInfo](#userinfo)，可能省略。

```json
{"success":true,"data":{"userId":7,"city":"杭州","fans":0,"level":false}}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** IUserInfoService.getById → tb_user_info；任何登录用户可按目标 ID 查询，未做本人比对。返回前把 createTime、updateTime 置 null；查无记录为成功且省略 data。

### `GET /user/{id}` · 按 ID 查询用户摘要

[UserController.queryUserById](../../src/main/java/com/travelmind/controller/UserController.java#L76) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 目标用户 ID |

```http
GET /user/7 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [UserDTO](#userdto)，可能省略。

```json
{"success":true,"data":{"id":7,"nickName":"示例用户","icon":""}}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** IUserService.getById → tb_user，转 UserDTO，省略手机号和密码；查无记录为成功且省略 data。

### `POST /user/sign` · 为当前用户签到

[UserController.sign](../../src/main/java/com/travelmind/controller/UserController.java#L87) · 要求登录

```http
POST /user/sign HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** UserServiceImpl.sign 按服务进程本地日期设置 Redis 月度位图的当日位。当天重复设置同一位，业务效果幂等；跨天请求含义变化。无 DB 写入或显式 TTL。

### `GET /user/sign/count` · 查询截至今天连续签到天数

[UserController.signCount](../../src/main/java/com/travelmind/controller/UserController.java#L91) · 要求登录

```http
GET /user/sign/count HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 Integer / int32。

```json
{"success":true,"data":3}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** UserServiceImpl.signCount 用 BITFIELD 读本月截至今日的位，从当日向前计连续 1；当日未签、没有记录时返回 0，跨月不累计。

## Agent 会话

### `GET /assistant/session` · 签发或复用 Agent Token

[AssistantController.getSession](../../src/main/java/com/travelmind/controller/AssistantController.java#L22) · 要求登录 · **运行验证通过（MVC、本机签发和重新签发）**

```http
GET /assistant/session HTTP/1.1
Host: localhost:8081
authorization: <业务 Token>
X-Agent-Token: <已有 Agent Token，可省略>
```

**成功，HTTP 200。** `data` 包含 `sessionId`、43 字符的 `agentToken`、`principal`（用户 ID 和昵称）、`expiresAt`、`hasHistory`。`expiresAt` 为签发或续期后的 UTC 时间，`hasHistory` 当前固定为 `false`。

```json
{
  "success": true,
  "data": {
    "sessionId": "s_0123456789abcdef0123456789abcdef",
    "agentToken": "0123456789abcdefghijklmnopqrstuvwxyzABCDEFG",
    "principal": {"userId": 7, "nickName": "示例用户"},
    "expiresAt": "2026-12-04T11:00:00Z",
    "hasHistory": false
  }
}
```

缺少有效业务 Token 时返回 HTTP `401`，响应体为空。

**调用链与副作用。** `AssistantController` 从 `UserHolder` 取得登录身份后调用 `AgentSessionService.bootstrap`。已有 Agent Token 有效且属于当前用户时，复用凭证并对凭证键和最近会话指针续期 7 天。否则优先复用账号最近的 `sessionId`，签发新 Token。最近会话指针缺失时创建新会话。

### `DELETE /assistant/session` · 吊销当前账号的 Agent Token

[AssistantController.deleteSession](../../src/main/java/com/travelmind/controller/AssistantController.java#L32) · 要求登录 · **运行验证通过（MVC、本机吊销和重复吊销）**

```http
DELETE /assistant/session HTTP/1.1
Host: localhost:8081
authorization: <业务 Token>
X-Agent-Token: <当前 Agent Token>
```

| HTTP | 条件 | 响应 |
| --- | --- | --- |
| `200` | 当前账号成功吊销，或该 Token 对应的有效记录已经不存在 | `{"success":true}` |
| `401` | 业务 Token 缺失或无效，或 `X-Agent-Token` 缺失或为空白 | 空响应体 |
| `403` | Agent Token 对应的有效记录属于其他账号 | 空响应体 |

**调用链与副作用。** `AgentSessionService.revoke` 根据当前登录用户核对凭证归属，仅删除 `agent:session:{token}`。最近会话指针及聊天数据保留，后续签发可复用原会话。重复吊销允许重试。

## 商铺

### `GET /shop/{id}` · 查询商铺详情

[ShopController.queryShopById](../../src/main/java/com/travelmind/controller/ShopController.java#L26) · 放行 · **运行验证通过（MVC）**：非法 Long 路径值返回 200 业务失败

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 商铺 ID |

```http
GET /shop/1 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [Shop](#shop)。

```json
{"success":true,"data":{"id":1,"name":"示例餐厅","typeId":1,"score":45}}
```

**失败，HTTP 200。** `店铺不存在！`（最终逻辑过期读取返回 null）。`服务器异常`（负缓存或历史值的形态不匹配等运行时异常）。

```json
{"success":false,"errorMsg":"店铺不存在！"}
```

**调用链与副作用。** ShopServiceImpl.queryById → CacheClient → ShopMapper。先执行穿透逻辑并忽略返回值，再用同一 key 的逻辑过期读取。可能写缓存、建立 Redis 锁并异步回源，见业务规则。

### `POST /shop` · 新增商铺

[ShopController.saveShop](../../src/main/java/com/travelmind/controller/ShopController.java#L36) · 放行

字段见 [Shop](#shop)。仓库 DDL 中 name、typeId、images、address、x、y、sold、comments、score 非空且无默认值。约束由数据库承担，部署库实际 schema 待确认。建议省略自增 ID 与日期字段。

```http
POST /shop HTTP/1.1
Host: localhost:8081
Content-Type: application/json

{"name":"示例餐厅","typeId":1,"images":"/shops/example.jpg","address":"示例路 1 号","x":120.15,"y":30.28,"sold":0,"comments":0,"score":45}
```

**成功，HTTP 200。** data 为 Long / int64。

```json
{"success":true,"data":1}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** IShopService.save → tb_shop，直接返回实体 ID，未检查 save 返回值，无显式角色检查、幂等键或 GEO 更新。重复请求可能创建多条记录。

### `PUT /shop` · 更新商铺

[ShopController.updateShop](../../src/main/java/com/travelmind/controller/ShopController.java#L49) · 放行

使用 [Shop](#shop) 字段。id 为更新的业务必填项，其余字段按 updateById 的有效字段更新。项目未声明字段清空规则或并发版本。

```http
PUT /shop HTTP/1.1
Host: localhost:8081
Content-Type: application/json

{"id":1,"openHours":"10:00-22:00"}
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

**失败，HTTP 200。** `商铺不存在`（请求体 id 为 null）。

```json
{"success":false,"errorMsg":"商铺不存在"}
```

**调用链与副作用。** ShopServiceImpl.update 在标注 @Transactional 的方法内执行 updateById 和 Redis 缓存删除。未检查受影响行，ID 不存在仍可能 success=true。未维护 Redis GEO，也未检查版本或所有者。重放同值可能重复删缓存，并覆盖并发修改。

### `GET /shop/of/type` · 按分类分页或查附近商铺

[ShopController.queryShopByType](../../src/main/java/com/travelmind/controller/ShopController.java#L61) · 放行 · **运行验证通过（MVC）**：缺 typeId 返回 400

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `typeId` | Integer | 是 | — | 分类 ID |
| query | `current` | Integer | 否 | 1 | 页码，使用 MyBatis 分页或 Redis GEO 偏移，业务代码没有范围校验 |
| query | `x` | Double | 否 | — | 经度；与 y 都存在才启用 GEO |
| query | `y` | Double | 否 | — | 纬度；与 x 都存在才启用 GEO |

```http
GET /shop/of/type?typeId=1&current=1&x=120.15&y=30.28 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [Shop](#shop) 数组。

```json
{"success":true,"data":[{"id":1,"name":"示例餐厅","distance":310.5}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** ShopServiceImpl.queryShopByType；缺任一坐标时按 type_id 查 MySQL，每页 5；双坐标使用 Redis shop:geo:{typeId} 的 GEOSEARCH，以 5000 为距离值，取至当前页上界并跳过前序，按 Redis 返回 ID 次序回表，附带 distance。代码无 ASC 指令，当前页无剩余结果时直接返回空列表。

### `GET /shop/of/name` · 按名称模糊查询商铺

[ShopController.queryShopByName](../../src/main/java/com/travelmind/controller/ShopController.java#L77) · 放行

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `name` | String | 否 | — | 名称关键字；为 null 或空白时不加 LIKE |
| query | `current` | Integer | 否 | 1 | 页码，使用 MyBatis 分页或 Redis GEO 偏移，业务代码没有范围校验 |

```http
GET /shop/of/name?name=demo&current=1 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [Shop](#shop) 数组。

```json
{"success":true,"data":[{"id":1,"name":"demo"}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** Controller → IShopService 链式查询。name 非空白才加 LIKE，按页每页 10，无显式排序；无匹配返回空数组。

## 商铺分类

### `GET /shop-type/list` · 查询商铺分类

[ShopTypeController.queryTypeList](../../src/main/java/com/travelmind/controller/ShopTypeController.java#L20) · 放行 · **运行验证通过（MVC）**：无 Token 放行，模拟业务失败返回 200

```http
GET /shop-type/list HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [ShopType](#shoptype) 数组。

```json
{"success":true,"data":[{"id":1,"name":"美食","icon":"/types/food.png","sort":1}]}
```

**失败，HTTP 200。** `店铺类型不存在`（缓存未命中且数据库无分类）。

```json
{"success":false,"errorMsg":"店铺类型不存在"}
```

**调用链与副作用。** ShopTypeServiceImpl 先读 Redis List shopList；未命中时查 tb_shop_type 按 sort 升序，删除旧 key、写入列表并设置 30 分钟 TTL，操作未组成事务。

## 笔记

### `POST /blog` · 发布探店笔记

[BlogController.saveBlog](../../src/main/java/com/travelmind/controller/BlogController.java#L27) · 要求登录

字段见 [Blog](#blog)。仓库 DDL 中 shopId、title、images、content 非空且无默认值，userId 由服务覆盖，liked 默认 0。应用未校验张数、正文长度或商铺存在性。

```http
POST /blog HTTP/1.1
Host: localhost:8081
authorization: <token>
Content-Type: application/json

{"shopId":1,"title":"示例笔记","images":"/blogs/1/2/example.jpg","content":"示例正文"}
```

**成功，HTTP 200。** data 为 Long / int64。

```json
{"success":true,"data":21}
```

**失败，HTTP 200。** `新增笔记失败！`（save 返回 false）。

```json
{"success":false,"errorMsg":"新增笔记失败！"}
```

**调用链与副作用。** BlogServiceImpl.saveBlog 覆盖 body.userId 为当前用户；保存 tb_blog 后按粉丝关系逐个向 feeds:{粉丝ID} ZSet 推送。没有跨 DB/Redis 事务或幂等键，失败可能已入库并推送一部分。

### `PUT /blog/like/{id}` · 切换笔记点赞状态

[BlogController.likeBlog](../../src/main/java/com/travelmind/controller/BlogController.java#L32) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 笔记 ID |

```http
PUT /blog/like/21 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** BlogServiceImpl.likeBlog 先查 blog:liked:{笔记ID}；未点赞 SQL liked+1、成功后 ZADD；已点赞 SQL liked-1、成功后 ZREM。未检查笔记是否存在，更新未生效也可能返回成功。无事务/锁跨越读改写，多次调用会反向切换。

### `GET /blog/of/me` · 查询当前用户的笔记

[BlogController.queryByBlog](../../src/main/java/com/travelmind/controller/BlogController.java#L38) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `current` | Integer | 否 | 1 | 页码，使用 MyBatis 分页或 Redis GEO 偏移，业务代码没有范围校验 |

```http
GET /blog/of/me?current=1 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [Blog](#blog) 数组。

```json
{"success":true,"data":[{"id":21,"userId":7,"title":"示例笔记"}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** Controller 按 UserHolder 用户 ID 查 tb_blog，每页 10，无显式排序或作者/点赞字段补全。

### `GET /blog/hot` · 查询热门笔记

[BlogController.queryHotBlog](../../src/main/java/com/travelmind/controller/BlogController.java#L50) · 放行（可选身份）

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `current` | Integer | 否 | 1 | 页码，使用 MyBatis 分页或 Redis GEO 偏移，业务代码没有范围校验 |

```http
GET /blog/hot?current=1 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [Blog](#blog) 数组。

```json
{"success":true,"data":[{"id":21,"title":"示例笔记","name":"示例用户","liked":8}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** BlogServiceImpl 按 liked 降序分页，每页 10，逐条查作者并填 name、icon。若有 ThreadLocal 身份则查点赞 ZSet；isLike 读取使用作者 ID 作为 key 后缀，和写入使用的笔记 ID 不一致。

### `GET /blog/{id}` · 查询笔记详情

[BlogController.queryBlogById](../../src/main/java/com/travelmind/controller/BlogController.java#L55) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 笔记 ID |

```http
GET /blog/21 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [Blog](#blog)。

```json
{"success":true,"data":{"id":21,"userId":7,"title":"示例笔记","name":"示例用户","isLike":false}}
```

**失败，HTTP 200。** `播客不存在!`（getById 无笔记）。

```json
{"success":false,"errorMsg":"播客不存在!"}
```

**调用链与副作用。** BlogServiceImpl 查笔记和作者并填充 name、icon、isLike。isLike 存在同热榜的键偏差；引用作者不存在时可能触发空指针并被全局处理。

### `GET /blog/likes/{id}` · 查询笔记最早五条点赞的用户

[BlogController.queryBlogLikes](../../src/main/java/com/travelmind/controller/BlogController.java#L60) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 笔记 ID |

```http
GET /blog/likes/21 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [UserDTO](#userdto) 数组。

```json
{"success":true,"data":[{"id":7,"nickName":"示例用户"}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** 读 blog:liked:{笔记ID} ZSet 的 range(0,4)，按升序分数即点赞时的毫秒时间取最前五个成员，再回表并用 FIELD 排序。无成员返回 []；未校验笔记存在。

### `GET /blog/of/user` · 按用户 ID 查询笔记

[BlogController.queryBlogByUserId](../../src/main/java/com/travelmind/controller/BlogController.java#L65) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `id` | Long | 是 | — | 目标用户 ID |
| query | `current` | Integer | 否 | 1 | 页码，使用 MyBatis 分页或 Redis GEO 偏移，业务代码没有范围校验 |

```http
GET /blog/of/user?id=7&current=1 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [Blog](#blog) 数组。

```json
{"success":true,"data":[{"id":21,"userId":7,"title":"示例笔记"}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** Controller 以 query.id 过滤 tb_blog，每页 10；目标用户可与当前用户不同，无显式排序或作者/点赞字段补全。

### `GET /blog/of/follow` · 滚动查询关注收件箱

[BlogController.queryBlogOfFollow](../../src/main/java/com/travelmind/controller/BlogController.java#L77) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `lastId` | Long | 是 | — | 毫秒时间戳上界（含），下一页使用 minTime |
| query | `offset` | Integer | 否 | 0 | Redis 分数区间查询中跳过的条数 |

```http
GET /blog/of/follow?lastId=9999999999999&offset=0 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [ScrollResult](#scrollresult)，可能省略。

```json
{"success":true,"data":{"list":[{"id":21,"title":"示例笔记"}],"minTime":1760000000000,"offset":1}}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** BlogServiceImpl 查 feeds:{当前用户ID}，按分数从高到低取 [0,lastId]、跳过 offset、最多 2 条，再按 ID 顺序回表、补作者和 isLike。空收件区间时成功但无 data。下一页传 minTime 和 offset，代码只统计本批最小时间戳的条数，同毫秒跨批可能重读。

## 关注

### `PUT /follow/{id}/{isFollow}` · 关注或取消关注

[FollowController.follow](../../src/main/java/com/travelmind/controller/FollowController.java#L16) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 目标用户 ID |
| path | `isFollow` | Boolean | 是 | — | true 关注，false 取消关注 |

```http
PUT /follow/7/true HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

**失败，HTTP 200。** `服务器异常`（取消关注时 Redis 键仍为 Set 等运行时异常）。

```json
{"success":false,"errorMsg":"服务器异常"}
```

**调用链与副作用。** FollowServiceImpl 以当前用户为操作者。true 插入 tb_follow 后 SADD；false 按用户对删 DB 记录后使用 ZREM 操作 Set 键，可能报 WRONGTYPE 且 DB 已删。无目标存在/自关注校验、跨存储事务或唯一用户对约束。重复 true 可能插入多条。

### `GET /follow/or/not/{id}` · 查询是否关注指定用户

[FollowController.isFollow](../../src/main/java/com/travelmind/controller/FollowController.java#L21) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 目标用户 ID |

```http
GET /follow/or/not/7 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 Boolean。

```json
{"success":true,"data":true}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** FollowServiceImpl 按当前用户和目标 ID 查 tb_follow 计数，count>0 返回 true。

### `GET /follow/common/{id}` · 查询与指定用户共同关注的人

[FollowController.followCommons](../../src/main/java/com/travelmind/controller/FollowController.java#L26) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 目标用户 ID |

```http
GET /follow/common/7 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 [UserDTO](#userdto) 数组，可能省略。

```json
{"success":true,"data":[{"id":8,"nickName":"另一用户"}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** FollowServiceImpl 对两个 follows:{用户ID} Set 取交集后按 ID 查用户并转 DTO。空交集成功但无 data，结果没有显式排序。取消关注的 Redis 错误可能使共同关注结果滞后。

## 优惠券

### `POST /voucher` · 新增普通券

[VoucherController.addVoucher](../../src/main/java/com/travelmind/controller/VoucherController.java#L23) · 放行

字段见 [Voucher](#voucher)。仓库 DDL 中 title、payValue、actualValue 非空且无默认值。shopId 可空。普通券的持久化忽略 stock、beginTime、endTime。

```http
POST /voucher HTTP/1.1
Host: localhost:8081
Content-Type: application/json

{"shopId":1,"title":"示例代金券","payValue":2000,"actualValue":3000,"type":0}
```

**成功，HTTP 200。** data 为 Long / int64。

```json
{"success":true,"data":11}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** Controller → IVoucherService.save → tb_voucher。代码不强制 type=0、不检查 save 返回值。表定义默认 type=0、status=1；未改 Redis 秒杀库存。重复创建无请求去重。

### `POST /voucher/seckill` · 新增秒杀券并初始化库存

[VoucherController.addSeckillVoucher](../../src/main/java/com/travelmind/controller/VoucherController.java#L34) · 放行

使用 [Voucher](#voucher) 字段。常规券字段同新增普通券，另需 stock。仓库 DDL 允许 beginTime、endTime 为空。应用未校验库存正负或时间范围。

```http
POST /voucher/seckill HTTP/1.1
Host: localhost:8081
Content-Type: application/json

{"shopId":1,"title":"示例秒杀券","payValue":2000,"actualValue":3000,"type":1,"stock":5,"beginTime":"2026-12-01T10:00:00","endTime":"2026-12-01T12:00:00"}
```

**成功，HTTP 200。** data 为 Long / int64。

```json
{"success":true,"data":11}
```

**失败，HTTP 200。** `服务器异常`（缺少 stock 导致持久化或 toString 失败等）。

```json
{"success":false,"errorMsg":"服务器异常"}
```

**调用链与副作用。** VoucherServiceImpl.addSeckillVoucher 标注 @Transactional，插入 tb_voucher 与 tb_seckill_voucher，再 SET Redis 库存（无 TTL）。缺 stock 无法完成，未校验类型、正库存或起止先后，未显式检查两次 save 的布尔值。Redis 与 DB 无共同事务。

### `GET /voucher/list/{shopId}` · 查询店铺上架优惠券

[VoucherController.queryVoucherOfShop](../../src/main/java/com/travelmind/controller/VoucherController.java#L45) · 放行

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `shopId` | Long | 是 | — | 商铺 ID |

```http
GET /voucher/list/1 HTTP/1.1
Host: localhost:8081
```

**成功，HTTP 200。** data 为 [VoucherListItem](#voucherlistitem) 数组。

```json
{"success":true,"data":[{"id":11,"shopId":1,"title":"示例券","payValue":2000,"actualValue":3000,"type":1,"stock":5}]}
```

接口未显式返回业务失败，通用鉴权、绑定与异常响应仍适用。

**调用链与副作用。** VoucherServiceImpl → VoucherMapper XML。按 shopId 和 v.status=1 查 tb_voucher，LEFT JOIN 秒杀表；无日期过滤或排序，返回 DB 库存字段，可能滞后于 Redis。

## 秒杀订单

### `POST /voucher-order/seckill/{id}` · 提交秒杀下单请求

[VoucherOrderController.seckillVoucher](../../src/main/java/com/travelmind/controller/VoucherOrderController.java#L19) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| path | `id` | Long | 是 | — | 券 ID |

```http
POST /voucher-order/seckill/11 HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** data 为 Long / int64。

```json
{"success":true,"data":650000000000000001}
```

**失败，HTTP 200。** `库存不足`（Lua 检测库存 ≤0）。`不可重复下单`（库存检查通过后用户已标记）。`服务器异常`（如库存键缺少/格式异常、Redis 或脚本执行失败）。

```json
{"success":false,"errorMsg":"库存不足"}
```

**调用链与副作用。** VoucherOrderServiceImpl 先生成 Redis 序列订单 ID，再用当前用户和券 ID 执行 Lua。成功时预扣 Redis 库存、标记一人一单并记录待投递订单。HTTP 200 返回订单号表示请求已受理。后台经 RabbitMQ 发布和消费订单，事务扣减 DB 库存并插入订单。当前路径不校验活动起止时间。

## 文件

### `POST /upload/blog` · 上传笔记图片

[UploadController.uploadImage](../../src/main/java/com/travelmind/controller/UploadController.java#L20) · 要求登录 · **运行验证通过（MVC）**：缺 file part 返回 400

multipart/form-data，必填文件 part `file`（二进制），无其他声明字段。应用未配置自定义上传大小限制，部署容器实际限制待确认。

```sh
curl -H 'authorization: <token>' -F 'file=@example.jpg' 'http://localhost:8081/upload/blog'
```

**成功，HTTP 200。** data 为 String / 生成的文件名。

```json
{"success":true,"data":"/blogs/1/2/example.jpg"}
```

**失败，HTTP 200。** `服务器异常`（IOException 被包装为 RuntimeException）。`缺少文件 part 时为 MVC 400`（undefined）。

```json
{"success":false,"errorMsg":"服务器异常"}
```

**调用链与副作用。** UploadController 取 MultipartFile 原文件名后缀，按 UUID 与两级散列目录在固定目录落盘，可能创建目录。无文件扩展名、MIME、内容或所有者校验；每次生成新路径。响应为服务生成的文件名，外部可访问 URL 待确认。

### `GET /upload/blog/delete` · 删除笔记图片文件

[UploadController.deleteBlogImg](../../src/main/java/com/travelmind/controller/UploadController.java#L37) · 要求登录

| 位置 | 字段 | 类型 | 必填 | 默认值 | 约束或用途 |
| --- | --- | --- | --- | --- | --- |
| query | `name` | String | 是 | — | 使用上传响应返回的文件名 |

```http
GET /upload/blog/delete?name=%2Fblogs%2F1%2F2%2Fexample.jpg HTTP/1.1
Host: localhost:8081
authorization: <token>
```

**成功，HTTP 200。** 无 data。

```json
{"success":true}
```

**失败，HTTP 200。** `错误的文件名称`（解析结果是目录）。

```json
{"success":false,"errorMsg":"错误的文件名称"}
```

**调用链与副作用。** Controller 将 name 传给 File 构造器，拒绝目录后调用 FileUtil.del，不检查返回值。没有所有权或路径规范化检查，无 DB 记录更新。此 GET 有文件副作用，不能作为读工具、自动预取或自动重试。

## 字段字典

实体字段没有声明 Bean Validation。数据库非空约束与业务必需字段见各请求。响应中的 null 会省略。LocalDateTime 示例为 `2026-12-01T10:00:00`，表示无偏移的本地日期时间。部署时区和生产序列化配置覆盖待确认。

### LoginForm

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `phone` | String | 登录手机号，业务成功必需，使用与申请验证码相同的手机号 |
| `code` | String | 业务成功必需，与 Redis 保存的六位数字验证码逐字匹配 |
| `password` | String | 可绑定，此实现忽略 |

### UserDTO

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 用户 ID |
| `nickName` | String | 昵称 |
| `icon` | String | 头像路径，可为空串 |

### UserInfo

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `userId` | Long / int64 | 用户 ID |
| `city` | String | 城市 |
| `introduce` | String | 个人介绍 |
| `fans` | Integer / int32 | 粉丝数 |
| `followee` | Integer / int32 | 关注数 |
| `gender` | Boolean | 实体布尔字段，SQL 注释 0 男、1 女 |
| `birthday` | LocalDate | 生日 |
| `credits` | Integer / int32 | 积分 |
| `level` | Boolean | Java 实体为布尔，即使 SQL 注释是 0 到 9 的等级 |

### Shop

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 商铺 ID |
| `name` | String | 名称，库列最长 128 |
| `typeId` | Long / int64 | 分类 ID |
| `images` | String | 逗号分隔图片路径，库列最长 1024 |
| `area` | String | 商圈，库列最长 128 |
| `address` | String | 地址，库列最长 255 |
| `x` | Double | 经度 |
| `y` | Double | 纬度 |
| `avgPrice` | Long / int64 | 整数均价，代码未定义接口计价单位 |
| `sold` | Integer / int32 | 销量 |
| `comments` | Integer / int32 | 评论数 |
| `score` | Integer / int32 | 数据库约定评分乘 10 后存储 |
| `openHours` | String | 营业时间，库列最长 32 |
| `createTime` | LocalDateTime | 创建时间 |
| `updateTime` | LocalDateTime | 更新时间 |
| `distance` | Double | GEO 结果补充的距离数值，非数据库列 |

### ShopType

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 分类 ID |
| `name` | String | 分类名称 |
| `icon` | String | 图标路径 |
| `sort` | Integer / int32 | 以此升序，时间字段被 @JsonIgnore |

### Blog

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 笔记 ID |
| `shopId` | Long / int64 | 商铺 ID |
| `userId` | Long / int64 | 作者 ID，发布时由当前登录身份覆盖 |
| `icon` | String | 补全的作者头像，非数据库列 |
| `name` | String | 补全的作者昵称，非数据库列 |
| `isLike` | Boolean | 补全的当前用户点赞状态，非数据库列，读取键存在偏差 |
| `title` | String | 标题，库列最长 255 |
| `images` | String | 逗号分隔的图片路径，库列最长 2048；至多 9 张仅见 SQL 注释 |
| `content` | String | 正文，库列最长 2048 |
| `liked` | Integer / int32 | 点赞数 |
| `comments` | Integer / int32 | 评论数 |
| `createTime` | LocalDateTime | 创建时间 |
| `updateTime` | LocalDateTime | 更新时间 |

### ScrollResult

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `list` | Blog[] | 本页笔记 |
| `minTime` | Long / int64 | 本批次最小 Redis 分数，毫秒时间戳 |
| `offset` | Integer / int32 | 本批次最小时间戳重复条数 |

### Voucher

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 优惠券 ID |
| `shopId` | Long / int64 | 所属商铺 |
| `title` | String | 标题，库列最长 255 |
| `subTitle` | String | 副标题，库列最长 255 |
| `rules` | String | 使用规则，库列最长 1024 |
| `payValue` | Long / int64 | 支付金额，分 |
| `actualValue` | Long / int64 | 抵扣金额，分 |
| `type` | Integer / int32 | SQL 约定 0 普通券、1 秒杀券，默认 0 |
| `status` | Integer / int32 | SQL 约定 1 上架、2 下架、3 过期，默认 1 |
| `stock` | Integer / int32 | 秒杀库存，普通券保存忽略此字段，秒杀券写入独立表 |
| `beginTime` | LocalDateTime | 活动开始时间 |
| `endTime` | LocalDateTime | 活动结束时间 |
| `createTime` | LocalDateTime | 创建时间 |
| `updateTime` | LocalDateTime | 更新时间 |

### VoucherListItem

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | Long / int64 | 优惠券 ID |
| `shopId` | Long / int64 | 所属商铺 |
| `title` | String | 标题，库列最长 255 |
| `subTitle` | String | 副标题，库列最长 255 |
| `rules` | String | 使用规则，库列最长 1024 |
| `payValue` | Long / int64 | 支付金额，分 |
| `actualValue` | Long / int64 | 抵扣金额，分 |
| `type` | Integer / int32 | SQL 约定 0 普通券、1 秒杀券，默认 0 |
| `stock` | Integer / int32 | 秒杀库存，普通券保存忽略此字段，秒杀券写入独立表 |
| `beginTime` | LocalDateTime | 活动开始时间 |
| `endTime` | LocalDateTime | 活动结束时间 |

表约束见 [hmdp.sql](../../src/main/resources/db/hmdp.sql)。券列表投影见 [VoucherMapper.xml](../../src/main/resources/mapper/VoucherMapper.xml)。
