package dev.replica.common;

import java.math.BigDecimal;

/**
 * Read-only position snapshot. Balances are debit-positive: assets > 0, liabilities and income < 0.
 * {@code asset} is a currency (CASH) or a security id (SECURITY); for securities the balances are
 * quantities. {@code version} is the live optimistic version; it is null for an as-of-date view
 * rebuilt from the journal.
 */
public record PositionView(
        String posId,
        String accountId,
        String pkoCode,
        String posType,
        String asset,
        String assetKind,
        BigDecimal contractualBalance,
        BigDecimal actualBalance,
        Long version,
        String containerId) {}
