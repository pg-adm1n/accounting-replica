package dev.replica.common;

import java.math.BigDecimal;

/** Read-only position snapshot. Balances are debit-positive: assets > 0, liabilities and income < 0. */
public record PositionView(
        String posId,
        String accountId,
        String pkoCode,
        String posType,
        String currency,
        BigDecimal contractualBalance,
        BigDecimal actualBalance,
        long version) {
}
