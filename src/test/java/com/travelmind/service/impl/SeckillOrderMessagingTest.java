package com.travelmind.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelmind.entity.VoucherOrder;
import com.travelmind.service.IVoucherOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static com.travelmind.config.SeckillRabbitConfig.EXCHANGE;
import static com.travelmind.config.SeckillRabbitConfig.ROUTING_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_OUTBOX_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderMessagingTest {
    private static final String ORDER = "{\"id\":\"9007199254740993\",\"userId\":\"2\",\"voucherId\":\"11\"}";

    @Mock private StringRedisTemplate redis;
    @Mock private ZSetOperations<String, String> outbox;
    @Mock private RedissonClient redisson;
    @Mock private RLock lock;
    @Mock private RabbitTemplate rabbit;
    @Mock private IVoucherOrderService orderService;

    private SeckillOrderMessaging messaging;

    @BeforeEach
    void setUp() {
        messaging = new SeckillOrderMessaging(redis, redisson, rabbit, orderService, new ObjectMapper());
    }

    @Test
    void removesOnlyConfirmedAndRoutedOrdersFromOutbox() {
        String returnedOrder = ORDER.replace("4740993", "4740995");
        String rejectedOrder = ORDER.replace("4740993", "4740997");
        when(redisson.getLock("lock:seckill:outbox")).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);
        when(redis.opsForZSet()).thenReturn(outbox);
        when(outbox.range(eq(SECKILL_ORDER_OUTBOX_KEY), eq(0L), anyLong()))
                .thenReturn(Set.of(ORDER, returnedOrder, rejectedOrder));
        doAnswer(invocation -> {
            Message message = invocation.getArgument(2);
            CorrelationData correlation = invocation.getArgument(3);
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);
            assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
            if (payload.equals(returnedOrder)) {
                correlation.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", EXCHANGE, ROUTING_KEY));
            }
            correlation.getFuture().complete(new CorrelationData.Confirm(!payload.equals(rejectedOrder), null));
            return null;
        }).when(rabbit).send(eq(EXCHANGE), eq(ROUTING_KEY), any(Message.class), any(CorrelationData.class));

        messaging.publishPendingOrders();

        verify(outbox).remove(SECKILL_ORDER_OUTBOX_KEY, ORDER);
        verify(lock).unlock();
    }

    @Test
    void keepsExactOrderIdAndPropagatesDatabaseFailureForRedelivery() throws InterruptedException {
        var order = new VoucherOrder().setId(9007199254740993L).setUserId(2L).setVoucherId(11L);
        var message = new Message(ORDER.getBytes(StandardCharsets.UTF_8));
        when(redisson.getLock("lock:order:2")).thenReturn(lock);
        doThrow(new IllegalStateException("database unavailable")).when(orderService).createVoucherOrder(order);

        assertThatThrownBy(() -> messaging.consumeOrder(message)).isInstanceOf(IllegalStateException.class);

        verify(lock).lockInterruptibly();
        verify(orderService).createVoucherOrder(order);
        verify(lock).unlock();
    }
}
