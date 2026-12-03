package com.ubercastagne.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Instant;
import java.util.Date;
import java.util.List;

public final class BackendClient {
    private final RestClient client;
    private final String subject;
    private final String secret;

    public BackendClient(RestClient client, String subject, String secret) {
        this.client = client;
        this.subject = subject;
        this.secret = secret;
    }

    public RestClient.RequestHeadersSpec<?> get(URI uri) {
        return client.get().uri(uri).headers(headers -> headers.setBearerAuth(token()));
    }

    public RestClient.RequestHeadersSpec<?> post(URI uri, String key, Object content, String correlation) {
        var request = client.post().uri(uri).headers(headers -> {
            headers.setBearerAuth(token());
            if (key != null) headers.set("Idempotency-Key", key);
            if (correlation != null) headers.set("X-Correlation-Id", correlation);
        });
        return content == null ? request : request.contentType(MediaType.APPLICATION_JSON).body(content);
    }

    private String token() {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer("ubercastagne-internal").subject(subject)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(120)))
                .claim("roles", List.of("service")).build();
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            token.sign(new MACSigner(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return token.serialize();
        } catch (JOSEException exception) {
            throw new IllegalStateException("Cannot sign internal token", exception);
        }
    }
}
