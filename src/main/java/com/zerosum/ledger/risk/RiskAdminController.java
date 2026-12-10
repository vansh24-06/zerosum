package com.zerosum.ledger.risk;

import com.zerosum.ledger.common.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Risk administration. Everything under {@code /admin} is admin-only (see SecurityConfig). */
@RestController
@RequestMapping("/admin")
public class RiskAdminController {

    private final RiskService risk;

    public RiskAdminController(RiskService risk) {
        this.risk = risk;
    }

    /** Refused transfers, newest first, a page at a time ({@link Page}). */
    @GetMapping("/risk-decisions")
    public Page<RiskDecision, Long> decisions(@RequestParam(required = false) Long cursor,
                                              @RequestParam(defaultValue = "" + Page.DEFAULT_LIMIT) int limit) {
        Page.requireValidLimit(limit);
        Page.requireValidIdCursor(cursor);
        return risk.decisions(cursor, limit);
    }
}
