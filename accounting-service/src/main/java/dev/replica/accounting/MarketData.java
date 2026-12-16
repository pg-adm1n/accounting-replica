package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import static java.math.BigDecimal.ONE;
import static java.math.RoundingMode.HALF_EVEN;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;

@Service
class MarketData {
    private final Clock clock;
    private final JdbcTemplate db;
    private final CostLedger costs;

    MarketData(Clock clock, JdbcTemplate db, CostLedger costs) {
        this.clock = clock;
        this.db = db;
        this.costs = costs;
    }

    record Quote(String asset, LocalDate date, BigDecimal price, String currency, String source) {}

    record Valuation(
            String posId,
            LocalDate date,
            BigDecimal balance,
            Quote quote,
            Quote fx,
            BigDecimal marketValueUsd,
            BigDecimal costUsd,
            BigDecimal unrealizedUsd) {}

    @Transactional
    public Quote publish(Quote q) {
        if (q.date() == null
                || q.date().isAfter(LocalDate.now(clock))
                || q.price() == null
                || q.price().signum() <= 0
                || q.price().stripTrailingZeros().scale() > 12
                || q.price().precision() - q.price().scale() > 18
                || q.source() == null
                || q.source().isBlank()
                || "USD".equals(q.asset())) {
            throw rejected("Invalid price, date or source");
        }
        if (!db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM asset_master a JOIN asset_master c ON c.asset=? AND c.asset_kind='CASH'
                    WHERE a.asset=? AND (a.asset_kind='SECURITY' OR c.asset='USD')
                    AND ? BETWEEN a.valid_from AND coalesce(a.valid_to,'infinity')
                    AND ? BETWEEN c.valid_from AND coalesce(c.valid_to,'infinity'))
                """,
                Boolean.class,
                q.currency(),
                q.asset(),
                q.date(),
                q.date())) throw rejected("Invalid quote pair");
        db.update(
                "INSERT INTO market_quote VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                q.asset(),
                q.date(),
                q.price(),
                q.currency(),
                q.source());
        Quote stored = quote(q.asset(), q.date());
        if (stored.price().compareTo(q.price()) != 0
                || !stored.currency().equals(q.currency())
                || !stored.source().equals(q.source()))
            throw rejected("Conflicting immutable quote");
        return stored;
    }

    Quote quote(String asset, LocalDate date) {
        if ("USD".equals(asset)) return new Quote("USD", date, ONE, "USD", "BASE");
        return db
                .query(
                        """
                        SELECT price,price_currency,source FROM market_quote WHERE asset=? AND price_date=?
                        """,
                        (rs, i) ->
                                new Quote(
                                        asset,
                                        date,
                                        rs.getBigDecimal(1),
                                        rs.getString(2),
                                        rs.getString(3)),
                        asset,
                        date)
                .stream()
                .findFirst()
                .orElseThrow(() -> rejected("Missing quote for " + asset + " on " + date));
    }

    Valuation value(String id, LocalDate date, boolean average) {
        var position =
                db
                        .queryForList(
                                """
                                SELECT p.asset,p.pos_type,coalesce(sum(t.actual_delta),0) AS balance FROM position p
                                LEFT JOIN booking_tx t ON p.pos_id=t.pos_id AND t.booking_date<=?
                                WHERE p.pos_id=? GROUP BY p.pos_id
                                """,
                                date,
                                id)
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Unknown position"));
        BigDecimal balance = (BigDecimal) position.get("balance");
        Quote q = quote((String) position.get("asset"), date);
        Quote fx = quote(q.currency(), date);
        BigDecimal value = balance.multiply(q.price()).multiply(fx.price()).setScale(2, HALF_EVEN);
        BigDecimal cost = null;
        if ("CLIENT_SECURITIES".equals(position.get("pos_type"))
                && !db.queryForObject(
                        "SELECT EXISTS(SELECT FROM security WHERE asset_id=? AND instrument_type IN"
                            + " ('FUTURE','OPTION'))",
                        Boolean.class,
                        position.get("asset"))) {
            var inventory = costs.inventory(id, date, average);
            cost =
                    inventory.currency() == null
                            ? BigDecimal.ZERO
                            : inventory
                                    .cost()
                                    .multiply(quote(inventory.currency(), date).price())
                                    .setScale(2, HALF_EVEN);
        }
        return new Valuation(
                id,
                date,
                balance,
                q,
                fx,
                value,
                cost,
                cost == null ? null : value.negate().subtract(cost));
    }
}
