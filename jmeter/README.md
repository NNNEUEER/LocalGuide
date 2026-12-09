# 11 号券压测配置

从 `jmeter/` 目录启动 JMeter 5.6.3，并打开 `voucher11-1000-users.jmx`。

- 本地 `hmdp2.tb_user` 新增 1000 个用户，ID 1011–2010，手机号 19911000000–19911000999。
- 1000 个线程，1 秒启动，循环 1 次；同步定时器集合 1000 人，最长等待 10 秒。
- 每人从 `users-1000.csv` 取独立 token；共享读取、不循环使用数据、读完停止线程。
- 请求：`POST http://127.0.0.1:8081/voucher-order/seckill/11`，请求头 `authorization: ${token}`，无请求体。
- JSON 断言检查 `$.success == true`；库存不足、重复购买等业务失败计入错误。
- 汇总报告写到 `voucher11-results-unified.jtl`，查看结果树默认禁用，可按需启用。
- MySQL 和 Redis 的原库存均为 200，配置过程保留该数值；1000 人参与抢购不代表 1000 人都能买到。
- 准备过程没有发送购买请求，也没有启动压测；原有 1 笔 11 号券订单保持不变。

Redis 登录态至少保留 7 天（应用请求可能延长有效期）。如果以后令牌过期，可在项目目录执行：

```powershell
python jmeter/prepare_users.py --refresh-only
```

该脚本仅刷新这批测试用户的登录态并校验登录，不下单、不重置库存或购买记录。重复压测会受一人一单规则影响。

`preparation-report.json` 保存了准备前后的库存和订单数量，以及抽样登录核验结果。CSV 含登录令牌，已通过此目录的 `.gitignore` 排除。

准备用户前请按根目录 README 设置 MySQL 和 Redis 环境变量。需要重新生成计划时，将原始 JMX 的路径传给 `python jmeter/build_plan.py`。
