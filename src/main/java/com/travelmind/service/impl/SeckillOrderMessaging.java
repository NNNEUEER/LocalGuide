package com.travelmind.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelmind.entity.VoucherOrder;
import com.travelmind.service.IVoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.travelmind.config.SeckillRabbitConfig.EXCHANGE;
import static com.travelmind.config.SeckillRabbitConfig.QUEUE;
import static com.travelmind.config.SeckillRabbitConfig.ROUTING_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_OUTBOX_KEY;

@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillOrderMessaging {
    private static final int PUBLISH_BATCH_SIZE = 64;
    private static final long PUBLISH_CONFIRM_TIMEOUT_SECONDS = 5;

    private final StringRedisTemplate redis;
    private final RedissonClient redisson;
    private final RabbitTemplate rabbit;
    private final IVoucherOrderService orderService;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelay = 200)//两次执行间隔200ms
    public void publishPendingOrders() {
        var lock = redisson.getLock("lock:seckill:outbox");
        if (!lock.tryLock()) {
            return;
        }
        try {
            var outbox = redis.opsForZSet();//利用ZSET拿到订单，一次拿最多64份
            var pending = outbox.range(SECKILL_ORDER_OUTBOX_KEY, 0, PUBLISH_BATCH_SIZE - 1);
            if (pending == null || pending.isEmpty()) {
                return;//拿不到分布式锁就返回，这表示有其他进程在处理
            }

            Map<String, CorrelationData> published = new LinkedHashMap<>();
            for (String payload : pending) {
                var correlation = new CorrelationData();
                var message = MessageBuilder.withBody(payload.getBytes(StandardCharsets.UTF_8))
                        .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                        .build();//构建消息
                rabbit.send(EXCHANGE, ROUTING_KEY, message, correlation);//向交换机发送数据
                published.put(payload, correlation);
            }

            var confirms = published.values().stream().map(CorrelationData::getFuture)
                    .toArray(CompletableFuture<?>[]::new);//这一段只取出已有的 Future，取的时候可以还没有确认结果
            //等待取出结果
            CompletableFuture.allOf(confirms).get(PUBLISH_CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            var confirmed = published.entrySet().stream()
                    //这里过滤器留下成功ACK且未被退回的记录
                    .filter(entry -> entry.getValue().getFuture().join().isAck() && entry.getValue().getReturned() == null)
                    .map(Map.Entry::getKey)
                    .toArray();
            //删除成功入队的键
            if (confirmed.length > 0) {
                outbox.remove(SECKILL_ORDER_OUTBOX_KEY, confirmed);
            }
            if (confirmed.length < published.size()) {
                log.warn("RabbitMQ 未确认路由 {} 条秒杀订单，保留待投递记录", published.size() - confirmed.length);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (AmqpException | ExecutionException | TimeoutException e) {
            log.warn("秒杀订单投递失败，保留待投递记录，原因={}", e.toString());
        } finally {
            lock.unlock();
        }
    }

    @RabbitListener(queues = QUEUE)
    public void consumeOrder(Message message) throws InterruptedException {
        OrderMessage order;
        try {
            order = objectMapper.readValue(message.getBody(), OrderMessage.class);
        } catch (IOException e) {
            throw new AmqpRejectAndDontRequeueException("秒杀订单消息无法解析", e);
        }
        if (order == null || order.id() == null || order.userId() == null || order.voucherId() == null) {
            throw new AmqpRejectAndDontRequeueException("秒杀订单消息缺少必要字段");
        }

        //这个锁是防止同一个订单被多个消费者处理
        var lock = redisson.getLock("lock:order:" + order.userId());
        lock.lockInterruptibly();
        try {
            // 调用 Spring 注入的事务代理，事务提交后监听器才能正常返回并 ACK。
            orderService.createVoucherOrder(new VoucherOrder().setId(order.id())
                    .setUserId(order.userId()).setVoucherId(order.voucherId()));
        } finally {
            lock.unlock();
        }
    }

    private record OrderMessage(Long id, Long userId, Long voucherId) {}
}
