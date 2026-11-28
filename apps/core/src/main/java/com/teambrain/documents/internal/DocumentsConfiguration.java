package com.teambrain.documents.internal;

import com.teambrain.documents.DocumentChanged;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
class DocumentsConfiguration {

    // The broker has auto-create off, so declare the topic; KafkaAdmin creates it on startup.
    @Bean
    NewTopic connectorChangesTopic() {
        return TopicBuilder.name(DocumentChanged.TOPIC).partitions(3).replicas(1).build();
    }
}
