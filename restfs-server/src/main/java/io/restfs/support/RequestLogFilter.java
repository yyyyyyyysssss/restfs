package io.restfs.support;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Order(-120)
public class RequestLogFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Request-Id";
    @org.springframework.beans.factory.annotation.Autowired
    private Traffic traffic;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final double sample;
    private final int limit;
    private final ConcurrentHashMap<String, AtomicLong> denials = new ConcurrentHashMap<>();

    public RequestLogFilter(MeterRegistry meters, @Value("${restfs.logging.access.enabled:true}") boolean enabled,
                            @Value("${restfs.logging.access.sample-rate:1}") double sample,
                            @Value("${restfs.logging.access.denials-per-minute:10}") int limit) {
        if (!(sample >= 0 && sample <= 1) || limit < 1) throw new IllegalArgumentException("Invalid access log limits");
        this.meters = meters;
        io.micrometer.core.instrument.FunctionCounter.builder("restfs.log.dropped", BoundedLogAppender.class,
                ignored -> BoundedLogAppender.dropped()).register(meters);
        this.enabled = enabled;
        this.sample = sample;
        this.limit = limit;
    }

    @Bean
    static TaskDecorator requestLogDecorator() {
        return task -> {
            var captured = RequestLog.current();
            return () -> {
                var restore = RequestLog.bind(captured);
                try { task.run(); } finally { restore.run(); }
            };
        };
    }

    @Override protected boolean shouldNotFilterAsyncDispatch() { return false; }
    @Override protected boolean shouldNotFilterErrorDispatch() { return false; }

    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        var ctx = (RequestLog) req.getAttribute(RequestLog.ATTRIBUTE);
        if (ctx == null) {
            ctx = new RequestLog(req);
            if (traffic != null) ctx.budget = traffic.new Budget();
            req.setAttribute(RequestLog.ATTRIBUTE, ctx);
            res.setHeader(HEADER, ctx.rid);
        }
        var restore = RequestLog.bind(ctx);
        try {
            if (req.getDispatcherType() != DispatcherType.REQUEST) {
                chain.doFilter(req, res);
                return;
            }
            var listener = new Completion(ctx, req, res);
            var request = new TransferRequest(req, listener);
            try {
                chain.doFilter(request, new TransferResponse(res, ctx));
            } catch (IOException | ServletException | RuntimeException | Error ex) {
                listener.failed(ex);
                throw ex;
            } finally {
                if (!request.async) listener.complete();
            }
        } finally { restore.run(); }
    }

    private final class Completion implements AsyncListener {
        final RequestLog ctx;
        final HttpServletRequest req;
        final HttpServletResponse res;
        boolean failed;

        Completion(RequestLog ctx, HttpServletRequest req, HttpServletResponse res) {
            this.ctx = ctx;
            this.req = req;
            this.res = res;
        }

        void failed(Throwable ex) {
            failed = true;
            if (ex != null) ctx.error = RequestLog.diagnostic(ex);
            if (res.isCommitted() && ctx.interruption == null) ctx.interruption = "stream_error";
        }

        void complete() {
            if (!ctx.finished.compareAndSet(false, true)) return;
            if (ctx.budget != null) ctx.budget.close();
            int status = res.getStatus();
            if (failed && !res.isCommitted() && status < 400) status = 500;
            recordRequest(ctx, req, status);
        }

        @Override public void onComplete(AsyncEvent event) {
            var restore = RequestLog.bind(ctx);
            try { complete(); } finally { restore.run(); }
        }
        @Override public void onError(AsyncEvent event) { failed(event.getThrowable()); }
        @Override public void onTimeout(AsyncEvent event) { ctx.interruption = "timeout"; }
        @Override public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
    }

    private void recordRequest(RequestLog ctx, HttpServletRequest req, int status) {
        long elapsed = ctx.elapsed();
        String outcome = ctx.outcome(status);
        meters.counter("restfs.requests", "protocol", ctx.protocol, "outcome", outcome).increment();
        if (!enabled && status < 500 && ctx.interruption == null) return;
        var log = LoggerFactory.getLogger("io.restfs.access." + ctx.protocol);
        Level level = switch (outcome) {
            case "failed" -> status == 501 ? Level.INFO : Level.ERROR;
            case "denied", "partial" -> Level.WARN;
            case "interrupted" -> "client_disconnect".equals(ctx.interruption) ? Level.DEBUG : Level.WARN;
            case "challenge" -> Level.DEBUG;
            default -> status == 206 ? Level.DEBUG : Level.INFO;
        };
        if (outcome.equals("success")) {
            if (ctx.route.equals("health") || ctx.route.equals("static")) return;
            if (elapsed < 1000 && ThreadLocalRandom.current().nextDouble() >= sample) return;
        }
        if (outcome.equals("denied")) {
            String key = ctx.protocol + "." + ctx.route + "." + (ctx.reason == null ? status : ctx.reason);
            if (denials.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet() > limit) return;
        }
        if (log.isEnabledForLevel(level)) log.atLevel(level).log(ctx.summary(req, status, outcome, elapsed));
    }

    @Scheduled(fixedDelay = 60000)
    void reportSuppressed() {
        denials.forEach((key, count) -> {
            long suppressed = count.getAndSet(0) - limit;
            if (suppressed > 0) LoggerFactory.getLogger(RequestLogFilter.class)
                    .warn("http.suppressed group={} suppressedCount={}", key, suppressed);
        });
    }
}
