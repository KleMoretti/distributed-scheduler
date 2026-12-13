package com.example.scheduler.worker.config;

import com.example.scheduler.common.constant.SchedulerRouting;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMqConfig {

    @Bean(name = "workerJobQueueName")
    public String workerJobQueueName(
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return SchedulerRouting.jobQueueName(properties.getQueue(), appName);
    }

    @Bean
    public DirectExchange schedulerJobExchange(SchedulerRabbitProperties properties) {
        return new DirectExchange(properties.getExchange(), true, false);
    }

    @Bean
    public DirectExchange schedulerRetryExchange(SchedulerRabbitProperties properties) {
        return new DirectExchange(properties.getRetryExchange(), true, false);
    }

    @Bean
    public Queue schedulerJobQueue(
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return QueueBuilder.durable(SchedulerRouting.jobQueueName(properties.getQueue(), appName)).build();
    }

    @Bean
    public Queue schedulerRetry5sQueue(
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return QueueBuilder.durable(SchedulerRouting.retryQueueName(properties.getRetry5sQueue(), appName))
                .withArgument("x-message-ttl", properties.getRetry5sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", SchedulerRouting.jobRoutingKey(properties.getRouteKey(), appName))
                .build();
    }

    @Bean
    public Queue schedulerRetry15sQueue(
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return QueueBuilder.durable(SchedulerRouting.retryQueueName(properties.getRetry15sQueue(), appName))
                .withArgument("x-message-ttl", properties.getRetry15sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", SchedulerRouting.jobRoutingKey(properties.getRouteKey(), appName))
                .build();
    }

    @Bean
    public Queue schedulerRetry60sQueue(
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return QueueBuilder.durable(SchedulerRouting.retryQueueName(properties.getRetry60sQueue(), appName))
                .withArgument("x-message-ttl", properties.getRetry60sDelayMs())
                .withArgument("x-dead-letter-exchange", properties.getExchange())
                .withArgument("x-dead-letter-routing-key", SchedulerRouting.jobRoutingKey(properties.getRouteKey(), appName))
                .build();
    }

    @Bean
    public Binding schedulerJobBinding(
            Queue schedulerJobQueue,
            DirectExchange schedulerJobExchange,
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return BindingBuilder.bind(schedulerJobQueue)
                .to(schedulerJobExchange)
                .with(SchedulerRouting.jobRoutingKey(properties.getRouteKey(), appName));
    }

    @Bean
    public Binding schedulerRetry5sBinding(
            Queue schedulerRetry5sQueue,
            DirectExchange schedulerRetryExchange,
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return BindingBuilder.bind(schedulerRetry5sQueue)
                .to(schedulerRetryExchange)
                .with(SchedulerRouting.retryRoutingKey(properties.getRetry5sRouteKey(), appName));
    }

    @Bean
    public Binding schedulerRetry15sBinding(
            Queue schedulerRetry15sQueue,
            DirectExchange schedulerRetryExchange,
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return BindingBuilder.bind(schedulerRetry15sQueue)
                .to(schedulerRetryExchange)
                .with(SchedulerRouting.retryRoutingKey(properties.getRetry15sRouteKey(), appName));
    }

    @Bean
    public Binding schedulerRetry60sBinding(
            Queue schedulerRetry60sQueue,
            DirectExchange schedulerRetryExchange,
            SchedulerRabbitProperties properties,
            @Value("${scheduler.worker.app-name:default}") String appName) {
        return BindingBuilder.bind(schedulerRetry60sQueue)
                .to(schedulerRetryExchange)
                .with(SchedulerRouting.retryRoutingKey(properties.getRetry60sRouteKey(), appName));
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
