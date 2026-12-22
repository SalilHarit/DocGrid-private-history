package com.codeforgelabs.docgrid.event;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

public final class KafkaOutboxPublisher implements OutboxRelay.Publisher,AutoCloseable {
    private final DefaultKafkaProducerFactory<String,String> factory;
    private final KafkaTemplate<String,String> template;
    private final String topic;
    private final JsonMapper mapper=JsonMapper.builder().build();
    public KafkaOutboxPublisher(String bootstrap,String topic) {
        if(bootstrap.isBlank()||topic.isBlank())throw new IllegalArgumentException("Broker/topic required");
        this.topic=topic;
        factory=new DefaultKafkaProducerFactory<>(Map.of(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,bootstrap,
            ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,StringSerializer.class,
            ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,StringSerializer.class,
            ProducerConfig.ACKS_CONFIG,"all",ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,true,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,15000,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,5000,ProducerConfig.MAX_BLOCK_MS_CONFIG,10000));
        template=new KafkaTemplate<>(factory);
    }
    @Override public void publish(OutboxRepository.Event e) throws Exception {
        var envelope=mapper.createObjectNode();
        envelope.put("eventId",e.eventId().toString());envelope.put("type",e.type());
        envelope.put("schemaVersion",e.schemaVersion());envelope.put("occurredAt",e.createdAt().toInstant().toString());
        envelope.put("producer",e.producer());envelope.put("correlationId",e.correlationId().toString());
        envelope.put("aggregateId",e.aggregateId().toString());envelope.put("aggregateVersion",e.aggregateVersion());
        envelope.set("payload",mapper.readTree(e.payload()));
        template.send(topic,e.aggregateId().toString(),mapper.writeValueAsString(envelope)).get(20,TimeUnit.SECONDS);
    }
    @Override public void close(){factory.destroy();}
}
