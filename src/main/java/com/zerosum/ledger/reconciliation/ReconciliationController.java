package com.zerosum.ledger.reconciliation;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

@RestController
@RequestMapping("/reconciliations/{date}")
public class ReconciliationController {

    private final ReconciliationService service;
    private final SettlementFileGenerator generator;

    public ReconciliationController(ReconciliationService service, SettlementFileGenerator generator) {
        this.service = service;
        this.generator = generator;
    }

    /** Stands in for the other bank's delivery: writes (or replaces) the day's file. */
    @PostMapping("/simulated-file")
    public SettlementFileGenerator.Generated simulate(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(defaultValue = "0") int missingInFile,
            @RequestParam(defaultValue = "0") int missingInLedger,
            @RequestParam(defaultValue = "0") int wrongAmounts,
            @RequestParam(defaultValue = "0") int duplicates,
            @RequestParam(defaultValue = "1") long seed) {
        return generator.generate(date,
                new SettlementFileGenerator.Errors(missingInFile, missingInLedger, wrongAmounts, duplicates), seed);
    }

    @PostMapping
    public ReconciliationReport run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.run(date);
    }

    @GetMapping
    public ReconciliationReport get(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.report(date);
    }
}
