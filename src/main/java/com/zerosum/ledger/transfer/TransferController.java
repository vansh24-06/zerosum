package com.zerosum.ledger.transfer;

import com.zerosum.ledger.common.Page;
import com.zerosum.ledger.security.AccessGuard;
import com.zerosum.ledger.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Creating needs a token for the payer's owner; complete/fail/reverse are admin-only (see SecurityConfig).
 * Reading: the payer's or payee's owner, or an admin.
 */
@RestController
@RequestMapping("/transfers")
public class TransferController {

    private final TransferService service;
    private final AccessGuard guard;

    public TransferController(TransferService service, AccessGuard guard) {
        this.service = service;
        this.guard = guard;
    }

    /** {@code hold} is optional; true starts the transfer as PENDING. */
    public record TransferRequest(@NotNull Long fromAccountId, @NotNull Long toAccountId,
                                  @Positive long amountPaise, @NotBlank @Size(max = 200) String description,
                                  Boolean hold) {
    }

    public record ReasonRequest(@NotBlank @Size(max = 200) String reason) {
    }

    /** 201 for a new transfer; 200 plus {@code Idempotency-Replayed: true} for a retry of a successful one. */
    @PostMapping
    public ResponseEntity<Transfer> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @Valid @RequestBody TransferRequest req, Authentication auth) {
        Caller caller = Caller.of(auth);
        guard.requireCanSpendFrom(caller, req.fromAccountId());
        // The key is scoped to the caller: another user's identical key is a different key.
        TransferService.Result result = service.transfer(caller.userId(), idempotencyKey, new TransferCommand(
                req.fromAccountId(), req.toAccountId(), req.amountPaise(), req.description(),
                Boolean.TRUE.equals(req.hold())));
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.transfer());
    }

    @PostMapping("/{id}/complete")
    public Transfer complete(@PathVariable long id) {
        return service.complete(id);
    }

    @PostMapping("/{id}/fail")
    public Transfer fail(@PathVariable long id, @Valid @RequestBody ReasonRequest req) {
        return service.fail(id, req.reason());
    }

    @PostMapping("/{id}/reverse")
    public Transfer reverse(@PathVariable long id, @Valid @RequestBody ReasonRequest req) {
        return service.reverse(id, req.reason());
    }

    /**
     * Transfers newest first, a page at a time ({@link Page}). Users see those they pay or receive; admins
     * see all. Optional filters: {@code accountId} (must be readable by the caller) and {@code status}.
     */
    @GetMapping
    public Page<Transfer, Long> list(@RequestParam(required = false) Long accountId,
                                     @RequestParam(required = false) TransferStatus status,
                                     @RequestParam(required = false) Long cursor,
                                     @RequestParam(defaultValue = "" + Page.DEFAULT_LIMIT) int limit,
                                     Authentication auth) {
        Caller caller = Caller.of(auth);
        if (accountId != null) {
            guard.requireCanRead(caller, accountId); // 404 if it doesn't exist, 403 if it isn't yours
        }
        Page.requireValidLimit(limit);
        Page.requireValidIdCursor(cursor);
        return service.list(caller.admin() ? null : caller.userId(), accountId, status, cursor, limit);
    }

    @GetMapping("/{id}")
    public Transfer get(@PathVariable long id, Authentication auth) {
        Transfer t = service.get(id);
        guard.requireCanRead(Caller.of(auth), t);
        return t;
    }

    @GetMapping("/{id}/events")
    public List<TransferEvent> events(@PathVariable long id, Authentication auth) {
        guard.requireCanRead(Caller.of(auth), service.get(id));
        return service.events(id);
    }
}
