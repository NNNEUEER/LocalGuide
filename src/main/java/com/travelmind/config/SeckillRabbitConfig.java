package com.travelmind.config;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SeckillRabbitConfig {
    public static final String EXCHANGE = "hmdp.seckill.order.exchange";
    public static final String QUEUE = "hmdp.seckill.order.queue";
    public static final String ROUTING_KEY = "hmdp.seckill.order";
    public static final String DEAD_LETTER_QUEUE = "hmdp.seckill.order.dlq";

    @Bean
    public Declarables seckillOrderTopology() {
        var exchange = new DirectExchange(EXCHANGE, true, false);
        var queue = QueueBuilder.durable(QUEUE).withArgument("x-queue-type", "classic").build();
        var binding = BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY);
        var deadLetters = QueueBuilder.durable(DEAD_LETTER_QUEUE).build(); // 死信队列
        var deadLetterBinding = BindingBuilder.bind(deadLetters).to(exchange).with(DEAD_LETTER_QUEUE);
        return new Declarables(exchange, queue, binding, deadLetters, deadLetterBinding);
    }
}
