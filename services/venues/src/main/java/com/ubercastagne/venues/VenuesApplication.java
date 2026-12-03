package com.ubercastagne.venues;

import com.ubercastagne.readapi.ReadApiErrors;
import com.ubercastagne.security.CastagneSecurity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Import({ReadApiErrors.class, CastagneSecurity.class})
public class VenuesApplication {
    public static void main(String[] args) {
        SpringApplication.run(VenuesApplication.class, args);
    }
}
