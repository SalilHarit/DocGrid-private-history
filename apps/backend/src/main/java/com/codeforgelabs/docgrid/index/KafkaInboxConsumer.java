package com.codeforgelabs.docgrid.index;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

/** All operations except wakeup() must run on the consumer's owning thread. */
public final class KafkaInboxConsumer implements AutoCloseable {
    private final KafkaConsumer<String,String> consumer;
    private final InboxRepository repository;
    public KafkaInboxConsumer(String bootstrap,String topic,String group,InboxRepository repository){
        this.repository=repository;
        consumer=new KafkaConsumer<>(Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,bootstrap,
            ConsumerConfig.GROUP_ID_CONFIG,group,
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,StringDeserializer.class,
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,false,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,"earliest",
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG,1,
            ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG,10000));
        consumer.subscribe(List.of(topic));
    }

    public Optional<ConsumerRecord<String,String>> pollOne(Duration timeout){
        var records=consumer.poll(timeout);
        return records.isEmpty()?Optional.empty():Optional.of(records.iterator().next());
    }

    /** The DB transaction completes before the offset is committed. */
    public InboxRepository.Outcome applyAndAcknowledge(ConsumerRecord<String,String> record){
        var partition=new TopicPartition(record.topic(),record.partition());
        try{
            var result=repository.accept(record.key(),record.value());
            consumer.commitSync(Map.of(partition,new OffsetAndMetadata(record.offset()+1)),Duration.ofSeconds(5));
            return result;
        }catch(RuntimeException failure){
            // Reprocess the same offset on the next poll; if rebalance already lost
            // ownership, the new owner starts from the last committed offset.
            if(consumer.assignment().contains(partition))consumer.seek(partition,record.offset());
            throw failure;
        }
    }
    public long committedOffset(TopicPartition p){
        var offset=consumer.committed(java.util.Set.of(p),Duration.ofSeconds(5)).get(p);
        return offset==null?-1:offset.offset();
    }
    public void wakeup(){consumer.wakeup();}
    @Override public void close(){consumer.close(Duration.ofSeconds(5));}
}
