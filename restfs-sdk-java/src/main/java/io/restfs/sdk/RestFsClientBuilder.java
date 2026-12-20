package io.restfs.sdk;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import java.net.URI;
import java.time.Duration;

public final class RestFsClientBuilder {
    String endpoint, appId, appSecret, bucket;
    String storage;
    CloseableHttpClient http;
    int partSize = 8 << 20, parallelism = 4, global = 16, retries = 3;
    long threshold = 16L << 20;
    Duration connect = Duration.ofSeconds(5), response = Duration.ofSeconds(60), merge = Duration.ofMinutes(10);

    public RestFsClientBuilder endpoint(String v) { endpoint = v.replaceFirst("/+$", ""); return this; }
    public RestFsClientBuilder appId(String v) { appId = v; return this; }
    public RestFsClientBuilder appSecret(String v) { appSecret = v; return this; }
    public RestFsClientBuilder defaultBucket(String v) { bucket = v; return this; }
    public RestFsClientBuilder defaultStorageId(String v) { storage = v; return this; }
    public RestFsClientBuilder partSize(int v) { partSize = v; return this; }
    public RestFsClientBuilder multipartThreshold(long v) { threshold = v; return this; }
    public RestFsClientBuilder parallelism(int v) { parallelism = v; return this; }
    public RestFsClientBuilder globalParallelism(int v) { global = v; return this; }
    public RestFsClientBuilder maxRetries(int v) { retries = v; return this; }
    public RestFsClientBuilder connectTimeout(Duration v) { connect = v; return this; }
    public RestFsClientBuilder responseTimeout(Duration v) { response = v; return this; }
    public RestFsClientBuilder mergeTimeout(Duration v) { merge = v; return this; }
    public RestFsClientBuilder httpClient(CloseableHttpClient v) { http = v; return this; }

    public RestFsClient build() {
        URI uri = URI.create(endpoint);
        if (uri.getHost() == null || !java.util.Set.of("http","https").contains(uri.getScheme())
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("Invalid RestFS endpoint");
        if (partSize < 1 || parallelism < 1 || global < 1 || retries < 0 || threshold < 1
                || connect.toMillis() < 1 || response.toMillis() < 1 || merge.toMillis() < 1)
            throw new IllegalArgumentException("Invalid client limits");
        return new RestFsClient(this);
    }
}
