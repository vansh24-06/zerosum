package com.zerosum.ledger.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Declares the topic. Spring Kafka's KafkaAdmin creates any {@link NewTopic} bean at startup if the topic
 * doesn't exist yet. More partitions = more parallel consumers; each account still maps to ONE partition.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ledger.events.publisher", havingValue = "kafka")
public class KafkaTopicConfig {

    @Bean
    NewTopic accountEventsTopic(@Value("${ledger.events.kafka.topic}") String topic,
                                @Value("${ledger.events.kafka.partitions:6}") int partitions,
                                @Value("${ledger.events.kafka.replicas:1}") int replicas) {
        return TopicBuilder.name(topic).partitions(partitions).replicas(replicas).build();
    }
}
