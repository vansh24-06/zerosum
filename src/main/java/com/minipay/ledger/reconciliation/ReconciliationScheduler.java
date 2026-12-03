package com.minipay.ledger.reconciliation;

import com.minipay.ledger.common.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.LocalDate;

/** Reconciles yesterday, once a day. A missed or failed day can be rerun over HTTP. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "ledger.reconciliation.enabled", matchIfMissing = true)
public class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconciliationService service;

    public ReconciliationScheduler(ReconciliationService service) {
        this.service = service;
    }

    @Scheduled(cron = "${ledger.reconciliation.cron:0 0 2 * * *}", zone = BusinessDay.ZONE_NAME)
    void run() {
        LocalDate yesterday = BusinessDay.today().minusDays(1);
        try {
            ReconciliationReport report = service.run(yesterday);
            log.info("Reconciled {}: {} matched, {} exceptions", yesterday, report.matches().size(),
                    report.exceptions().size());
        } catch (NotFoundException | BadSettlementFileException e) {
            log.error("Could not reconcile {}: {}", yesterday, e.getMessage());
        }
    }
}
