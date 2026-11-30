package com.teambrain.documents.internal;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/*
 * DocumentChanged goes through the event publication registry (outbox) to the index queue and to
 * Kafka. A listener that failed (database busy, Kafka down) leaves its publication incomplete;
 * on its own the registry only retries those on restart. This retries them while running.
 * Listeners are idempotent, so retrying one that is merely slow does no harm.
 */
@Component
@ConditionalOnProperty(name = "teambrain.events.resubmit-enabled", havingValue = "true", matchIfMissing = true)
class EventResubmission {

    private static final Logger log = LoggerFactory.getLogger(EventResubmission.class);

    private final IncompleteEventPublications incomplete;
    private final Duration minAge;

    EventResubmission(IncompleteEventPublications incomplete,
            @Value("${teambrain.events.resubmit-older-than:PT5M}") Duration minAge) {
        this.incomplete = incomplete;
        this.minAge = minAge;
    }

    @Scheduled(fixedDelayString = "${teambrain.events.resubmit-interval:PT5M}",
            initialDelayString = "${teambrain.events.resubmit-interval:PT5M}")
    void resubmit() {
        try {
            incomplete.resubmitIncompletePublicationsOlderThan(minAge);
        } catch (RuntimeException e) {
            log.warn("Resubmitting incomplete event publications failed: {}", e.getClass().getSimpleName());
        }
    }
}
