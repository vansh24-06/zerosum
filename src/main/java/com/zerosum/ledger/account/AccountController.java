package com.zerosum.ledger.account;

import com.zerosum.ledger.common.AccountType;
import com.zerosum.ledger.common.Page;
import com.zerosum.ledger.common.Paise;
import com.zerosum.ledger.security.AccessGuard;
import com.zerosum.ledger.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/accounts")
public class AccountController {

    private final AccountService service;
    private final AccessGuard guard;

    public AccountController(AccountService service, AccessGuard guard) {
        this.service = service;
        this.guard = guard;
    }

    /** {@code ownerUserId} is optional: users get their own id; admins may name any user, or none. */
    public record OpenAccountRequest(@NotBlank @Size(max = 100) String code,
                                     @NotBlank @Size(max = 200) String name,
                                     @NotNull AccountType type,
                                     Long ownerUserId) {
    }

    public record BalanceResponse(long accountId, long balancePaise, String display, String currency) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Account open(@Valid @RequestBody OpenAccountRequest req, Authentication auth) {
        Long owner = guard.ownerForNewAccount(Caller.of(auth), req.type(), req.ownerUserId());
        return service.open(req.code(), req.name(), req.type(), owner);
    }

    /**
     * Accounts with their balances, newest first, a page at a time ({@link Page}). Users see their own;
     * admins see everyone's, or one owner's with {@code ?ownerUserId=}.
     */
    @GetMapping
    public Page<AccountSummary, Long> list(@RequestParam(required = false) Long ownerUserId,
                                           @RequestParam(required = false) Long cursor,
                                           @RequestParam(defaultValue = "" + Page.DEFAULT_LIMIT) int limit,
                                           Authentication auth) {
        Long owner = guard.ownerFilterForList(Caller.of(auth), ownerUserId);
        Page.requireValidLimit(limit);
        Page.requireValidIdCursor(cursor);
        return service.list(owner, cursor, limit);
    }

    // "Authentication auth" as a parameter: Spring MVC passes in the logged-in user from Spring Security.
    @GetMapping("/{id}")
    public Account get(@PathVariable long id, Authentication auth) {
        guard.requireCanRead(Caller.of(auth), id);
        return service.get(id);
    }

    @GetMapping("/{id}/balance")
    public BalanceResponse balance(@PathVariable long id, Authentication auth) {
        guard.requireCanRead(Caller.of(auth), id);
        AccountService.Balance b = service.balanceOf(id);
        return new BalanceResponse(b.accountId(), b.balancePaise(), Paise.format(b.balancePaise()), b.currency());
    }
}
