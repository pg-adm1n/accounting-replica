package dev.replica.accounting;

import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Multi-PKO Book Engine with position keeping in the same transaction boundary.
 *
 * <p>"Book Engine" is Avaloq's term. Treating position keeping as its own module is this project's
 * abstraction: no public Avaloq source names a separate "Position Engine" component.
 *
 * <p>Sign convention: every delta is debit-positive (DR = +amount, CR = -amount), so each
 * (refId, PKO, eventStatus) batch must net to zero on both the contractual and the actual basis.
 * Idempotency: a batch is claimed in {@code booking_batch} before posting; a replay finds the
 * claim and posts nothing.
 */
@Service
public class BookEngine {

    static final String REVERSED = "REVERSED";
    private static final String CLIENT_ROLE = "CLIENT_ACC";
    private static final String CLIENT_POS_TYPE = "CLIENT_CASH";
    /** Single-currency replica: every cash leg is in USD. */
    static final String CASH_ASSET = "USD";
    private static final String CLIENT_DEPOT_ROLE = "CLIENT_DEPOT";
    /** Depot and security ids: upper case, no separators that could collide inside a generated pos_id. */
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Z0-9][A-Z0-9_.-]*");
    /** Roles whose positions hold securities, and the position type each opens. */
    private static final Map<String, String> SECURITY_ROLES = Map.of(
            CLIENT_DEPOT_ROLE, "CLIENT_SECURITIES",
            "CUSTODIAN_DEPOT", "CUSTODY_SECURITIES");
    /** NUMERIC(19, 2) holds at most 17 integer digits. */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1E17");
    /** Earliest accepted booking date; also keeps dates inside what Postgres DATE and pgjdbc round-trip exactly. */
    private static final LocalDate MIN_BOOKING_DATE = LocalDate.of(2000, 1, 1);

    private final JdbcTemplate jdbc;
    private final Clock businessClock;

    public BookEngine(JdbcTemplate jdbc, Clock businessClock) {
        this.jdbc = jdbc;
        this.businessClock = businessClock;
    }

    private record Rule(String bookKind, String targetRole, String side, boolean affectsContractual, boolean affectsActual) {
    }

    private record Line(String posId, String asset, String bookKind, BigDecimal contractualDelta, BigDecimal actualDelta,
                        Long stornoOf) {
    }

    private record Target(String posId, String asset) {
    }

    @Transactional
    public BookingResult book(BookingRequest req) {
        validate(req);
        // One booking per order at a time, so a posting and a Storno of the same order cannot interleave.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", req.refId());
        // Read the business date after the lock, so lock order and date order agree around midnight.
        LocalDate today = LocalDate.now(businessClock);
        LocalDate bookingDate = req.bookingDate() == null ? today : req.bookingDate();
        if (bookingDate.isAfter(today) || bookingDate.isBefore(MIN_BOOKING_DATE)) {
            throw rejected("bookingDate %s must be between %s and today (%s)".formatted(bookingDate, MIN_BOOKING_DATE, today));
        }
        Map<String, List<Long>> posted = REVERSED.equals(req.eventStatus())
                ? storno(req.refId(), bookingDate)
                : post(req, bookingDate);
        return new BookingResult(req.refId(), req.eventStatus(), posted);
    }

    private Map<String, List<Long>> post(BookingRequest req, LocalDate bookingDate) {
        List<String> pkos = jdbc.queryForList(
                "SELECT pko_code FROM pko_routing WHERE biz_type = ? AND event_status = ? ORDER BY pko_code",
                String.class, req.bizType(), req.eventStatus());
        if (pkos.isEmpty()) {
            throw rejected("No PKO routing for (%s, %s)".formatted(req.bizType(), req.eventStatus()));
        }
        // A reversed order is closed: anything booked now would never be reversed.
        if (jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM booking_batch WHERE ref_id = ? AND event_status = ?)",
                Boolean.class, req.refId(), REVERSED)) {
            throw rejected("Order %s is already reversed".formatted(req.refId()));
        }
        List<String> missing = jdbc.queryForList(
                        "SELECT book_kind FROM required_book_kind WHERE biz_type = ? ORDER BY book_kind", String.class, req.bizType())
                .stream().filter(kind -> !req.amounts().containsKey(kind)).toList();
        if (!missing.isEmpty()) {
            throw rejected("%s requires book kind(s) %s".formatted(req.bizType(), missing));
        }
        Map<String, List<Long>> posted = new LinkedHashMap<>();
        for (String pko : pkos) {
            if (!claimBatch(req.refId(), pko, req.eventStatus())) {
                continue;
            }
            List<Rule> rules = jdbc.query("""
                    SELECT book_kind, target_role, side, affects_contractual, affects_actual
                    FROM booking_rule
                    WHERE pko_code = ? AND biz_type = ? AND event_status = ?
                    ORDER BY rule_id""",
                    (rs, i) -> new Rule(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5)),
                    pko, req.bizType(), req.eventStatus());
            if (rules.isEmpty()) {
                throw rejected("No booking rules for (%s, %s, %s)".formatted(pko, req.bizType(), req.eventStatus()));
            }
            List<String> unknownKinds = req.amounts().keySet().stream()
                    .filter(kind -> rules.stream().noneMatch(r -> r.bookKind().equals(kind)))
                    .sorted().toList();
            if (!unknownKinds.isEmpty()) {
                throw rejected("No %s rule for book kind(s) %s in %s".formatted(req.bizType(), unknownKinds, pko));
            }
            List<Line> lines = new ArrayList<>();
            for (Rule rule : rules) {
                BigDecimal amount = req.amounts().get(rule.bookKind());
                if (amount == null) {
                    continue;
                }
                BigDecimal signed = "DR".equals(rule.side()) ? amount : amount.negate();
                Target target = resolvePosition(rule.targetRole(), req, pko);
                lines.add(new Line(
                        target.posId(),
                        target.asset(),
                        rule.bookKind(),
                        rule.affectsContractual() ? signed : BigDecimal.ZERO,
                        rule.affectsActual() ? signed : BigDecimal.ZERO,
                        null));
            }
            if (lines.isEmpty()) {
                throw rejected("Nothing to book for (%s, %s) in %s".formatted(req.bizType(), req.eventStatus(), pko));
            }
            posted.put(pko, append(req.refId(), pko, req.eventStatus(), bookingDate, lines));
        }
        return posted;
    }

    /** Mirrors every not-yet-reversed line of refId, across all PKOs, in this one transaction. */
    private Map<String, List<Long>> storno(String refId, LocalDate bookingDate) {
        Map<String, List<Line>> mirrorsByPko = new LinkedHashMap<>();
        jdbc.query("""
                SELECT t.tx_id, t.pko_code, t.pos_id, p.asset, t.book_kind, t.contractual_delta, t.actual_delta
                FROM booking_tx t JOIN position p ON p.pos_id = t.pos_id
                WHERE t.ref_id = ? AND t.storno_of IS NULL
                  AND NOT EXISTS (SELECT 1 FROM booking_tx s WHERE s.storno_of = t.tx_id)
                ORDER BY t.pko_code, t.tx_id""",
                rs -> {
                    mirrorsByPko.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(new Line(
                            rs.getString(3), rs.getString(4), rs.getString(5),
                            rs.getBigDecimal(6).negate(), rs.getBigDecimal(7).negate(), rs.getLong(1)));
                },
                refId);
        Map<String, List<Long>> posted = new LinkedHashMap<>();
        mirrorsByPko.forEach((pko, mirrors) -> {
            if (claimBatch(refId, pko, REVERSED)) {
                posted.put(pko, append(refId, pko, REVERSED, bookingDate, mirrors));
            }
        });
        return posted;
    }

    /** True if this call claimed the batch; false if it was already booked. */
    private boolean claimBatch(String refId, String pko, String eventStatus) {
        return jdbc.update("""
                INSERT INTO booking_batch (ref_id, pko_code, event_status) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""", refId, pko, eventStatus) == 1;
    }

    private List<Long> append(String refId, String pko, String eventStatus, LocalDate bookingDate, List<Line> lines) {
        // Journal dates of one order never go backwards, so as-of-date views replay it in a meaningful order.
        LocalDate latest = jdbc.queryForObject("SELECT max(booking_date) FROM booking_tx WHERE ref_id = ?", LocalDate.class, refId);
        if (latest != null && bookingDate.isBefore(latest)) {
            throw rejected("bookingDate %s is before %s, the latest booking of %s".formatted(bookingDate, latest, refId));
        }
        // Debits equal credits per asset: USD lines net to zero, and each security's quantities net to zero.
        Map<String, BigDecimal[]> netByAsset = new TreeMap<>();
        for (Line line : lines) {
            BigDecimal[] net = netByAsset.computeIfAbsent(line.asset(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            net[0] = net[0].add(line.contractualDelta());
            net[1] = net[1].add(line.actualDelta());
        }
        netByAsset.forEach((asset, net) -> {
            if (net[0].signum() != 0 || net[1].signum() != 0) {
                throw rejected("Unbalanced booking for (%s, %s, %s) in %s: contractual net %s, actual net %s"
                        .formatted(refId, pko, eventStatus, asset, net[0], net[1]));
            }
        });
        List<Long> txIds = new ArrayList<>();
        // TreeMap: positions are always locked in pos_id order, so concurrent bookings cannot deadlock.
        Map<String, BigDecimal[]> netByPosition = new TreeMap<>();
        for (Line line : lines) {
            txIds.add(jdbc.queryForObject("""
                    INSERT INTO booking_tx (ref_id, pko_code, event_status, pos_id, book_kind, booking_date,
                                            contractual_delta, actual_delta, storno_of)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING tx_id""", Long.class,
                    refId, pko, eventStatus, line.posId(), line.bookKind(), bookingDate,
                    line.contractualDelta(), line.actualDelta(), line.stornoOf()));
            BigDecimal[] net = netByPosition.computeIfAbsent(line.posId(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            net[0] = net[0].add(line.contractualDelta());
            net[1] = net[1].add(line.actualDelta());
        }
        netByPosition.forEach((posId, net) -> jdbc.update("""
                UPDATE position
                SET contractual_balance = contractual_balance + ?, actual_balance = actual_balance + ?,
                    version = version + 1
                WHERE pos_id = ?""", net[0], net[1], posId));
        return txIds;
    }

    private Target resolvePosition(String role, BookingRequest req, String pko) {
        String securityPosType = SECURITY_ROLES.get(role);
        if (securityPosType != null) {
            return securityPosition(role, securityPosType, req, pko);
        }
        boolean clientRole = CLIENT_ROLE.equals(role);
        String accountId = clientRole ? req.clientAccountId() : systemAccount(role);
        String posId = jdbc.query("SELECT pos_id, pos_type FROM position WHERE account_id = ? AND asset = ? AND pko_code = ?",
                        (rs, i) -> {
                            if (clientRole && !CLIENT_POS_TYPE.equals(rs.getString(2))) {
                                throw rejected("Account %s is not a client account".formatted(accountId));
                            }
                            assertSameAsEarlier(req.refId(), rs.getString(2), accountId, CASH_ASSET);
                            return rs.getString(1);
                        },
                        accountId, CASH_ASSET, pko)
                .stream().findFirst()
                .orElseThrow(() -> rejected("No position for account %s in %s".formatted(accountId, pko)));
        return new Target(posId, CASH_ASSET);
    }

    /**
     * Securities positions open on their first booking, one per (depot, security, PKO). They are custody
     * holdings in quantities; an existing position of another type (e.g. a cash account) is never reused.
     */
    private Target securityPosition(String role, String posType, BookingRequest req, String pko) {
        boolean clientDepot = CLIENT_DEPOT_ROLE.equals(role);
        if (isBlank(req.assetId()) || (clientDepot && isBlank(req.depotId()))) {
            throw rejected("depotId and assetId are required to book securities");
        }
        if (!ID_PATTERN.matcher(req.assetId()).matches() || CASH_ASSET.equals(req.assetId())) {
            throw rejected("assetId %s is not a security id".formatted(req.assetId()));
        }
        String depotId = clientDepot ? req.depotId() : systemAccount(role);
        if (clientDepot && (!ID_PATTERN.matcher(depotId).matches() || jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM system_account WHERE account_id = ?)
                    OR EXISTS (SELECT 1 FROM position WHERE account_id = ? AND asset_kind = 'CASH')""",
                Boolean.class, depotId, depotId))) {
            throw rejected("%s is not a client depot".formatted(depotId));
        }
        assertSameAsEarlier(req.refId(), posType, depotId, req.assetId());
        jdbc.update("""
                INSERT INTO position (pos_id, account_id, pko_code, pos_type, asset, asset_kind)
                VALUES (?, ?, ?, ?, ?, 'SECURITY')
                ON CONFLICT DO NOTHING""",
                pko + "/" + depotId + "/" + req.assetId(), depotId, pko, posType, req.assetId());
        return jdbc.query("SELECT pos_id, pos_type FROM position WHERE account_id = ? AND asset = ? AND pko_code = ?",
                        (rs, i) -> {
                            if (!posType.equals(rs.getString(2))) {
                                throw rejected("Account %s holds %s as %s, not %s".formatted(depotId, req.assetId(), rs.getString(2), posType));
                            }
                            return new Target(rs.getString(1), req.assetId());
                        },
                        depotId, req.assetId(), pko)
                .stream().findFirst()
                .orElseThrow(() -> rejected("Cannot open %s position for %s in %s".formatted(req.assetId(), depotId, pko)));
    }

    /**
     * Every booking of one order hits the same account and asset per position type as its earlier bookings,
     * so a settlement cannot land on another client, depot or security than its trade date.
     */
    private void assertSameAsEarlier(String refId, String posType, String accountId, String asset) {
        jdbc.query("""
                SELECT DISTINCT p.account_id, p.asset
                FROM booking_tx t JOIN position p ON p.pos_id = t.pos_id
                WHERE t.ref_id = ? AND p.pos_type = ?""",
                rs -> {
                    if (!accountId.equals(rs.getString(1)) || !asset.equals(rs.getString(2))) {
                        throw rejected("Order %s booked %s on %s/%s before, not on %s/%s".formatted(
                                refId, posType, rs.getString(1), rs.getString(2), accountId, asset));
                    }
                },
                refId, posType);
    }

    private String systemAccount(String role) {
        return jdbc.queryForList("SELECT account_id FROM system_account WHERE role = ?", String.class, role)
                .stream().findFirst()
                .orElseThrow(() -> rejected("No system account for role " + role));
    }

    private static void validate(BookingRequest req) {
        if (isBlank(req.refId()) || isBlank(req.bizType()) || isBlank(req.eventStatus()) || isBlank(req.clientAccountId())) {
            throw rejected("refId, bizType, eventStatus and clientAccountId are required");
        }
        if (req.amounts() == null) {
            throw rejected("amounts is required");
        }
        req.amounts().forEach((kind, amount) -> {
            if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2
                    || amount.compareTo(MAX_AMOUNT) >= 0) {
                throw rejected("Amount for %s must be positive, below 1E17, with at most 2 decimals".formatted(kind));
            }
        });
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    static ResponseStatusException rejected(String reason) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, reason);
    }
}
