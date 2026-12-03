package com.ubercastagne.catalogue;

import com.ubercastagne.readapi.ReadApiErrors;
import com.ubercastagne.security.CastagneSecurity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Import({ReadApiErrors.class, CastagneSecurity.class})
public class CatalogueApplication {
    public static void main(String[] args) {
        SpringApplication.run(CatalogueApplication.class, args);
    }
}
