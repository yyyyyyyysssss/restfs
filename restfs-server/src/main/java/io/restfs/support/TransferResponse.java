package io.restfs.support;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;

final class TransferResponse extends HttpServletResponseWrapper {
    private final RequestLog ctx;
    private ServletOutputStream output;

    TransferResponse(HttpServletResponse response, RequestLog ctx) {
        super(response);
        this.ctx = ctx;
    }

    @Override public void reset() {
        super.reset();
        setHeader(RequestLogFilter.HEADER, ctx.rid);
        output = null;
        ctx.bytesOut = ctx.firstByteMs = -1;
    }

    @Override public void resetBuffer() {
        super.resetBuffer();
        ctx.bytesOut = output == null ? -1 : 0;
        ctx.firstByteMs = -1;
    }

    @Override public ServletOutputStream getOutputStream() throws IOException {
        if (output != null) return output;
        var target = super.getOutputStream();
        ctx.bytesOut = 0;
        output = new ServletOutputStream() {
            private void wrote(int n) {
                if (n > 0 && ctx.bytesOut == 0) ctx.firstByteMs = ctx.elapsed();
                ctx.bytesOut += n;
            }
            @Override public void write(int b) throws IOException {
                try { if (ctx.budget != null) ctx.budget.pace(1,false); target.write(b); wrote(1); }
                catch (IOException ex) { ctx.interruption = "client_disconnect"; throw ex; }
            }
            @Override public void write(byte[] b, int start, int len) throws IOException {
                try {
                    while (len > 0) {
                        int n = ctx.budget == null ? len : Math.min(len, ctx.budget.batch);
                        if (ctx.budget != null) ctx.budget.pace(n,false);
                        target.write(b,start,n);
                        wrote(n);
                        start += n;
                        len -= n;
                    }
                }
                catch (IOException ex) { ctx.interruption = "client_disconnect"; throw ex; }
            }
            @Override public void flush() throws IOException { target.flush(); }
            @Override public void close() throws IOException { target.close(); }
            @Override public boolean isReady() { return target.isReady(); }
            @Override public void setWriteListener(WriteListener listener) { target.setWriteListener(listener); }
        };
        return output;
    }
}
