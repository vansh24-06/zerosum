package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.BadRequestException;
import com.zerosum.ledger.common.Direction;
import com.zerosum.ledger.security.AccessGuard;
import com.zerosum.ledger.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Low-level, trusted posting API (top-ups, fees, adjustments): no overdraft check or idempotency.
 * Customer payments go through /transfers, which adds both on top of {@link JournalService}.
 * Posting is admin-only (see SecurityConfig); statements are for the account's owner or an admin.
 */
@RestController
public class JournalController {

    private final JournalService journal;
    private final AccessGuard guard;

    public JournalController(JournalService journal, AccessGuard guard) {
        this.journal = journal;
        this.guard = guard;
    }

    public record LineRequest(@NotNull Long accountId, @NotNull Direction direction, @Positive long amountPaise) {
    }

    public record PostRequest(@NotBlank String description, @NotEmpty List<@Valid LineRequest> lines) {
    }

    @PostMapping("/ledger-transactions")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerTransaction post(@Valid @RequestBody PostRequest req) {
        List<PostingLine> lines = req.lines().stream()
                .map(l -> new PostingLine(l.accountId(), l.direction(), l.amountPaise()))
                .toList();
        return journal.post(req.description(), lines);
    }

    static final int DEFAULT_PAGE = 50;
    static final int MAX_PAGE = 200;

    /**
     * Statement, newest first, one page at a time: {@code ?limit=50} for the first page, then
     * {@code ?cursor=<nextCursor>} for the next, until {@code nextCursor} is null.
     */
    @GetMapping("/accounts/{id}/entries")
    public JournalService.EntryPage entries(@PathVariable long id,
                                            @RequestParam(required = false) Long cursor,
                                            @RequestParam(defaultValue = "" + DEFAULT_PAGE) int limit,
                                            Authentication auth) {
        guard.requireCanRead(Caller.of(auth), id); // 404 if the account doesn't exist
        if (limit < 1 || limit > MAX_PAGE) {
            throw new BadRequestException("limit must be between 1 and " + MAX_PAGE);
        }
        if (cursor != null && cursor < 1) {
            throw new BadRequestException("cursor must be a positive entry id");
        }
        return journal.entryPage(id, cursor, limit);
    }
}
