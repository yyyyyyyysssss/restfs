package io.restfs.support;

import jakarta.servlet.*;
import org.apache.catalina.connector.*;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;
import java.io.IOException;

// Tomcat parses multipart directly from Coyote, bypassing servlet stream wrappers.
@Component
class IngressValve implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    @Override public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextValves(new ValveBase(true) {
            @Override public void invoke(Request request, Response response) throws IOException, ServletException {
                var input = request.getCoyoteRequest();
                var source = input.getInputBuffer();
                input.setInputBuffer(new org.apache.coyote.InputBuffer() {
                    public int available() { return source.available(); }
                    public int doRead(org.apache.tomcat.util.net.ApplicationBufferHandler handler) throws IOException {
                        int n = source.doRead(handler);
                        var b = Traffic.current();
                        if (b != null) b.pace(n,true);
                        return n;
                    }
                });
                try { getNext().invoke(request,response); }
                finally { input.setInputBuffer(source); }
            }
        });
    }
}
