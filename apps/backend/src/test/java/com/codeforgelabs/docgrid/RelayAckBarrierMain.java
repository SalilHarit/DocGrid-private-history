package com.codeforgelabs.docgrid;

import java.util.concurrent.CountDownLatch;
import com.codeforgelabs.docgrid.event.OutboxRepository;
import com.codeforgelabs.docgrid.event.OutboxRelay;
import com.codeforgelabs.docgrid.event.KafkaOutboxPublisher;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Test-only child JVM. Uses the real publisher and repository, stops at the acknowledged-send boundary. */
public final class RelayAckBarrierMain {
    public static void main(String[] args) throws Exception {
        var source=new DriverManagerDataSource(System.getenv("DOCGRID_EVENT_DB_URL"),"docgrid_relay",
            System.getenv("DOCGRID_DB_RELAY_PASSWORD"));
        try(var publisher=new KafkaOutboxPublisher(System.getenv("DOCGRID_EVENT_KAFKA_BOOTSTRAP"),
                System.getenv("DOCGRID_EVENT_TOPIC"))){
            var relay=new OutboxRelay(new OutboxRepository(source,30),event->{
                publisher.publish(event);
                System.out.println("DG014_ACK_BEFORE_MARK "+event.eventId());
                System.out.flush();
                new CountDownLatch(1).await();
            });
            throw new AssertionError("Fault harness unexpectedly returned: "+relay.publishOne());
        }
    }
}
