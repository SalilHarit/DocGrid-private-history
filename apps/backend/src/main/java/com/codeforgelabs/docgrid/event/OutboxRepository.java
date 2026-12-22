package com.codeforgelabs.docgrid.event;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A dedicated autocommit relay datasource: no DB lock is held across broker I/O. */
public final class OutboxRepository {
    private final JdbcTemplate jdbc;
    private final int leaseSeconds;
    public OutboxRepository(DataSource source,int leaseSeconds) {
        if(leaseSeconds<1 || leaseSeconds>300) throw new IllegalArgumentException("Invalid lease");
        jdbc=new JdbcTemplate(source); jdbc.setQueryTimeout(5); this.leaseSeconds=leaseSeconds;
    }
    public record Event(UUID eventId,UUID aggregateId,long aggregateVersion,String type,
            int schemaVersion,String producer,UUID correlationId,String payload,
            OffsetDateTime createdAt,UUID claimToken) {}
    public Optional<Event> claim() {
        requireNoTransaction();
        return jdbc.query("""
            WITH candidate AS (
                SELECT e.event_id FROM docgrid.outbox_event e
                WHERE e.published_at IS NULL AND e.next_attempt_at <= clock_timestamp()
                  AND (e.claim_until IS NULL OR e.claim_until <= clock_timestamp())
                  AND NOT EXISTS (
                    SELECT 1 FROM docgrid.outbox_event prior
                    WHERE prior.aggregate_id=e.aggregate_id
                      AND prior.aggregate_version<e.aggregate_version AND prior.published_at IS NULL)
                ORDER BY e.created_at,e.event_id LIMIT 1 FOR UPDATE OF e SKIP LOCKED
            )
            UPDATE docgrid.outbox_event e
            SET claim_token=?,claim_until=clock_timestamp()+(?*interval '1 second'),
                delivery_attempts=delivery_attempts+1
            FROM candidate WHERE e.event_id=candidate.event_id
            RETURNING e.event_id,e.aggregate_id,e.aggregate_version,e.type,e.schema_version,
                e.producer,e.correlation_id,e.payload::text AS payload,e.created_at,e.claim_token
            """,(r,n)->new Event(r.getObject("event_id",UUID.class),r.getObject("aggregate_id",UUID.class),
                r.getLong("aggregate_version"),r.getString("type"),r.getInt("schema_version"),
                r.getString("producer"),r.getObject("correlation_id",UUID.class),r.getString("payload"),
                r.getObject("created_at",OffsetDateTime.class),r.getObject("claim_token",UUID.class)),
                UUID.randomUUID(),leaseSeconds).stream().findFirst();
    }
    public boolean markPublished(Event event) {
        requireNoTransaction();
        return jdbc.update("""
            UPDATE docgrid.outbox_event SET published_at=GREATEST(created_at,clock_timestamp()),
                claim_token=NULL,claim_until=NULL
            WHERE event_id=? AND claim_token=? AND published_at IS NULL AND claim_until>clock_timestamp()
            """,event.eventId(),event.claimToken())==1;
    }
    public boolean retry(Event event) {
        requireNoTransaction();
        return jdbc.update("""
            UPDATE docgrid.outbox_event SET claim_token=NULL,claim_until=NULL,
                next_attempt_at=clock_timestamp()+(LEAST(60,power(2,LEAST(delivery_attempts,6)))*interval '1 second')
            WHERE event_id=? AND claim_token=? AND published_at IS NULL AND claim_until>clock_timestamp()
            """,event.eventId(),event.claimToken())==1;
    }
    private static void requireNoTransaction() {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Relay requires no active transaction");
    }
}
