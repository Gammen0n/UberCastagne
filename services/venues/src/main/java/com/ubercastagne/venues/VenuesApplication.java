package com.ubercastagne.venues;

import com.ubercastagne.readapi.ReadApiErrors;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import(ReadApiErrors.class)
public class VenuesApplication {
    public static void main(String[] args) {
        SpringApplication.run(VenuesApplication.class, args);
    }
}
