package com.ecommerce.notificationservice.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Configuration
public class KafkaConfig {

    private static final long RETRY_INTERVAL = 1000L;
    private static final long MAX_RETRY_ATTEMPTS = 3L;
    private static final String DLT_SUFFIX = ".DLT";

    private DefaultKafkaProducerFactory<Object, byte[]> dltByteArrayProducerFactory;

    private static DefaultErrorHandler getDefaultErrorHandler(Map<Class<?>, KafkaOperations<?, ?>> templates) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                templates,
                (record, ex) -> {
                    String dltTopic = record.topic() + DLT_SUFFIX;
                    log.error("Retries exhausted for topic={}, partition={}, offset={}. Sending to DLT={}",
                            record.topic(), record.partition(), record.offset(), dltTopic, ex);
                    return new TopicPartition(dltTopic, -1);
                }
        );

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                recoverer,
                new FixedBackOff(RETRY_INTERVAL, MAX_RETRY_ATTEMPTS)
        );
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class, IllegalStateException.class);
        return errorHandler;
    }

    @Bean
    public CommonErrorHandler kafkaErrorHandler(
            KafkaOperations<?, ?> avroKafkaOperations,
            KafkaProperties kafkaProperties) {

        Map<String, Object> dltProps = new HashMap<>(kafkaProperties.buildProducerProperties(null));
        dltProps.remove(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG);
        dltProps.remove(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG);
        dltProps.remove("schema.registry.url");

        Serializer<Object> keySerializer = new DelegatingByTypeSerializer(Map.of(
                byte[].class, new ByteArraySerializer(),
                String.class, new StringSerializer()
        ));

        this.dltByteArrayProducerFactory = new DefaultKafkaProducerFactory<>(
                dltProps,
                keySerializer,
                new ByteArraySerializer()
        );

        KafkaTemplate<Object, byte[]> byteArrayKafkaTemplate = new KafkaTemplate<>(dltByteArrayProducerFactory);

        // Строгий порядок: DeadLetterPublishingRecoverer выбирает первый подходящий тип
        Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
        templates.put(byte[].class, byteArrayKafkaTemplate);
        templates.put(Object.class, avroKafkaOperations);

        return getDefaultErrorHandler(templates);
    }

    @PreDestroy
    public void destroy() {
        if (dltByteArrayProducerFactory != null) {
            dltByteArrayProducerFactory.destroy();
        }
    }
}
