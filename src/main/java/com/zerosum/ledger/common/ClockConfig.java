package com.zerosum.ledger.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * "What time is it?" as a bean. Code that asks the injected {@link Clock} instead of calling
 * {@code Instant.now()} can be tested with a clock the test moves forward by hand: no sleeping,
 * no flaky timing. Tests replace this bean with a {@code @Primary} one.
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
