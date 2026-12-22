package com.codeforgelabs.docgrid;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaBrokerTests {
    // Same pinned official JVM broker as the local Compose service.
    @Test
    @Timeout(180)
    void publishesAcknowledgedEventsAndReadsThemInAggregatePartitionOrder() throws Exception {
        try (var broker = new KafkaContainer(DockerImageName.parse("apache/kafka@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e"))
                .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m")
                .withStartupTimeout(Duration.ofSeconds(90))) {
            broker.start();
            String bootstrap = broker.getBootstrapServers();
            String topic = "docgrid.events.smoke." + UUID.randomUUID();
            try (var admin = Admin.create(Map.of(
                    AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                    AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000,
                    AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000))) {
                admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1)))
                        .all().get(15, TimeUnit.SECONDS);
            }
            String aggregateId = UUID.randomUUID().toString();
            String event1 = UUID.randomUUID().toString();
            String event2 = UUID.randomUUID().toString();
            var factory = new DefaultKafkaProducerFactory<String, String>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.ACKS_CONFIG, "all",
                    ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                    ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 15000,
                    ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000,
                    ProducerConfig.MAX_BLOCK_MS_CONFIG, 10000));
            try {
                var template = new KafkaTemplate<>(factory);
                var first = template.send(topic, aggregateId, event1)
                        .get(20, TimeUnit.SECONDS).getRecordMetadata();
                var second = template.send(topic, aggregateId, event2)
                        .get(20, TimeUnit.SECONDS).getRecordMetadata();
                assertThat(first.partition()).isEqualTo(second.partition());
                assertThat(second.offset()).isEqualTo(first.offset() + 1);

                var partition = new TopicPartition(topic, first.partition());
                try (var consumer = new KafkaConsumer<String, String>(Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                        ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                        ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 15000,
                        ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000))) {
                    consumer.assign(List.of(partition));
                    consumer.seek(partition, first.offset());
                    var read = new ArrayList<ConsumerRecord<String, String>>();
                    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                    while (read.size() < 2 && System.nanoTime() < deadline) {
                        consumer.poll(Duration.ofMillis(500)).forEach(read::add);
                    }
                    assertThat(read.stream().map(ConsumerRecord::key).toList())
                            .containsExactly(aggregateId, aggregateId);
                    assertThat(read.stream().map(ConsumerRecord::value).toList())
                            .containsExactly(event1, event2);
                    assertThat(read.stream().map(ConsumerRecord::offset).toList())
                            .containsExactly(first.offset(), second.offset());
                    System.out.println("DG014_KAFKA_BROKER_ROUND_TRIP_VERIFIED");
                }
            } finally {
                factory.destroy();
            }
        }
    }
}
