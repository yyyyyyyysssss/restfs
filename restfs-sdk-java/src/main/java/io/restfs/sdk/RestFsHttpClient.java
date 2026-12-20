package io.restfs.sdk;

import com.fasterxml.jackson.databind.*;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.*;
import org.apache.hc.client5.http.impl.classic.*;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.*;
import org.apache.hc.core5.http.io.entity.*;
import org.apache.hc.core5.util.Timeout;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

final class RestFsHttpClient implements Closeable {
    static final ObjectMapper JSON = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final CloseableHttpClient http;
    private final boolean owned;
    private final TokenSigner signer;
    private final String api;
    private final int retries;
    private final RequestConfig config;

    RestFsHttpClient(RestFsClientBuilder b, TokenSigner signer) {
        api = b.endpoint + "/api/v1";
        this.signer = signer;
        retries = b.retries;
        owned = b.http == null;
        config = RequestConfig.custom().setRedirectsEnabled(false)
                .setConnectionRequestTimeout(Timeout.ofSeconds(5)).setResponseTimeout(Timeout.of(b.response)).build();
        if (owned) {
            var pool = PoolingHttpClientConnectionManagerBuilder.create()
                    .setMaxConnTotal(100).setMaxConnPerRoute(50)
                    .setDefaultConnectionConfig(ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.of(b.connect)).build()).build();
            http = HttpClients.custom().setConnectionManager(pool).disableAutomaticRetries()
                    .disableCookieManagement().disableRedirectHandling().build();
        } else http = b.http;
    }

    static HttpEntity json(Object body) {
        try {
            return new ByteArrayEntity(JSON.writeValueAsBytes(body), ContentType.APPLICATION_JSON);
        } catch (IOException e) { throw new RestFsException(e); }
    }

    <T> T request(String method, String path, Object body, Class<T> type) {
        return send(method, path, Map.of(), () -> body == null ? null : json(body), true, type);
    }

    <T> T send(String method, String path, Map<String,String> headers, Supplier<HttpEntity> entity,
               boolean repeatable, Class<T> type) {
        try (var response = open(method, path, headers, entity, repeatable)) {
            if (type == Void.class) return null;
            return JSON.readValue(response.getEntity().getContent(), type);
        } catch (IOException ex) { throw new RestFsException(ex); }
    }

    ClassicHttpResponse open(String method, String path, Map<String,String> headers,
                             Supplier<HttpEntity> entity, boolean repeatable) {
        boolean refreshed = false;
        for (int attempt = 0; ; attempt++) {
            var req = new HttpUriRequestBase(method, URI.create(api + path));
            req.setConfig(config);
            String token = signer.app();
            req.setHeader("Authorization", "Bearer " + token);
            headers.forEach(req::setHeader);
            req.setEntity(entity.get());
            long delay = ThreadLocalRandom.current().nextLong(250, 501) << Math.min(attempt, 6);
            try {
                var res = http.executeOpen(null, req, null);
                int status = res.getCode();
                if (status >= 200 && status < 300) return res;
                try (res) {
                    if (repeatable && status == 401 && !refreshed) {
                        refreshed = true;
                        signer.invalidate(token);
                        continue;
                    }
                    boolean retry = status == 429 || status == 502 || status == 503 || status == 504;
                    if (!repeatable || !retry || attempt >= retries) {
                        JsonNode error = JSON.createObjectNode();
                        if (res.getEntity() != null) {
                            try { error = JSON.readTree(res.getEntity().getContent().readNBytes(16384)); }
                            catch (IOException ignored) { /* Non-JSON gateway response */ }
                        }
                        throw new RestFsException(status, error.path("code").asText("HTTP_" + status),
                                error.path("message").asText("HTTP " + status), null, null);
                    }
                    var after = res.getFirstHeader("Retry-After");
                    if (after != null && after.getValue().matches("[0-9]{1,6}"))
                        delay = Math.max(delay, Long.parseLong(after.getValue()) * 1000);
                }
            } catch (IOException ex) {
                if (!repeatable || attempt >= retries || Thread.currentThread().isInterrupted())
                    throw new RestFsException(ex);
            }
            sleep(delay);
        }
    }

    static void sleep(long delay) {
        try { Thread.sleep(delay); }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException();
        }
    }

    @Override public void close() throws IOException { if (owned) http.close(); }
}
