package com.zerosum.ledger.journal;

import com.zerosum.ledger.common.InvalidPostingException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.zerosum.ledger.journal.PostingLine.credit;
import static com.zerosum.ledger.journal.PostingLine.debit;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Plain unit tests: no Spring, no database, run in milliseconds. */
class PostingRulesTest {

    @Test
    void balancedPostingIsAccepted() {
        assertThatCode(() -> PostingRules.validate(List.of(debit(1, 25_000), credit(2, 25_000))))
                .doesNotThrowAnyException();
    }

    @Test
    void splitPostingIsAcceptedWhenTotalsMatch() {
        // Alice pays 100.00: 99.50 to the merchant, 0.50 fee to the bank.
        assertThatCode(() -> PostingRules.validate(List.of(
                debit(1, 10_000), credit(2, 9_950), credit(3, 50))))
                .doesNotThrowAnyException();
    }

    @Test
    void unbalancedPostingIsRejected() {
        assertThatThrownBy(() -> PostingRules.validate(List.of(debit(1, 10_000), credit(2, 9_999))))
                .isInstanceOf(InvalidPostingException.class)
                .hasMessageContaining("Unbalanced");
    }

    @Test
    void singleLegIsRejected() {
        assertThatThrownBy(() -> PostingRules.validate(List.of(debit(1, 100))))
                .isInstanceOf(InvalidPostingException.class);
    }

    @Test
    void zeroAndNegativeAmountsAreRejected() {
        assertThatThrownBy(() -> PostingRules.validate(List.of(debit(1, 0), credit(2, 0))))
                .isInstanceOf(InvalidPostingException.class);
        assertThatThrownBy(() -> PostingRules.validate(List.of(debit(1, -500), credit(2, -500))))
                .isInstanceOf(InvalidPostingException.class);
    }

    @Test
    void overflowIsRejectedNotWrappedAround() {
        assertThatThrownBy(() -> PostingRules.validate(List.of(
                debit(1, Long.MAX_VALUE), debit(1, 1), credit(2, Long.MAX_VALUE))))
                .isInstanceOf(InvalidPostingException.class)
                .hasMessageContaining("overflow");
    }
}
