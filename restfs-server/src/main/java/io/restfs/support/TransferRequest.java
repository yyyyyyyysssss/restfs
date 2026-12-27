package io.restfs.support;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Collection;

/** Attach before startAsync returns so even an immediately completed task is observed. */
final class TransferRequest extends HttpServletRequestWrapper {
    private final AsyncListener listener;
    boolean async;
    private ServletInputStream input;

    TransferRequest(HttpServletRequest request, AsyncListener listener) {
        super(request);
        this.listener = listener;
    }

    private AsyncContext observe(AsyncContext context) {
        if (!async) context.addListener(listener);
        async = true;
        return context;
    }

    @Override public AsyncContext startAsync() { return observe(super.startAsync()); }
    @Override public AsyncContext startAsync(ServletRequest req, ServletResponse res) {
        return observe(super.startAsync(req, res));
    }

    // Servlet containers parse multipart bodies directly, bypassing getInputStream().
    @Override public Collection<Part> getParts() throws IOException, ServletException {
        var parts = super.getParts();
        var ctx = (RequestLog) getAttribute(RequestLog.ATTRIBUTE);
        ctx.bytesIn = parts.stream().filter(part -> part.getSubmittedFileName() != null)
                .mapToLong(Part::getSize).sum();
        return parts;
    }

    @Override public ServletInputStream getInputStream() throws IOException {
        if (input != null) return input;
        var source = super.getInputStream();
        var ctx = (RequestLog) getAttribute(RequestLog.ATTRIBUTE);
        ctx.bytesIn = 0;
        input = new ServletInputStream() {
            @Override public int read() throws IOException {
                int b = source.read();
                if (b >= 0) ctx.bytesIn++;
                return b;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = source.read(b, off, len);
                if (n > 0) ctx.bytesIn += n;
                return n;
            }
            @Override public boolean isFinished() { return source.isFinished(); }
            @Override public boolean isReady() { return source.isReady(); }
            @Override public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
            @Override public void close() throws IOException { source.close(); }
        };
        return input;
    }
}
