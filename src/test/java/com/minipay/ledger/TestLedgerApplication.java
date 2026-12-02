package com.minipay.ledger;

import org.springframework.boot.SpringApplication;

/**
 * Run the real app against a Testcontainers Postgres, no manual DB setup:
 * {@code ./mvnw spring-boot:test-run}
 */
public class TestLedgerApplication {
    public static void main(String[] args) {
        SpringApplication.from(LedgerApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(args);
    }
}
