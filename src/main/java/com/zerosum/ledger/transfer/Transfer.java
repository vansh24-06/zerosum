package com.zerosum.ledger.transfer;

import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * A wallet-to-wallet transfer. {@code status} is derived from its latest event; {@code hold} from its first.
 *
 * @param holdExpiresAt when an unsettled hold is released back to the payer; null for one-step transfers
 */
public record Transfer(long id, String idempotencyKey, long fromAccountId, long toAccountId, long amountPaise,
                       String description, boolean hold, TransferStatus status, long ledgerTransactionId,
                       OffsetDateTime createdAt, OffsetDateTime holdExpiresAt) {

    /** True once the hold's time is up, whether or not the job has released it yet. */
    public boolean holdExpiredAt(Instant now) {
        return holdExpiresAt != null && !now.isBefore(holdExpiresAt.toInstant());
    }
}
