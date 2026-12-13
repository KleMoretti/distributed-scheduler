package com.example.scheduler.core.outbox;

public record OutboxRecord(
        long outboxId,
        long logId,
        String exchange,
        String routingKey,
        String payload,
        long triggerTimeMillis) {
}
