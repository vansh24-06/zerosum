package com.minipay.ledger;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Starts a real, throwaway Postgres in Docker for tests. {@code @ServiceConnection}
 * tells Spring Boot to point the DataSource at this container (overriding the URL in
 * application.yaml). Spring caches the test context, so all test classes that use the
 * same configuration share ONE container per test run.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer("postgres:16-alpine");
    }
}
