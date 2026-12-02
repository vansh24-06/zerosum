package com.minipay.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Entry point. {@code @SpringBootApplication} turns on component scanning for this
 * package and below (so every {@code @Service}, {@code @Repository}, {@code @RestController}
 * becomes a bean) and auto-configuration (DataSource, Flyway, Tomcat... from the classpath).
 */
@SpringBootApplication
public class LedgerApplication {
    public static void main(String[] args) {
        SpringApplication.run(LedgerApplication.class, args);
    }
}
