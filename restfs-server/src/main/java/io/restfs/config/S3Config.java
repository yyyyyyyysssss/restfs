package io.restfs.config;

import lombok.Setter;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.http.apache5.ProxyConfiguration;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.URI;

@Setter
public class S3Config {
    private String endpoint = "";
    private String region = "us-east-1";
    private boolean pathStyle;
    private Boolean expectContinue;
    private Boolean useProxy;
    private String accessKey = "";
    private String secretKey = "";
    private String sessionToken = "";

    public S3Client s3Client() {
        var service = S3Configuration.builder()
                .pathStyleAccessEnabled(pathStyle)
                .chunkedEncodingEnabled(false);
        // Some S3-compatible endpoints and proxies drop PUT requests during the 100-continue handshake.
        if (expectContinue != null || !endpoint.isBlank()) {
            service.expectContinueEnabled(Boolean.TRUE.equals(expectContinue));
        }
        var builder = S3Client.builder()
                .region(Region.of(region))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .serviceConfiguration(service.build());
        URI target = endpoint.isBlank() ? null : URI.create(endpoint);
        if (target != null) builder.endpointOverride(target);
        if (Boolean.FALSE.equals(useProxy) || (useProxy == null && localEndpoint(target))) {
            builder.httpClientBuilder(Apache5HttpClient.builder().proxyConfiguration(ProxyConfiguration.builder()
                    .useSystemPropertyValues(false).useEnvironmentVariableValues(false).build()));
        }
        if (!accessKey.isBlank() || !secretKey.isBlank() || !sessionToken.isBlank()) {
            if (accessKey.isBlank() || secretKey.isBlank()) {
                throw new IllegalArgumentException("Configure both S3_ACCESS_KEY and S3_SECRET_KEY");
            }
            builder.credentialsProvider(credentials());
        }
        return builder.build();
    }

    private StaticCredentialsProvider credentials() {
        AwsCredentials credentials = sessionToken.isBlank()
                ? AwsBasicCredentials.create(accessKey, secretKey)
                : AwsSessionCredentials.create(accessKey, secretKey, sessionToken);
        return StaticCredentialsProvider.create(credentials);
    }

    public S3Presigner presigner(URI publicEndpoint) {
        return S3Presigner.builder().region(Region.of(region)).credentialsProvider(credentials())
                .endpointOverride(publicEndpoint)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle)
                        .checksumValidationEnabled(false).build())
                .build();
    }

    static boolean localEndpoint(URI target) {
        if (target == null || target.getHost() == null) return false;
        String host = target.getHost();
        if ("localhost".equalsIgnoreCase(host)) return true;
        // Do not resolve hostnames to decide proxy routing.
        if (!host.matches("[0-9.]+") && !host.startsWith("[")) return false;
        try {
            var ip = InetAddress.getByName(host);
            boolean ipv6Ula = ip instanceof java.net.Inet6Address && (ip.getAddress()[0] & 0xfe) == 0xfc;
            return ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ipv6Ula;
        } catch (UnknownHostException invalid) {
            return false;
        }
    }
}
