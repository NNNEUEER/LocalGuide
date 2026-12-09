-- 1.参数列表
-- 1.1.优惠券id
local voucherId = ARGV[1]
-- 1.2.用户id
local userId = ARGV[2]
-- 1.3.订单id
local orderId = ARGV[3]

-- 2.数据key
-- 2.1.库存key
local stockKey = KEYS[1]
-- 2.2.订单key
local orderKey = KEYS[2]
-- 2.3.待投递订单key
local outboxKey = KEYS[3]

-- 3.脚本业务
-- 3.1.判断库存是否充足 get stockKey
-- tonumber转数字
local stock = tonumber(redis.call('get', stockKey))
if(not stock or stock <= 0) then
    -- 3.2.库存不足，返回1
    return 1
end
-- 3.2.判断用户是否下单 SISMEMBER orderKey userId
if(redis.call('sismember', orderKey, userId) == 1) then
    -- 3.3.存在，说明是重复下单，返回2
    return 2
end
-- 先检查待投递记录的类型，避免 Redis 写入出错时只扣库存。
local outboxType = redis.call('type', outboxKey).ok
if(outboxType ~= 'none' and outboxType ~= 'zset') then
    return redis.error_reply('Seckill outbox key must be a sorted set')
end
local now = redis.call('time')
local message = cjson.encode({id = orderId, userId = userId, voucherId = voucherId})
-- 3.4.扣库存 incrby stockKey -1
redis.call('incrby', stockKey, -1)
-- 3.5.下单（保存用户）sadd orderKey userId
redis.call('sadd', orderKey, userId)
-- 3.6.保存待投递记录，由后台发布到 RabbitMQ。
redis.call('zadd', outboxKey, now[1] * 1000000 + now[2], message)
return 0
