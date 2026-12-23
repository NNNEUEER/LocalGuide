package com.travelmind.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.travelmind.config.SeckillRabbitConfig.DEAD_LETTER_QUEUE;
import static com.travelmind.config.SeckillRabbitConfig.EXCHANGE;
import static com.travelmind.config.SeckillRabbitConfig.QUEUE;
import static com.travelmind.config.SeckillRabbitConfig.ROUTING_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_OUTBOX_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_RETRY_KEY;

@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillOrderMessaging {
    private static final int PUBLISH_BATCH_SIZE = 64;
    private static final int RETRY_BATCH_SIZE = 16;
    private static final long PUBLISH_CONFIRM_TIMEOUT_SECONDS = 5;
    private static final long[] LOCAL_RETRY_DELAYS_MS = {100, 200, 400};
    private static final long[] RETRY_DELAYS_SECONDS = {10, 30, 60, 300, 600, 1800};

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
            var outbox = redis.opsForZSet();
            // 正常处理队列
            publishBatch(SECKILL_ORDER_OUTBOX_KEY, outbox.range(SECKILL_ORDER_OUTBOX_KEY, 0, PUBLISH_BATCH_SIZE - 1));
            // MySQL异常重试队列
            publishBatch(SECKILL_ORDER_RETRY_KEY, outbox.rangeByScore(
                    SECKILL_ORDER_RETRY_KEY, 0, System.currentTimeMillis(), 0, RETRY_BATCH_SIZE));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    private void publishBatch(String key, Set<String> pending) throws InterruptedException {
        if (pending == null || pending.isEmpty()) {
            // 没有就返回
            return;
        }
        var confirmed = publishConfirmed(ROUTING_KEY, pending);
        if (!confirmed.isEmpty()) {
            redis.opsForZSet().remove(key, confirmed.toArray());
        }
        if (confirmed.size() < pending.size()) {
            log.warn("RabbitMQ 未确认路由 {} 条秒杀订单，保留在 {}", pending.size() - confirmed.size(), key);
        }
    }

    private List<String> publishConfirmed(String routingKey, Set<String> pending) throws InterruptedException {
        try {
            Map<String, CorrelationData> published = new LinkedHashMap<>();
            for (String payload : pending) {
                var correlation = new CorrelationData();
                var message = MessageBuilder.withBody(payload.getBytes(StandardCharsets.UTF_8))
                        .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                        .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                        .build();//构建消息
                rabbit.send(EXCHANGE, routingKey, message, correlation);//向交换机发送数据
                published.put(payload, correlation);
            }

            var confirms = published.values().stream().map(CorrelationData::getFuture)
                    .toArray(CompletableFuture<?>[]::new);//这一段只取出已有的 Future，取的时候可以还没有确认结果
            //等待取出结果
            CompletableFuture.allOf(confirms).get(PUBLISH_CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            return published.entrySet().stream()
                    //这里过滤器留下成功ACK且未被退回的记录
                    .filter(entry -> entry.getValue().getFuture().join().isAck() && entry.getValue().getReturned() == null)
                    .map(Map.Entry::getKey)
                    .toList();
        } catch (AmqpException | ExecutionException | TimeoutException e) {
            log.warn("秒杀订单投递失败，routingKey={}，原因={}", routingKey, e.toString());
            return List.of();
        }
    }

    @RabbitListener(queues = QUEUE)
    public void consumeOrder(Message message) throws InterruptedException, JsonProcessingException {
        OrderMessage order;// 订单对象，包含重试次数字段
        try {
            order = objectMapper.readValue(message.getBody(), OrderMessage.class);
        } catch (IOException e) {
            throw new AmqpRejectAndDontRequeueException("秒杀订单消息无法解析", e);
        }
        if (order == null || order.id() == null || order.userId() == null || order.voucherId() == null
                || order.retryRound() < 0) {
            throw new AmqpRejectAndDontRequeueException("秒杀订单消息字段无效");
        }

        var lock = redisson.getLock("lock:order:" + order.userId());
        for (int attempt = 0; ; attempt++) {
            lock.lockInterruptibly();
            try {
                orderService.createVoucherOrder(new VoucherOrder().setId(order.id())
                        .setUserId(order.userId()).setVoucherId(order.voucherId()));
                return;
            } catch (RuntimeException failure) {
                if (attempt == LOCAL_RETRY_DELAYS_MS.length) {
                    log.warn("秒杀订单本地重试耗尽，orderId={}, retryRound={}, 原因={}",
                            order.id(), order.retryRound(), failure.toString());
                    break;
                }
            } finally {
                lock.unlock();
            }
            long delay = LOCAL_RETRY_DELAYS_MS[attempt];
            Thread.sleep(delay + ThreadLocalRandom.current().nextLong(delay / 2));
        }

        // 如果retryRound足够多，进入死信队列
        if (order.retryRound() >= RETRY_DELAYS_SECONDS.length) {
            var confirmed = publishConfirmed(DEAD_LETTER_QUEUE, Set.of(objectMapper.writeValueAsString(order)));
            if (confirmed.isEmpty()) {
                throw new AmqpException("秒杀死信投递未确认，orderId=" + order.id());
            }
            log.error("秒杀订单重试耗尽，已转入死信队列，orderId={}", order.id());
            return;
        }

        // 四次重试全失败，retryRound++，以下次重试时间做分数加入Retry ZSET
        var next = new OrderMessage(order.id(), order.userId(), order.voucherId(), order.retryRound() + 1);
        long dueAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(RETRY_DELAYS_SECONDS[order.retryRound()])
                + ThreadLocalRandom.current().nextLong(1000);
        Boolean added = redis.opsForZSet().addIfAbsent(SECKILL_ORDER_RETRY_KEY, objectMapper.writeValueAsString(next), dueAt);
        if (added == null) {
            throw new IllegalStateException("秒杀重试记录写入结果未知，orderId=" + order.id());
        }
    }

    private record OrderMessage(Long id, Long userId, Long voucherId, int retryRound) {}
}
