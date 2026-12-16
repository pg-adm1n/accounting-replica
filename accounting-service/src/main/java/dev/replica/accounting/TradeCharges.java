package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import static java.math.RoundingMode.HALF_EVEN;

import dev.replica.common.BookingRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.TreeMap;

@Component
class TradeCharges {
    private final JdbcTemplate db;

    TradeCharges(JdbcTemplate db) {
        this.db = db;
    }

    record Quote(
            String schedule,
            BigDecimal basis,
            BigDecimal rate,
            BigDecimal beforeLimits,
            BigDecimal fee) {}

    Quote quote(String schedule, String type, String currency, BigDecimal basis, LocalDate day) {
        if (basis == null || basis.signum() <= 0 || basis.compareTo(new BigDecimal("1E17")) >= 0)
            throw rejected("Invalid fee basis");
        return db
                .query(
                        """
                        SELECT f.rate,f.fixed,f.minimum,f.maximum,a.decimals
                        FROM fee_schedule f JOIN asset_master a ON f.currency=a.asset
                        WHERE f.schedule=? AND f.biz_type=? AND f.currency=? AND f.effective<=?
                            AND ? BETWEEN a.valid_from AND coalesce(a.valid_to,'infinity')
                        """,
                        (rs, i) -> {
                            int scale = rs.getInt(5);
                            if (basis.stripTrailingZeros().scale() > scale)
                                throw rejected("Invalid fee basis precision");
                            var rate = rs.getBigDecimal(1);
                            var gross =
                                    basis.multiply(rate)
                                            .setScale(scale, HALF_EVEN)
                                            .add(rs.getBigDecimal(2));
                            var fee =
                                    gross.max(rs.getBigDecimal(3))
                                            .min(rs.getBigDecimal(4))
                                            .setScale(scale, HALF_EVEN);
                            return new Quote(schedule, basis, rate, gross, fee);
                        },
                        schedule,
                        type,
                        currency,
                        day,
                        day)
                .stream()
                .findFirst()
                .orElseThrow(() -> rejected("Unknown fee schedule for trade"));
    }

    BookingRequest price(BookingRequest r, LocalDate day) {
        if (r.feeSchedule() == null) return r;
        if (!"TEMP_BOOKED".equals(r.eventStatus()))
            throw rejected("Only trades can select a fee schedule");
        var quote =
                quote(
                        r.feeSchedule(),
                        r.bizType(),
                        r.cash(),
                        r.amounts().get("PRINCIPAL"),
                        r.tradeDate() == null ? day : r.tradeDate());
        var amounts = new TreeMap<>(r.amounts());
        if (amounts.containsKey("FEE") && amounts.get("FEE").compareTo(quote.fee()) != 0)
            throw rejected("Fee differs from agreed schedule");
        if (quote.fee().signum() > 0) amounts.put("FEE", quote.fee());
        return new BookingRequest(
                r.refId(),
                r.bizType(),
                r.eventStatus(),
                r.clientAccountId(),
                amounts,
                r.bookingDate(),
                r.depotId(),
                r.assetId(),
                r.eventId(),
                r.eventVersion(),
                r.source(),
                r.partial(),
                r.currency(),
                r.counterCurrency(),
                r.dueDate(),
                r.tradeDate(),
                r.settlementDate(),
                r.valueDate(),
                r.feeSchedule());
    }
}
