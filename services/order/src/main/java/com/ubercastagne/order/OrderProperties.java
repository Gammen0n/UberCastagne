package com.ubercastagne.order;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;

@ConfigurationProperties("castagne.order")
record OrderProperties(URI catalogue, URI venues, URI payment, String callbackBase, int insuranceCents,
                       int feeBasisPoints, String clientRole, String refereeRole, String adminRole) {
    OrderProperties {
        if (insuranceCents < 0 || feeBasisPoints < 0 || feeBasisPoints > 10000) {
            throw new IllegalArgumentException("Invalid Order pricing configuration");
        }
    }
}
