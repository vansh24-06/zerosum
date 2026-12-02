package com.minipay.ledger.account;

import com.minipay.ledger.common.AccountType;
import com.minipay.ledger.common.Paise;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/accounts")
public class AccountController {

    private final AccountService service;

    public AccountController(AccountService service) {
        this.service = service;
    }

    public record OpenAccountRequest(@NotBlank @Size(max = 100) String code,
                                     @NotBlank @Size(max = 200) String name,
                                     @NotNull AccountType type) {
    }

    public record BalanceResponse(long accountId, long balancePaise, String display, String currency) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Account open(@Valid @RequestBody OpenAccountRequest req) {
        return service.open(req.code(), req.name(), req.type());
    }

    @GetMapping("/{id}")
    public Account get(@PathVariable long id) {
        return service.get(id);
    }

    @GetMapping("/{id}/balance")
    public BalanceResponse balance(@PathVariable long id) {
        AccountService.Balance b = service.balanceOf(id);
        return new BalanceResponse(b.accountId(), b.balancePaise(), Paise.format(b.balancePaise()), b.currency());
    }
}
