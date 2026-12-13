package com.example.scheduler.worker.config;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMqConfig {

    @Bean
    public DirectExchange schedulerJobExchange(SchedulerRabbitProperties properties) {
        return new DirectExchange(properties.getExchange(), true, false);
    }

    @Bean
    public DirectExchange schedulerRetryExchange(SchedulerRabbitProperties properties) {
        return new DirectExchange(properties.getRetryExchange(), true, false);
    }

    @Bean
    public Queue schedulerJobQueue(SchedulerRabbitProperties properties) {
        return QueueBuilder.durable(properties.getQueue()).build();
    }

    @Bean
    public Queue schedulerRetry5sQueue(SchedulerRabbitProperties properties) {
        return QueueBuilder.durable(properties.getRetry5sQueue())
                .withArgument("x-message-ttl", properties.getRetry5sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", properties.getRouteKey())
                .build();
    }

    @Bean
    public Queue schedulerRetry15sQueue(SchedulerRabbitProperties properties) {
        return QueueBuilder.durable(properties.getRetry15sQueue())
                .withArgument("x-message-ttl", properties.getRetry15sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", properties.getRouteKey())
                .build();
    }

    @Bean
    public Queue schedulerRetry60sQueue(SchedulerRabbitProperties properties) {
        return QueueBuilder.durable(properties.getRetry60sQueue())
                .withArgument("x-message-ttl", properties.getRetry60sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", properties.getRouteKey())
                .build();
    }

    @Bean
    public Binding schedulerJobBinding(Queue schedulerJobQueue,
                                       DirectExchange schedulerJobExchange,
                                       SchedulerRabbitProperties properties) {
        return BindingBuilder.bind(schedulerJobQueue).to(schedulerJobExchange).with(properties.getRouteKey());
    }

    @Bean
    public Binding schedulerRetry5sBinding(Queue schedulerRetry5sQueue,
                                           DirectExchange schedulerRetryExchange,
                                           SchedulerRabbitProperties properties) {
        return BindingBuilder.bind(schedulerRetry5sQueue)
                .to(schedulerRetryExchange)
                .with(properties.getRetry5sRouteKey());
    }

    @Bean
    public Binding schedulerRetry15sBinding(Queue schedulerRetry15sQueue,
                                            DirectExchange schedulerRetryExchange,
                                            SchedulerRabbitProperties properties) {
        return BindingBuilder.bind(schedulerRetry15sQueue)
                .to(schedulerRetryExchange)
                .with(properties.getRetry15sRouteKey());
    }

    @Bean
    public Binding schedulerRetry60sBinding(Queue schedulerRetry60sQueue,
                                            DirectExchange schedulerRetryExchange,
                                            SchedulerRabbitProperties properties) {
        return BindingBuilder.bind(schedulerRetry60sQueue)
                .to(schedulerRetryExchange)
                .with(properties.getRetry60sRouteKey());
    }

    @Bean
    public SimpleRabbitListenerContainerFactory schedulerRabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            SchedulerRabbitProperties properties) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setConcurrentConsumers(Math.max(1, properties.getConsumerConcurrency()));
        factory.setMaxConcurrentConsumers(
                Math.max(properties.getConsumerConcurrency(), properties.getConsumerMaxConcurrency()));
        factory.setPrefetchCount(Math.max(1, properties.getPrefetchCount()));
        factory.setDefaultRequeueRejected(false);
        return factory;
    }
}
