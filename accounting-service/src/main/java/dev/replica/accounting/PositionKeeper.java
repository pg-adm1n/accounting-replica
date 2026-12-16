package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import dev.replica.common.BookingRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Component
class PositionKeeper {
    private final JdbcTemplate db;

    PositionKeeper(JdbcTemplate db) {
        this.db = db;
    }

    record Target(String posId, String asset, boolean clientCash) {}

    record Movement(
            String posId, String asset, String kind, BigDecimal contractual, BigDecimal actual) {}

    Target resolve(
            String role,
            String systemAccount,
            String kind,
            BookingRequest r,
            String pko,
            LocalDate date) {
        boolean depot = role.equals("CLIENT_DEPOT");
        boolean security = depot || role.equals("CUSTODIAN_DEPOT") || role.equals("CLEARING_HOUSE");
        boolean client = role.equals("CLIENT_ACC");
        String account = client ? r.clientAccountId() : depot ? r.depotId() : systemAccount;
        if (account == null && !depot) throw rejected("Missing system account " + role);
        String asset =
                security ? r.assetId() : "COUNTER".equals(kind) ? r.counterCurrency() : r.cash();
        String type =
                switch (role) {
                    case "CLIENT_DEPOT" -> "CLIENT_SECURITIES";
                    case "CUSTODIAN_DEPOT" -> "CUSTODY_SECURITIES";
                    case "CLEARING_HOUSE" -> "CLEARING_CONTRACTS";
                    case "SEC_FEE_INCOME" -> "FEE_INCOME";
                    case "NET_POSITION" -> "NET";
                    case "CLIENT_ACC" -> "CLIENT_CASH";
                    default -> role;
                };
        if (security && (asset == null || r.depotId() == null))
            throw rejected("depotId and assetId are required");
        String assetKind = security ? "SECURITY" : "CASH";
        int decimals =
                db
                        .queryForList(
                                """
                                SELECT decimals FROM asset_master WHERE asset=? AND asset_kind=?
                                  AND ? BETWEEN valid_from AND coalesce(valid_to,'infinity') FOR SHARE
                                """,
                                Integer.class,
                                asset,
                                assetKind,
                                date)
                        .stream()
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        rejected(
                                                asset
                                                        + (security
                                                                ? " is not a security id"
                                                                : " is not a currency")));
        if (r.amounts().get(kind).stripTrailingZeros().scale() > decimals) {
            throw rejected(
                    kind
                            + " must be positive, below 1E17, with at most "
                            + decimals
                            + " decimals (precision of "
                            + asset
                            + ")");
        }
        var containers =
                db.queryForList(
                        """
                        SELECT container_id FROM position_container WHERE account_id=? AND pos_type=?
                          AND (NOT ? OR owner_id=?) AND ? BETWEEN valid_from AND coalesce(valid_to,'infinity') FOR SHARE
                        """,
                        String.class,
                        account,
                        type,
                        client || depot,
                        r.clientAccountId(),
                        date);
        if (containers.isEmpty()) {
            if (depot) throw rejected(account + " is not a client depot for this client");
            throw rejected(
                    "No position for account "
                            + account
                            + " (inactive or not a client account / role mismatch)");
        }
        String container = containers.getFirst();
        if (security || !"USD".equals(asset)) {
            db.update(
                    """
                    INSERT INTO position(pos_id,account_id,pko_code,pos_type,asset,asset_kind,container_id)
                    VALUES(?,?,?,?,?,?,?) ON CONFLICT(account_id,asset,pko_code) DO NOTHING
                    """,
                    pko + "/" + account + "/" + asset,
                    account,
                    pko,
                    type,
                    asset,
                    assetKind,
                    container);
        }
        String id =
                db
                        .queryForList(
                                """
                                SELECT pos_id FROM position WHERE account_id=? AND asset=? AND pko_code=? AND pos_type=?
                                  AND container_id=? AND asset_kind=?
                                """,
                                String.class,
                                account,
                                asset,
                                pko,
                                type,
                                container,
                                assetKind)
                        .stream()
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        rejected(
                                                "No position for account "
                                                        + account
                                                        + " in "
                                                        + pko));
        return new Target(id, asset, client);
    }

    void net(String key, String pko, List<Movement> details) {
        Map<String, BigDecimal[]> totals = new TreeMap<>();
        for (Movement m : details) {
            db.update(
                    "INSERT INTO position_net VALUES(?,?,?,?,?,?,?)",
                    key,
                    pko,
                    m.posId(),
                    m.asset(),
                    m.kind(),
                    m.contractual(),
                    m.actual());
            var sum =
                    totals.computeIfAbsent(
                            m.posId(), id -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            sum[0] = sum[0].add(m.contractual());
            sum[1] = sum[1].add(m.actual());
        }
        if (totals.values().stream()
                .anyMatch(
                        sum ->
                                sum[0].abs().compareTo(BigDecimal.ONE.scaleByPowerOfTen(17)) >= 0
                                        || sum[1].abs()
                                                        .compareTo(
                                                                BigDecimal.ONE.scaleByPowerOfTen(
                                                                        17))
                                                >= 0)) {
            throw rejected("Net client movement out of range");
        }
        totals.forEach(
                (pos, sum) ->
                        db.update(
                                """
                                INSERT INTO position_net SELECT ?,pko_code,pos_id,asset,'SWEEP',?,? FROM position
                                WHERE pos_id=? AND pko_code=?
                                """,
                                key,
                                sum[0].negate(),
                                sum[1].negate(),
                                pos,
                                pko));
        if (db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM position_net WHERE event_key=? AND pko_code=?
                  GROUP BY asset,pos_id HAVING sum(contractual_delta)<>0 OR sum(actual_delta)<>0)
                """,
                Boolean.class,
                key,
                pko)) throw rejected("Unbalanced net position");
    }

    void apply(String id, BigDecimal contractual, BigDecimal actual) {
        if (db.update(
                        """
                        UPDATE position SET contractual_balance=contractual_balance+?,actual_balance=actual_balance+?,
                            version=version+1 WHERE pos_id=? AND state='ACTIVE' AND abs(contractual_balance+?)<1e17 AND abs(actual_balance+?)<1e17
                        """,
                        contractual,
                        actual,
                        id,
                        contractual,
                        actual)
                != 1) {
            throw rejected("Position inactive or balance out of range for " + id);
        }
    }
}
