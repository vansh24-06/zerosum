package com.zerosum.ledger.risk;

import com.zerosum.ledger.common.Page;
import com.zerosum.ledger.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Risk administration. Everything under {@code /admin} is admin-only (see SecurityConfig). Every switch change
 * needs a reason and is recorded with the admin's user id (from their token, never from the request body).
 */
@RestController
@RequestMapping("/admin")
public class RiskAdminController {

    private final RiskService risk;
    private final KillSwitchService switches;

    public RiskAdminController(RiskService risk, KillSwitchService switches) {
        this.risk = risk;
        this.switches = switches;
    }

    public record ReasonRequest(@NotBlank @Size(max = 200) String reason) {
    }

    /** Refused transfers, newest first, a page at a time ({@link Page}). */
    @GetMapping("/risk-decisions")
    public Page<RiskDecision, Long> decisions(@RequestParam(required = false) Long cursor,
                                              @RequestParam(defaultValue = "" + Page.DEFAULT_LIMIT) int limit) {
        Page.requireValidLimit(limit);
        Page.requireValidIdCursor(cursor);
        return risk.decisions(cursor, limit);
    }

    /** Whether all transfers are paused, and which wallets are frozen (with who, when and why). */
    @GetMapping("/risk/status")
    public KillSwitchService.Status status() {
        return switches.status();
    }

    @PostMapping("/wallets/{id}/freeze")
    public KillSwitchService.SwitchState freeze(@PathVariable long id, @Valid @RequestBody ReasonRequest req,
                                                Authentication auth) {
        return switches.setFrozen(Caller.of(auth).userId(), id, true, req.reason());
    }

    @PostMapping("/wallets/{id}/unfreeze")
    public KillSwitchService.SwitchState unfreeze(@PathVariable long id, @Valid @RequestBody ReasonRequest req,
                                                  Authentication auth) {
        return switches.setFrozen(Caller.of(auth).userId(), id, false, req.reason());
    }

    @PostMapping("/transfers/pause")
    public KillSwitchService.SwitchState pause(@Valid @RequestBody ReasonRequest req, Authentication auth) {
        return switches.setPaused(Caller.of(auth).userId(), true, req.reason());
    }

    @PostMapping("/transfers/resume")
    public KillSwitchService.SwitchState resume(@Valid @RequestBody ReasonRequest req, Authentication auth) {
        return switches.setPaused(Caller.of(auth).userId(), false, req.reason());
    }
}
