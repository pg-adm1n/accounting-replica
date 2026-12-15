package dev.replica.common;

import java.math.BigDecimal;

/**
 * Read-only position snapshot. Balances are debit-positive: assets > 0, liabilities and income < 0.
 * {@code version} is the live optimistic version; it is null for an as-of-date view rebuilt from the journal.
 */
public record PositionView(
        String posId,
        String accountId,
        String pkoCode,
        String posType,
        String currency,
        BigDecimal contractualBalance,
        BigDecimal actualBalance,
        Long version) {
}
