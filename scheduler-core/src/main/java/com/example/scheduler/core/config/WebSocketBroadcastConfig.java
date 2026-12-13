package com.example.scheduler.core.config;

import com.example.scheduler.common.constant.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.charset.StandardCharsets;

@Configuration
public class WebSocketBroadcastConfig {

    private static final Logger log = LoggerFactory.getLogger(WebSocketBroadcastConfig.class);

    @Bean
    public RedisMessageListenerContainer wsBroadcastListenerContainer(
            RedisConnectionFactory connectionFactory,
            SimpMessagingTemplate messagingTemplate) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListener listener = (Message message, byte[] pattern) -> {
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);
            if (!payload.isBlank()) {
                try {
                    messagingTemplate.convertAndSend("/topic/job-result", payload);
                } catch (Exception ex) {
                    log.warn("Failed to forward cluster WebSocket broadcast payload", ex);
                }
            }
        };
        container.addMessageListener(listener, new ChannelTopic(RedisKeys.WS_BROADCAST_CHANNEL));
        return container;
    }
}
