package com.ubercastagne.payment.config;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * The token this service presents on its callbacks. With an identity provider in the stack, this becomes a
 * client-credentials request; nothing else changes.
 */
@Component
public class ServiceTokens {

    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private static final Duration RENEW_BEFORE = Duration.ofMinutes(1);

    private final PaymentProperties properties;
    private String token;
    private Instant expiresAt = Instant.EPOCH;

    public ServiceTokens(PaymentProperties properties) {
        this.properties = properties;
    }

    public synchronized String current() {
        Instant now = Instant.now();
        if (now.isAfter(expiresAt.minus(RENEW_BEFORE))) {
            expiresAt = now.plus(LIFETIME);
            token = sign(now);
        }
        return token;
    }

    private String sign(Instant now) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(properties.security().issuer())
                .subject("payment")
                .claim("roles", List.of(SecurityConfig.SERVICE_ROLE))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expiresAt))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(new MACSigner(SecurityConfig.signingKey(properties)));
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign the service token", e);
        }
        return jwt.serialize();
    }
}
