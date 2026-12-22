package com.codeforgelabs.docgrid.event;

import org.slf4j.LoggerFactory;

public final class OutboxRelay {
    private final OutboxRepository repository;
    private final Publisher publisher;
    @FunctionalInterface public interface Publisher { void publish(OutboxRepository.Event e) throws Exception; }
    public enum Outcome { EMPTY,PUBLISHED,RETRY,LEASE_LOST }
    public OutboxRelay(OutboxRepository repository,Publisher publisher) {
        this.repository=repository;this.publisher=publisher;
    }
    public Outcome publishOne() {
        var event=repository.claim();
        if(event.isEmpty()) return Outcome.EMPTY;
        try { publisher.publish(event.get()); }
        catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY; // ambiguous; leave lease to expire
        } catch(Exception failure) {
            LoggerFactory.getLogger(OutboxRelay.class).warn("Publication failed for event {}: {}",
                event.get().eventId(),failure.getClass().getSimpleName());
            return repository.retry(event.get())?Outcome.RETRY:Outcome.LEASE_LOST;
        }
        return repository.markPublished(event.get())?Outcome.PUBLISHED:Outcome.LEASE_LOST;
    }
}
