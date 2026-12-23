package com.travelmind.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelmind.config.SeckillRabbitConfig;
import com.travelmind.entity.VoucherOrder;
import com.travelmind.service.IVoucherOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static com.travelmind.config.SeckillRabbitConfig.DEAD_LETTER_QUEUE;
import static com.travelmind.config.SeckillRabbitConfig.EXCHANGE;
import static com.travelmind.config.SeckillRabbitConfig.ROUTING_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_OUTBOX_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_RETRY_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    void retriesInNewLockScopeAndKeepsExactOrderId() throws Exception {
        var order = new VoucherOrder().setId(9007199254740993L).setUserId(2L).setVoucherId(11L);
        var message = new Message(ORDER.getBytes(StandardCharsets.UTF_8));
        when(redisson.getLock("lock:order:2")).thenReturn(lock);
        doThrow(new IllegalStateException("database unavailable")).doNothing()
                .when(orderService).createVoucherOrder(order);

        messaging.consumeOrder(message);

        verify(lock, times(2)).lockInterruptibly();
        verify(orderService, times(2)).createVoucherOrder(order);
        verify(lock, times(2)).unlock();
        verifyNoInteractions(redis, rabbit);
    }

    @Test
    void schedulesFirstRetryAndRepublishesDueOrdersEvenWhenOutboxIsEmpty() throws Exception {
        failDatabase();
        when(redis.opsForZSet()).thenReturn(outbox);
        when(outbox.addIfAbsent(eq(SECKILL_ORDER_RETRY_KEY), anyString(), anyDouble())).thenReturn(true);
        long before = System.currentTimeMillis();
        messaging.consumeOrder(new Message(ORDER.getBytes(StandardCharsets.UTF_8)));

        verify(orderService, times(4)).createVoucherOrder(any());
        verify(lock, times(4)).unlock();
        var payload = ArgumentCaptor.forClass(String.class);
        var due = ArgumentCaptor.forClass(Double.class);
        verify(outbox).addIfAbsent(eq(SECKILL_ORDER_RETRY_KEY), payload.capture(), due.capture());
        assertThat(due.getValue()).isBetween(before + 10_000.0, System.currentTimeMillis() + 11_000.0);
        var retry = new ObjectMapper().readTree(payload.getValue());
        assertThat(retry.get("id").asLong()).isEqualTo(9007199254740993L);
        assertThat(retry.get("retryRound").asInt()).isEqualTo(1);
        verifyNoInteractions(rabbit);

        when(redisson.getLock("lock:seckill:outbox")).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);
        when(outbox.rangeByScore(eq(SECKILL_ORDER_RETRY_KEY), eq(0.0), anyDouble(), eq(0L), eq(16L)))
                .thenReturn(Set.of(payload.getValue()));
        confirmPublish(ROUTING_KEY, true);
        long pollStarted = System.currentTimeMillis();
        messaging.publishPendingOrders();

        var cutoff = ArgumentCaptor.forClass(Double.class);
        verify(outbox).rangeByScore(eq(SECKILL_ORDER_RETRY_KEY), eq(0.0), cutoff.capture(), eq(0L), eq(16L));
        assertThat(cutoff.getValue()).isBetween((double) pollStarted, (double) System.currentTimeMillis());
        verify(outbox).remove(SECKILL_ORDER_RETRY_KEY, payload.getValue());
    }

    @Test
    void redeliveryPreservesAlreadyScheduledLastRound() throws Exception {
        failDatabase();
        when(redis.opsForZSet()).thenReturn(outbox);
        when(outbox.addIfAbsent(eq(SECKILL_ORDER_RETRY_KEY), anyString(), anyDouble())).thenReturn(false);
        long before = System.currentTimeMillis();
        messaging.consumeOrder(retryMessage(5));

        var payload = ArgumentCaptor.forClass(String.class);
        var due = ArgumentCaptor.forClass(Double.class);
        verify(outbox).addIfAbsent(eq(SECKILL_ORDER_RETRY_KEY), payload.capture(), due.capture());
        assertThat(new ObjectMapper().readTree(payload.getValue()).get("retryRound").asInt()).isEqualTo(6);
        assertThat(due.getValue()).isBetween(before + 1_800_000.0, System.currentTimeMillis() + 1_801_000.0);
        verifyNoInteractions(rabbit);
    }

    @Test
    void propagatesRetryStorageFailureForBrokerRedelivery() {
        failDatabase();
        when(redis.opsForZSet()).thenReturn(outbox);
        when(outbox.addIfAbsent(eq(SECKILL_ORDER_RETRY_KEY), anyString(), anyDouble()))
                .thenThrow(new IllegalStateException("redis unavailable"));
        assertThatThrownBy(() -> messaging.consumeOrder(retryMessage(1))).hasMessage("redis unavailable");
        verifyNoInteractions(rabbit);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lastRoundRequiresConfirmedDeadLetterDelivery(boolean accepted) throws Exception {
        failDatabase();
        confirmPublish(DEAD_LETTER_QUEUE, accepted);
        if (accepted) {
            messaging.consumeOrder(retryMessage(6));
        } else {
            assertThatThrownBy(() -> messaging.consumeOrder(retryMessage(6))).isInstanceOf(AmqpException.class);
        }
        verify(orderService, times(4)).createVoucherOrder(any());
        verify(rabbit).send(eq(EXCHANGE), eq(DEAD_LETTER_QUEUE), any(Message.class), any(CorrelationData.class));
        verifyNoInteractions(redis);
    }

    @Test
    void bindsDurableDeadLetterQueueToExistingExchange() {
        var topology = new SeckillRabbitConfig().seckillOrderTopology();
        assertThat(topology.getDeclarablesByType(Queue.class))
                .anyMatch(queue -> queue.getName().equals(DEAD_LETTER_QUEUE) && queue.isDurable());
        assertThat(topology.getDeclarablesByType(Binding.class))
                .anyMatch(binding -> binding.getExchange().equals(EXCHANGE)
                        && binding.getDestination().equals(DEAD_LETTER_QUEUE)
                        && binding.getRoutingKey().equals(DEAD_LETTER_QUEUE));
    }

    private void failDatabase() {
        when(redisson.getLock("lock:order:2")).thenReturn(lock);
        doThrow(new IllegalStateException("database unavailable")).when(orderService).createVoucherOrder(any());
    }

    private Message retryMessage(int round) {
        String body = ORDER.replace("}", ",\"retryRound\":" + round + "}");
        return new Message(body.getBytes(StandardCharsets.UTF_8));
    }

    private void confirmPublish(String routingKey, boolean accepted) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(accepted, null));
            return null;
        }).when(rabbit).send(eq(EXCHANGE), eq(routingKey), any(Message.class), any(CorrelationData.class));
    }
}
