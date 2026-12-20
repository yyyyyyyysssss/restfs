package io.restfs.support;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Stop taking new work before Spring tears down the storage and database pools. */
@Component
@RequiredArgsConstructor
public final class Maintenance {
    private final MeterRegistry meters;
    private volatile boolean stopping;

    @EventListener(ContextClosedEvent.class)
    public void stop() { stopping = true; }

    public boolean stopping() { return stopping; }

    public void count(String job, String outcome) {
        meters.counter("restfs.maintenance", "task", job, "outcome", outcome).increment();
    }
}
