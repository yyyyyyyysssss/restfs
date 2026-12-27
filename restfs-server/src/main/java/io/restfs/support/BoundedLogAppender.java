package io.restfs.support;

import ch.qos.logback.classic.AsyncAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.concurrent.atomic.LongAdder;

/** Count per-sink drops. The worker only drains the queue and never takes the producer lock. */
public final class BoundedLogAppender extends AsyncAppender {
    private static final LongAdder DROPPED = new LongAdder();

    public BoundedLogAppender() {
        setNeverBlock(true);
    }

    @Override protected synchronized void append(ILoggingEvent event) {
        if (getRemainingCapacity() == 0 || (isQueueBelowDiscardingThreshold() && isDiscardable(event))) {
            DROPPED.increment();
            return;
        }
        super.append(event);
    }

    static double dropped() { return DROPPED.sum(); }
}
