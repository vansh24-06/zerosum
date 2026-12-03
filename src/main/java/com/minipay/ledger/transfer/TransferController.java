package com.minipay.ledger.transfer;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/transfers")
public class TransferController {

    private final TransferService service;

    public TransferController(TransferService service) {
        this.service = service;
    }

    public record TransferRequest(@NotNull Long fromAccountId, @NotNull Long toAccountId,
                                  @Positive long amountPaise, @NotBlank @Size(max = 200) String description) {
    }

    /** 201 for a new transfer; 200 plus {@code Idempotency-Replayed: true} for a retry of a successful one. */
    @PostMapping
    public ResponseEntity<Transfer> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @Valid @RequestBody TransferRequest req) {
        TransferService.Result result = service.transfer(idempotencyKey, new TransferCommand(
                req.fromAccountId(), req.toAccountId(), req.amountPaise(), req.description()));
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.transfer());
    }

    @GetMapping("/{id}")
    public Transfer get(@PathVariable long id) {
        return service.get(id);
    }
}
