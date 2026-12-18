package com.corebank;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

// @EnableScheduling runs the @Scheduled jobs: the outbox relay and backlog monitor, interest, hold
// expiry, scheduled transfers, the ledger check and retention.
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class CorebankApplication {

    public static void main(String[] args) {
        SpringApplication.run(CorebankApplication.class, args);
    }
}
