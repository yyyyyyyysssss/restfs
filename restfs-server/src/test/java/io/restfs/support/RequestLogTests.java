package io.restfs.support;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.restfs.api.ErrorHandler;
import io.restfs.storage.StorageException;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.*;

import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class RequestLogTests {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RequestLogFilter filter = new RequestLogFilter(meters, true, 1, 1);
    private final Logger logger = (Logger) LoggerFactory.getLogger("io.restfs.access.http");
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/signed/private-token");
    private final MockHttpServletResponse res = new MockHttpServletResponse();

    @BeforeEach void start() {
        events.start();
        logger.addAppender(events);
        req.setAsyncSupported(true);
        req.addHeader("Authorization", "Bearer test-secret");
        req.addHeader("Cookie", "test-cookie");
        req.setQueryString("sig=query-secret");
        req.addHeader("X-Request-Id", "client-supplied");
    }

    @AfterEach void stop() {
        logger.detachAppender(events);
        events.stop();
        meters.close();
    }

    @Test void resetPreservesIdAndDoesNotLeakThrowableOrUrl() throws Exception {
        filter.doFilter(req, res, (request, response) -> {
            response.setContentType("video/mp4");
            response.getOutputStream().write(1);
            var http = (HttpServletResponse) response;
            var ex = new StorageException(new IllegalArgumentException("https://example/path?sig=secret\r\nFAKE"));
            var result = new ErrorHandler().handle(ex, http);
            http.setStatus(result.getStatusCode().value());
            assertEquals(http.getHeader("X-Request-Id"), MDC.get("rid"));
        });
        assertNull(MDC.get("rid"));
        var rid = UUID.fromString(res.getHeader("X-Request-Id"));
        assertEquals(1, events.list.size());
        var line = events.list.getFirst().getFormattedMessage();
        assertTrue(line.contains("rid=" + rid));
        assertTrue(line.contains("status=503"));
        assertTrue(line.contains("reason=BACKEND_UNAVAILABLE"));
        assertTrue(line.contains("StorageException/IllegalArgumentException"));
        for (var forbidden : new String[]{"secret","client-supplied","private-token","test-cookie","FAKE","https:", "bytesOut=1"})
            assertFalse(line.contains(forbidden), line);
    }

    @Test void asyncCompletionAndContextAreNotDuplicated() throws Exception {
        try (var worker = Executors.newSingleThreadExecutor()) {
            filter.doFilter(req, res, (request, response) -> {
                request.startAsync(request, response);
                var task = RequestLogFilter.requestLogDecorator().decorate(() -> {
                    assertEquals(res.getHeader("X-Request-Id"), MDC.get("rid"));
                    RequestLog.storage("LOCAL", "test");
                });
                CompletableFuture.runAsync(task, worker).join();
                response.getOutputStream().write(new byte[73]);
            });
            assertNull(worker.submit(() -> MDC.get("rid")).get());
            assertTrue(events.list.isEmpty());
            var context = (MockAsyncContext) req.getAsyncContext();
            var listener = context.getListeners().getFirst();
            var event = new AsyncEvent(context);
            listener.onTimeout(event);
            listener.onComplete(event);
            listener.onComplete(event);
            assertEquals(1, events.list.size());
            String line = events.list.getFirst().getFormattedMessage();
            assertTrue(line.contains("outcome=interrupted"));
            assertTrue(line.contains("bytesOut=73"));
            assertTrue(line.contains("backend=LOCAL"));
        }
    }

    @Test void denialLimitDoesNotHideMetricsOrAffectOtherRequests() throws Exception {
        for (int i = 0; i < 2; i++) {
            filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/files/" + i),
                    new MockHttpServletResponse(), (r, s) -> ((HttpServletResponse) s).setStatus(401));
        }
        assertEquals(1, events.list.size());
        assertEquals(2, meters.get("restfs.requests").tag("outcome","denied").counter().count());
        filter.reportSuppressed();
        filter.doFilter(req, res, (r, s) -> ((HttpServletResponse) s).setStatus(401));
        assertEquals(2, events.list.size());
    }

    @Test void samplingOnlyDropsSuccesses() throws Exception {
        var sampled = new RequestLogFilter(new SimpleMeterRegistry(), true, 0, 10);
        sampled.doFilter(req, res, (r,s) -> {});
        assertTrue(events.list.isEmpty());
        sampled.doFilter(new MockHttpServletRequest("DELETE", "/api/v1/files/test"), new MockHttpServletResponse(),
                (r,s) -> { ((HttpServletResponse) s).setStatus(207); RequestLog.partial(2); });
        assertTrue(events.list.getFirst().getFormattedMessage().contains("failedItems=2"));
    }

    @Test void boundedQueueReservesCapacityAndCountsDrops() throws Exception {
        var gate = new CountDownLatch(1);
        var sinkEntered = new CountDownLatch(1);
        var sink = new ListAppender<ILoggingEvent>() {
            @Override protected void append(ILoggingEvent event) {
                sinkEntered.countDown();
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                super.append(event);
            }
        };
        sink.start();
        var queue = new BoundedLogAppender();
        queue.setContext(logger.getLoggerContext());
        queue.setQueueSize(4);
        queue.setDiscardingThreshold(2);
        queue.addAppender(sink);
        queue.start();
        try {
            double before = BoundedLogAppender.dropped();
            filter.doFilter(req, res, (r,s) -> {});
            var info = events.list.getFirst();
            queue.doAppend(info);
            assertTrue(sinkEntered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 8; i++) queue.doAppend(info);
            assertEquals(1, queue.getRemainingCapacity());
            assertEquals(before + 5, BoundedLogAppender.dropped());
        } finally { gate.countDown(); queue.stop(); }
    }
}
