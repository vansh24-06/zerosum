package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.Direction;
import com.zerosum.ledger.common.InvalidPostingException;

import java.util.List;

/**
 * The double-entry rules, as pure Java (no database) so they are trivially unit-testable.
 * The same rules are ALSO enforced in Postgres (V1 migration). Java gives friendly errors;
 * the database is the last line of defence.
 */
public final class PostingRules {
    private PostingRules() {}

    public static void validate(List<PostingLine> lines) {
        if (lines == null || lines.size() < 2) {
            throw new InvalidPostingException("A posting needs at least 2 lines");
        }
        long debits = 0;
        long credits = 0;
        for (PostingLine line : lines) {
            if (line == null || line.direction() == null) {
                throw new InvalidPostingException("Every line needs a direction");
            }
            if (line.amountPaise() <= 0) {
                throw new InvalidPostingException("Amounts must be positive paise, got " + line.amountPaise());
            }
            try {
                // addExact throws instead of silently wrapping around on overflow.
                if (line.direction() == Direction.DEBIT) {
                    debits = Math.addExact(debits, line.amountPaise());
                } else {
                    credits = Math.addExact(credits, line.amountPaise());
                }
            } catch (ArithmeticException overflow) {
                throw new InvalidPostingException("Posting total overflows");
            }
        }
        if (debits != credits) {
            throw new InvalidPostingException(
                    "Unbalanced posting: debits=%d credits=%d".formatted(debits, credits));
        }
    }
}
