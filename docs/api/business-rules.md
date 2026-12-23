# 业务规则与存储边界

[API 总览](README.md) · [接口明细](endpoints.md) · [OpenAPI](openapi.yaml)

本页的业务规则来自源码。已核对的运行行为见 [API 总览](README.md#证据与维护)。

## 身份与签到

- 验证码按手机号存入 `login:code:{phone}`，2 分钟过期，同时保存到 HttpSession。验证码生成后写 DEBUG 日志，未见实际短信调用或验证码发送限流。手机号规则以源码为准，即 `^1([38][0-9]|4[579]|5[0-3,5-9]|6[6]|7[0135678]|9[89])\d{8}$`。
- 登录按缓存验证码精确比较，既不从会话取验证码，也不读取 DTO 的 password。登录成功不会消费验证码。首次登录插入用户，随机昵称以 `user_` 开头。仓库 DDL 对手机号有唯一索引，并发首次登录可能触发唯一键异常，代码没有补偿式重查。
- 业务登录成功后返回新的令牌，Redis Hash 与 TTL 分开写入。初始 30 分钟，访问续期 36,000 分钟。业务注销 `POST /user/logout` 当前返回“功能未完成”。
- `RefreshTokenInterceptor` 在 `afterCompletion` 中清理 `UserHolder`。该拦截器也处理公开路径，2 条清理单测通过。
- Agent Token 独立保存在 `agent:session:{token}`，有效期 7 天。`DELETE /assistant/session` 校验归属并吊销指定 Agent Token，保留 `agent:user:{userId}` 指针。 [Agent 会话接口明细](endpoints.md#agent-会话)
- 签到使用 `sign:{userId}:yyyyMM`，服务进程本地日期决定本月的位置。`SETBIT` 重复设置当日位的结果一致，`BITFIELD` 连续统计遇到第一个未签到日即停止，月底到月初重置统计范围。未设置该位图 TTL。

来源 [UserServiceImpl](../../src/main/java/com/travelmind/service/impl/UserServiceImpl.java) · [RegexPatterns](../../src/main/java/com/travelmind/utils/RegexPatterns.java) · [RedisConstants](../../src/main/java/com/travelmind/utils/RedisConstants.java) · [MVC 鉴权](README.md#鉴权)。

## 商铺缓存和 GEO

- 商铺详情先调用 `queryWithPassThrough` 并丢弃结果，再调用逻辑过期读取。缓存未命中时，第一个调用从 DB 加载并把实体封装成带 `expireTime` 的 JSON，初始逻辑有效期 30 分钟，无 Redis TTL。缺失值写入的 `data` 是空字符串，第二个调用会尝试将 data 转为 JSONObject，因而 200 “服务器异常”是可能结果。历史裸 JSON 也可能与逻辑缓存格式不兼容。
- 逻辑过期读取先返回旧值。用 `SET NX` 语义获取 `lock:shop:{id}`（30 秒物理 TTL），重读检查后由线程池回源，新数据逻辑有效期 20 秒。解锁直接删除 key，无所有者比对。重建异常在后台，不会改变已返回的结果。
- 商铺更新在 `@Transactional` 方法中执行 DB 更新后删除缓存。未校验更新行数，Redis 删除也没有和 MySQL 一起原子提交。新增或更新都不会维护 GEO。
- 分类表缓存为 Redis `shopList` List，未命中按 DB `sort` 升序加载，再删除、写入和设置 30 分钟 TTL，这些操作分开执行。
- 双坐标走 `shop:geo:{typeId}`，搜索距离参数为 `new Distance(5000)`。响应的 distance 直接取 Redis 客户端的 Distance.value，项目代码没有显式指定单位或 ASC。部署中的距离单位和顺序待确认。GEO 在当前页没有剩余结果时直接返回空列表。主程序未发现 GEO 初始化器，测试代码存在 GEO 写入方法。生产索引覆盖情况待确认。

来源 [ShopServiceImpl](../../src/main/java/com/travelmind/service/impl/ShopServiceImpl.java) · [ShopTypeServiceImpl](../../src/main/java/com/travelmind/service/impl/ShopTypeServiceImpl.java) · [CacheClient](../../src/main/java/com/travelmind/utils/CacheClient.java) · [测试源码](../../src/test/java/com/travelmind/HmDianPingApplicationTests.java)。

## 笔记、关注与文件

- 发布笔记先入库，再遍历当前粉丝，将博客 ID 写入各自的 `feeds:{id}`，分数是写入时的毫秒时间戳。新关注不会补推历史笔记，取消关注未清理既有 Feed。入库和推送之间没有统一事务。
- 热榜按 DB 点赞数降序。点赞与取消点赞共用接口，先读 Redis 再修改 DB 和 ZSet，多个并发调用可能造成计数漂移。点赞人列表取分数最早的 5 个。详情、热榜和关注 Feed 的 `isLike` 使用作者 ID 后缀，而点赞写入和名单使用笔记 ID 后缀。
- Feed 按 `[0, lastId]` 逆序读取并以 offset 跳过条目，每批 2 条。第一次可给当前毫秒时间或足够大的 Long 上界，以后传返回的 `minTime` 和 `offset`。当同毫秒的记录跨越多批时，服务只返回本批重复数量，分页可能重复，调用方按笔记 ID 去重并限制翻页次数。
- 关注状态来自 MySQL，公共关注来自 Redis Set。添加关注无应用防重、DDL 无用户对唯一索引。取消关注从 DB 删除后尝试对 Set 用 ZREM，可能报错并残留 Redis 成员。对业务状态进行确认时优先使用对应的 DB 查询接口，同时保留两者可能冲突的信息。
- 上传在 `SystemConstants.IMAGE_UPLOAD_DIR` 绝对目录写入文件和目录，部署可写性、URL 前缀待确认。删除用 GET 且缺少所有权和路径约束校验，使用任意输入作为文件名存在风险。应用对这两个操作只有通用登录检查，文件写入与发布笔记各自独立，无共同事务。

来源 [BlogServiceImpl](../../src/main/java/com/travelmind/service/impl/BlogServiceImpl.java) · [FollowServiceImpl](../../src/main/java/com/travelmind/service/impl/FollowServiceImpl.java) · [UploadController](../../src/main/java/com/travelmind/controller/UploadController.java) · [SystemConstants](../../src/main/java/com/travelmind/utils/SystemConstants.java)。

## 秒杀、库存与订单

1. **建券。** 普通券只写 `tb_voucher`。秒杀券在标有 `@Transactional` 的服务方法内写 `tb_voucher`、`tb_seckill_voucher`，再 SET `seckill:stock:{voucherId}`。未见 Redis 事务参与、补偿流程或库存 TTL。
2. **查询。** 优惠券列表的 SQL 只过滤 `v.status=1`，库存来自 DB 左连接。没有时间区间过滤，列表库存可能与 Redis 不同，也不能代表当前请求可获资格。
3. **接收订单。** `RedisIDWorker` 先生成订单 ID。Lua 检查库存和 `seckill:order:{voucherId}`，通过后预扣 Redis 库存、标记用户并写入待投递集合 `seckill:orders:outbox`。待投递记录包含 `userId`、`voucherId`、`id`。
4. **实际业务检查。** 当前 Lua 和 Java 下单路径均未检查活动起止时间、券类型或券上架状态。一人一单由 Redis Set 与后台 DB 查询实现。库存检查在重复判断之前，重复请求不一定得到“不可重复下单”。
5. **异步投递。** 同一定时任务每次先取最多 64 条待投递订单，再取最多 16 条到期重试订单，均经 `hmdp.seckill.order.exchange` 路由至 `hmdp.seckill.order.queue`。收到发布确认且没有退回消息时，从对应 ZSET 删除记录。发布失败、超时或无法路由的记录留在 Redis，供后台重试。
6. **入库。** 监听器按消息中的用户 ID 获取 Redisson `lock:order:{userId}`，调用 `@Transactional createVoucherOrder`。事务内检查同用户同券订单，以 `stock > 0` 为条件扣 DB 库存并保存订单。一人一单检查也防止重复投递导致重复扣库。
7. **落库重试。** 每轮首次落库失败后，依次等待 100、200、400 毫秒并加上小于各自间隔一半的随机扰动，最多本地重试 3 次。等待前释放用户锁，每次重新调用事务方法。库存条件更新影响 0 行也视为失败。仍失败时将下一轮订单写入 `seckill:orders:retry`，以到期毫秒时间戳为分数。`retryRound` 从 0 开始，6 轮延迟依次为 10 秒、30 秒、1 分钟、5 分钟、10 分钟、30 分钟，另加小于 1 秒的随机扰动。重复写入同一轮记录保留首次到期时间。
8. **确认与死信。** 订单落库成功、已存在或已安排下一轮时，监听器正常返回并确认原消息。第 6 轮本地重试仍失败时，应用通过原交换机以 `hmdp.seckill.order.dlq` 为路由键投递至同名持久化死信队列，确认投递成功后才返回。写入重试集合失败或死信投递未确认时，监听器抛出异常交由 RabbitMQ 重投。重试期间保留 Redis 预扣库存和购买标记，最终死信按订单 ID 人工核对。

来源 [VoucherServiceImpl](../../src/main/java/com/travelmind/service/impl/VoucherServiceImpl.java) · [VoucherMapper.xml](../../src/main/resources/mapper/VoucherMapper.xml) · [VoucherOrderServiceImpl](../../src/main/java/com/travelmind/service/impl/VoucherOrderServiceImpl.java) · [RedisIDWorker](../../src/main/java/com/travelmind/utils/RedisIDWorker.java) · [seckill.lua](../../src/main/resources/seckill.lua) · [unlock.lua](../../src/main/resources/unlock.lua) · [hmdp.sql](../../src/main/resources/db/hmdp.sql)。
