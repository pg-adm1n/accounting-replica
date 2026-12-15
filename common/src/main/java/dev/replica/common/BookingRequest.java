package dev.replica.common;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/**
 * An order's event-status change that Accounting must book.
 * {@code eventStatus = REVERSED} triggers a Storno of everything booked for {@code refId}.
 * Amounts are keyed by book kind (PRINCIPAL, FEE, ...) and must be positive.
 * {@code bookingDate} is optional (defaults to today); it may lie in the past but never in the future,
 * and never before a date already booked for the same {@code refId}.
 * {@code depotId} and {@code assetId} (e.g. an ISIN) are needed only for securities legs; cash is in USD.
 */
public record BookingRequest(
        String refId,
        String bizType,
        String eventStatus,
        String clientAccountId,
        Map<String, BigDecimal> amounts,
        LocalDate bookingDate,
        String depotId,
        String assetId) {
}
