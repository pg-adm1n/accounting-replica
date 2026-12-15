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
import java.util.Objects;
import java.util.Set;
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
 * <p>Position keeping is a module boundary of this project, not a separate engine of the
 * reference platform; positions are updated in the same transaction as the journal.
 *
 * <p>Primary bookings are system-defined ({@code primary_rule}). Each primary line gets a secondary
 * (counter) line of the opposite sign at the destination the bank configured for its book kind
 * ({@code booking_rule}). Client cash lines are first booked on the net position, then their total moves
 * to the client account, so the client sees one line per event.
 *
 * <p>Sign convention: every delta is debit-positive (DR = +amount, CR = -amount), so each
 * (refId, PKO, eventStatus) batch must net to zero per asset on both the contractual and the actual basis.
 * Idempotency: a batch is claimed in {@code booking_batch} before posting; a replay finds the claim and
 * posts nothing. A rebook mirrors an order's current generation and posts its events again, with the
 * rules in force now, as the next generation.
 */
@Service
public class BookEngine {

    static final String REVERSED = "REVERSED";
    static final String REBOOKED = "REBOOKED";
    private static final String TEMP_BOOKED = "TEMP_BOOKED";
    private static final String BOOKED = "BOOKED";
    private static final String CLIENT_ROLE = "CLIENT_ACC";
    private static final String CLIENT_POS_TYPE = "CLIENT_CASH";
    private static final String NET_ROLE = "NET_POSITION";
    private static final String TOTAL_KIND = "TOTAL";
    /** Single-currency replica: every cash leg is in USD. */
    static final String CASH_ASSET = "USD";
    private static final String CLIENT_DEPOT_ROLE = "CLIENT_DEPOT";
    /** Depot and security ids: upper case, no separators that could collide inside a generated pos_id. */
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Z0-9][A-Z0-9_.-]*");
    /** Roles whose positions hold securities, and the position type each opens. */
    private static final Map<String, String> SECURITY_ROLES = Map.of(
            CLIENT_DEPOT_ROLE, "CLIENT_SECURITIES",
            "CUSTODIAN_DEPOT", "CUSTODY_SECURITIES",
            "CLEARING_HOUSE", "CLEARING_CONTRACTS");
    /** Quantities (fund units, contracts, nominal) take up to 4 decimals; every cash book kind takes 2. */
    private static final String QUANTITY_KIND = "QUANTITY";
    private static final String ACCRUED_INTEREST_KIND = "ACCRUED_INTEREST";
    /** NUMERIC(21, 4) holds at most 17 integer digits. */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1E17");
    /** Earliest accepted booking date; also keeps dates inside what Postgres DATE and pgjdbc round-trip exactly. */
    private static final LocalDate MIN_BOOKING_DATE = LocalDate.of(2000, 1, 1);

    private final JdbcTemplate jdbc;
    private final Clock businessClock;

    public BookEngine(JdbcTemplate jdbc, Clock businessClock) {
        this.jdbc = jdbc;
        this.businessClock = businessClock;
    }

    private record PrimaryRule(String bookKind, String targetRole, String side, boolean affectsContractual,
                               boolean affectsActual, String counterRole) {
    }

    /** Roles a counter line may never land on: the client's own accounts, or the net position it must leave at zero. */
    private static final Set<String> NOT_A_DESTINATION = Set.of(CLIENT_ROLE, CLIENT_DEPOT_ROLE, NET_ROLE);

    private record Line(String posId, String asset, String bookKind, BigDecimal contractualDelta, BigDecimal actualDelta,
                        Long stornoOf) {
    }

    private record Target(String posId, String asset) {
    }

    @Transactional
    public BookingResult book(BookingRequest req) {
        validate(req);
        lock(req.refId());
        LocalDate bookingDate = bookingDate(req.bookingDate());
        int generation = currentGeneration(req.refId());
        Map<String, List<Long>> posted = REVERSED.equals(req.eventStatus())
                ? mirrorAll(req.refId(), REVERSED, generation, bookingDate)
                : post(req, bookingDate, generation);
        return new BookingResult(req.refId(), req.eventStatus(), posted);
    }

    /**
     * Mirrors the order's current generation and books every recorded event again with today's rules,
     * as the next generation, on {@code requestedDate} (default: today).
     */
    @Transactional
    public BookingResult rebook(String refId, LocalDate requestedDate) {
        if (isBlank(refId)) {
            throw rejected("refId is required");
        }
        lock(refId);
        LocalDate bookingDate = bookingDate(requestedDate);
        assertNotReversed(refId);
        int generation = currentGeneration(refId);
        List<Long> eventIds = jdbc.queryForList(
                "SELECT event_id FROM booking_event WHERE ref_id = ? AND generation = ? ORDER BY event_id",
                Long.class, refId, generation);
        if (eventIds.isEmpty()) {
            throw rejected("Nothing to rebook for " + refId);
        }
        // Every event of this generation must be on record, or the rebook would drop it.
        List<String> unrecorded = jdbc.queryForList("""
                SELECT DISTINCT b.event_status FROM booking_batch b
                WHERE b.ref_id = ? AND b.generation = ? AND b.event_status NOT IN (?, ?)
                  AND NOT EXISTS (SELECT 1 FROM booking_event e
                                  WHERE e.ref_id = b.ref_id AND e.generation = b.generation AND e.event_status = b.event_status)
                ORDER BY 1""", String.class, refId, generation, REVERSED, REBOOKED);
        if (!unrecorded.isEmpty()) {
            throw rejected("Order %s has events %s with no recorded request; it cannot be rebooked".formatted(refId, unrecorded));
        }
        Map<String, List<Long>> posted = new LinkedHashMap<>(mirrorAll(refId, REBOOKED, generation, bookingDate));
        // Re-posting on top of lines that are still live would double the order.
        if (jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM booking_tx t WHERE t.ref_id = ? AND t.storno_of IS NULL
                               AND NOT EXISTS (SELECT 1 FROM booking_tx s WHERE s.storno_of = t.tx_id))""",
                Boolean.class, refId)) {
            throw rejected("Order %s could not be fully mirrored for a rebook".formatted(refId));
        }
        for (Long eventId : eventIds) {
            post(recordedRequest(eventId, bookingDate), bookingDate, generation + 1).forEach((pko, ids) ->
                    posted.merge(pko, ids, (a, b) -> {
                        List<Long> all = new ArrayList<>(a);
                        all.addAll(b);
                        return all;
                    }));
        }
        return new BookingResult(refId, REBOOKED, posted);
    }

    /** One booking per order at a time, so postings, Stornos and rebooks of the same order cannot interleave. */
    private void lock(String refId) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", refId);
    }

    /** Read the business date after the lock, so lock order and date order agree around midnight. */
    private LocalDate bookingDate(LocalDate requested) {
        LocalDate today = LocalDate.now(businessClock);
        LocalDate bookingDate = requested == null ? today : requested;
        if (bookingDate.isAfter(today) || bookingDate.isBefore(MIN_BOOKING_DATE)) {
            throw rejected("bookingDate %s must be between %s and today (%s)".formatted(bookingDate, MIN_BOOKING_DATE, today));
        }
        return bookingDate;
    }

    private int currentGeneration(String refId) {
        return jdbc.queryForObject("SELECT coalesce(max(generation), 0) FROM booking_batch WHERE ref_id = ?",
                Integer.class, refId);
    }

    /** A reversed order is closed: anything booked now would never be reversed. */
    private void assertNotReversed(String refId) {
        if (jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM booking_batch WHERE ref_id = ? AND event_status = ?)",
                Boolean.class, refId, REVERSED)) {
            throw rejected("Order %s is already reversed".formatted(refId));
        }
    }

    private Map<String, List<Long>> post(BookingRequest req, LocalDate bookingDate, int generation) {
        List<String> pkos = jdbc.queryForList(
                "SELECT pko_code FROM pko_routing WHERE biz_type = ? AND event_status = ? ORDER BY pko_code",
                String.class, req.bizType(), req.eventStatus());
        if (pkos.isEmpty()) {
            throw rejected("No PKO routing for (%s, %s)".formatted(req.bizType(), req.eventStatus()));
        }
        assertNotReversed(req.refId());
        List<String> missing = jdbc.queryForList(
                        "SELECT book_kind FROM required_book_kind WHERE biz_type = ? ORDER BY book_kind", String.class, req.bizType())
                .stream().filter(kind -> !req.amounts().containsKey(kind)).toList();
        if (!missing.isEmpty()) {
            throw rejected("%s requires book kind(s) %s".formatted(req.bizType(), missing));
        }
        // A replay must ask for what was booked: otherwise a PKO added since would book different amounts.
        assertSameAsRecorded(req, generation);
        Map<String, List<Long>> posted = new LinkedHashMap<>();
        for (String pko : pkos) {
            if (!claimBatch(req.refId(), pko, req.eventStatus(), generation)) {
                continue;
            }
            // Only what is actually booked meets today's master data; a replay of a booked event stays a no-op.
            if (posted.isEmpty()) {
                assertTradesInstrument(req);
            }
            List<Line> lines = expand(req, pko);
            posted.put(pko, append(req.refId(), pko, req.eventStatus(), generation, bookingDate, lines));
        }
        if (!posted.isEmpty()) {
            recordEvent(req, generation);
        }
        return posted;
    }

    /** Primary lines, the client total via the net position, then one secondary (counter) line per primary line. */
    private List<Line> expand(BookingRequest req, String pko) {
        List<PrimaryRule> rules = jdbc.query("""
                SELECT book_kind, target_role, side, affects_contractual, affects_actual, counter_role
                FROM primary_rule
                WHERE pko_code = ? AND biz_type = ? AND event_status = ?
                ORDER BY rule_id""",
                (rs, i) -> new PrimaryRule(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5),
                        rs.getString(6)),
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
        Map<String, String> destinations = new LinkedHashMap<>();
        jdbc.query("SELECT book_kind, dest_role FROM booking_rule WHERE pko_code = ? AND biz_type = ? AND event_status = ?",
                rs -> {
                    destinations.put(rs.getString(1), rs.getString(2));
                }, pko, req.bizType(), req.eventStatus());

        List<Line> primary = new ArrayList<>();
        List<Line> secondary = new ArrayList<>();
        Target client = null;
        BigDecimal clientContractual = BigDecimal.ZERO;
        BigDecimal clientActual = BigDecimal.ZERO;
        for (PrimaryRule rule : rules) {
            BigDecimal amount = req.amounts().get(rule.bookKind());
            if (amount == null) {
                continue;
            }
            String dest = rule.counterRole() != null ? rule.counterRole() : destinations.get(rule.bookKind());
            if (dest == null) {
                throw rejected("No secondary booking rule for book kind %s of (%s, %s) in %s"
                        .formatted(rule.bookKind(), req.bizType(), req.eventStatus(), pko));
            }
            if (NOT_A_DESTINATION.contains(dest)) {
                throw rejected("%s cannot be a secondary destination (book kind %s of (%s, %s) in %s)"
                        .formatted(dest, rule.bookKind(), req.bizType(), req.eventStatus(), pko));
            }
            BigDecimal signed = "DR".equals(rule.side()) ? amount : amount.negate();
            BigDecimal contractual = rule.affectsContractual() ? signed : BigDecimal.ZERO;
            BigDecimal actual = rule.affectsActual() ? signed : BigDecimal.ZERO;
            Target target = resolvePosition(rule.targetRole(), req, pko);
            if (CLIENT_ROLE.equals(rule.targetRole())) {
                // Client cash components go to the net position; their total reaches the client below.
                client = target;
                clientContractual = clientContractual.add(contractual);
                clientActual = clientActual.add(actual);
                target = resolvePosition(NET_ROLE, req, pko);
            }
            primary.add(new Line(target.posId(), target.asset(), rule.bookKind(), contractual, actual, null));
            Target counter = resolvePosition(dest, req, pko);
            secondary.add(new Line(counter.posId(), counter.asset(), rule.bookKind(), contractual.negate(), actual.negate(), null));
        }
        if (client != null && (clientContractual.signum() != 0 || clientActual.signum() != 0)) {
            Target net = resolvePosition(NET_ROLE, req, pko);
            primary.add(new Line(net.posId(), net.asset(), TOTAL_KIND, clientContractual.negate(), clientActual.negate(), null));
            primary.add(new Line(client.posId(), client.asset(), TOTAL_KIND, clientContractual, clientActual, null));
        }
        if (primary.isEmpty()) {
            throw rejected("Nothing to book for (%s, %s) in %s".formatted(req.bizType(), req.eventStatus(), pko));
        }
        List<Line> lines = new ArrayList<>(primary);
        lines.addAll(secondary);
        return lines;
    }

    /** A business type listed in biz_type_instrument trades a security from the master, of one of its listed types. */
    private void assertTradesInstrument(BookingRequest req) {
        List<String> allowed = jdbc.queryForList(
                "SELECT instrument_type FROM biz_type_instrument WHERE biz_type = ?", String.class, req.bizType());
        if (allowed.isEmpty()) {
            return;
        }
        if (isBlank(req.assetId())) {
            throw rejected("%s requires an assetId".formatted(req.bizType()));
        }
        String type = jdbc.queryForList("SELECT instrument_type FROM security WHERE asset_id = ?", String.class, req.assetId())
                .stream().findFirst()
                .orElseThrow(() -> rejected("assetId %s is not in the security master".formatted(req.assetId())));
        if (!allowed.contains(type)) {
            throw rejected("%s does not trade %s (%s)".formatted(req.bizType(), type, req.assetId()));
        }
        if (req.amounts().containsKey(ACCRUED_INTEREST_KIND) && !"BOND".equals(type)) {
            throw rejected("%s applies to bonds only, not %s".formatted(ACCRUED_INTEREST_KIND, type));
        }
        BigDecimal quantity = req.amounts().get(QUANTITY_KIND);
        if (("FUTURE".equals(type) || "OPTION".equals(type)) && quantity != null && quantity.stripTrailingZeros().scale() > 0) {
            throw rejected("%s contracts must be whole, not %s".formatted(type, quantity.toPlainString()));
        }
    }

    /**
     * An order is one business type; a replay asks for what was booked; and a settlement settles exactly what its
     * trade date booked. Otherwise every batch still balances, but the suspense the trade date left is not cleared.
     */
    private void assertSameAsRecorded(BookingRequest req, int generation) {
        List<Map<String, Object>> recorded = jdbc.queryForList(
                "SELECT event_id, event_status FROM booking_event WHERE ref_id = ? AND generation = ? ORDER BY event_id",
                req.refId(), generation);
        for (Map<String, Object> event : recorded) {
            String status = (String) event.get("event_status");
            BookingRequest earlier = recordedRequest(((Number) event.get("event_id")).longValue(), req.bookingDate());
            if (!earlier.bizType().equals(req.bizType())) {
                throw rejected("Order %s is a %s, not a %s".formatted(req.refId(), earlier.bizType(), req.bizType()));
            }
            if (status.equals(req.eventStatus()) && !sameRequest(earlier, req)) {
                throw rejected("Order %s %s was already booked with a different request".formatted(req.refId(), req.eventStatus()));
            }
            if (TEMP_BOOKED.equals(status) && BOOKED.equals(req.eventStatus()) && !sameRequest(earlier, req)) {
                throw rejected("Order %s must settle what its %s booked".formatted(req.refId(), TEMP_BOOKED));
            }
        }
    }

    private static boolean sameRequest(BookingRequest earlier, BookingRequest req) {
        boolean sameAmounts = earlier.amounts().keySet().equals(req.amounts().keySet())
                && earlier.amounts().entrySet().stream()
                        .allMatch(e -> e.getValue().compareTo(req.amounts().get(e.getKey())) == 0);
        return sameAmounts && earlier.bizType().equals(req.bizType())
                && earlier.clientAccountId().equals(req.clientAccountId())
                && Objects.equals(earlier.depotId(), req.depotId())
                && Objects.equals(earlier.assetId(), req.assetId());
    }

    /** Keeps what the event asked for, once per generation, so a rebook can post it again. */
    private void recordEvent(BookingRequest req, int generation) {
        jdbc.query("""
                INSERT INTO booking_event (ref_id, event_status, generation, biz_type, client_account_id, depot_id, asset_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                RETURNING event_id""",
                rs -> {
                    long eventId = rs.getLong(1);
                    req.amounts().forEach((kind, amount) -> jdbc.update(
                            "INSERT INTO booking_event_amount (event_id, book_kind, amount) VALUES (?, ?, ?)",
                            eventId, kind, amount));
                },
                req.refId(), req.eventStatus(), generation, req.bizType(), req.clientAccountId(), req.depotId(), req.assetId());
    }

    private BookingRequest recordedRequest(long eventId, LocalDate bookingDate) {
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        jdbc.query("SELECT book_kind, amount FROM booking_event_amount WHERE event_id = ? ORDER BY book_kind",
                rs -> {
                    amounts.put(rs.getString(1), rs.getBigDecimal(2));
                }, eventId);
        return jdbc.queryForObject("""
                SELECT ref_id, biz_type, event_status, client_account_id, depot_id, asset_id
                FROM booking_event WHERE event_id = ?""",
                (rs, i) -> new BookingRequest(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        amounts, bookingDate, rs.getString(5), rs.getString(6)),
                eventId);
    }

    /** Mirrors every not-yet-mirrored line of refId, across all PKOs, under {@code eventStatus} in this transaction. */
    private Map<String, List<Long>> mirrorAll(String refId, String eventStatus, int generation, LocalDate bookingDate) {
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
            if (claimBatch(refId, pko, eventStatus, generation)) {
                posted.put(pko, append(refId, pko, eventStatus, generation, bookingDate, mirrors));
            }
        });
        return posted;
    }

    /** True if this call claimed the batch; false if it was already booked. */
    private boolean claimBatch(String refId, String pko, String eventStatus, int generation) {
        return jdbc.update("""
                INSERT INTO booking_batch (ref_id, pko_code, event_status, generation) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING""", refId, pko, eventStatus, generation) == 1;
    }

    private List<Long> append(String refId, String pko, String eventStatus, int generation, LocalDate bookingDate,
                              List<Line> lines) {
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
                    INSERT INTO booking_tx (ref_id, pko_code, event_status, generation, pos_id, book_kind, booking_date,
                                            contractual_delta, actual_delta, storno_of)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    RETURNING tx_id""", Long.class,
                    refId, pko, eventStatus, generation, line.posId(), line.bookKind(), bookingDate,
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
                            if (clientRole) {
                                assertSameAsEarlier(req.refId(), rs.getString(2), accountId, CASH_ASSET);
                            }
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
        if (clientDepot) {
            assertSameAsEarlier(req.refId(), posType, depotId, req.assetId());
        }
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
     * Every booking of one order hits the same client account, depot and security as its earlier bookings,
     * so a settlement cannot land on another client, depot or security than its trade date. The bank's own
     * accounts come from configuration and may change between events (a rule change, a rebook).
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
        if (REBOOKED.equals(req.eventStatus())) {
            throw rejected("REBOOKED is reserved for rebooks: use POST /bookings/{refId}/rebook");
        }
        if (req.amounts() == null) {
            throw rejected("amounts is required");
        }
        req.amounts().forEach((kind, amount) -> {
            int decimals = QUANTITY_KIND.equals(kind) ? 4 : 2;
            if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > decimals
                    || amount.compareTo(MAX_AMOUNT) >= 0) {
                throw rejected("Amount for %s must be positive, below 1E17, with at most %d decimals".formatted(kind, decimals));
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
