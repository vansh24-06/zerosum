package com.zerosum.ledger.reconciliation;

import com.zerosum.ledger.common.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * Reconciled days, newest first, a page at a time ({@link Page}); the cursor is a business date
 * ({@code ?cursor=2026-12-08} lists the days before it). Admin-only, like everything under
 * /reconciliations (see SecurityConfig). Its own class because {@link ReconciliationController} is mapped
 * to {@code /reconciliations/{date}}.
 */
@RestController
@RequestMapping("/reconciliations")
public class ReconciliationListController {

    private final ReconciliationService service;

    public ReconciliationListController(ReconciliationService service) {
        this.service = service;
    }

    @GetMapping
    public Page<ReconciliationSummary, LocalDate> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate cursor,
            @RequestParam(defaultValue = "" + Page.DEFAULT_LIMIT) int limit) {
        Page.requireValidLimit(limit);
        return service.list(cursor, limit);
    }
}
