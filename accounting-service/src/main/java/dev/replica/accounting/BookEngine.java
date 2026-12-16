package dev.replica.accounting;

import dev.replica.accounting.PositionKeeper.Movement;
import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Multi-PKO Book Engine with position keeping in the same transaction boundary.
 *
 * <p>Position keeping is a module boundary of this project, not a separate engine of the reference
 * platform; positions are updated in the same transaction as the journal.
 *
 * <p>Sign convention: every delta is debit-positive (DR = +amount, CR = -amount), so each (refId,
 * PKO, eventStatus) batch must net to zero on both the contractual and the actual basis.
 * OrderLedger verifies the payload before claiming each event.
 */
@Service
public class BookEngine {

    static final String REVERSED = "REVERSED";

    /** NUMERIC(29, 12) holds at most 17 integer digits. */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1E17");

    /**
     * Earliest accepted booking date; also keeps dates inside what Postgres DATE and pgjdbc
     * round-trip exactly.
     */
    private static final LocalDate MIN_BOOKING_DATE = LocalDate.of(2000, 1, 1);

    private final JdbcTemplate jdbc;
    private final Clock businessClock;

    private final TradeCharges charges;
    private final OrderLedger orders;
    private final PositionKeeper keeper;
    private final CostLedger costs;

    public BookEngine(
            JdbcTemplate jdbc,
            Clock businessClock,
            TradeCharges charges,
            OrderLedger orders,
            PositionKeeper keeper,
            CostLedger costs) {
        this.jdbc = jdbc;
        this.businessClock = businessClock;
        this.orders = orders;
        this.charges = charges;
        this.keeper = keeper;
        this.costs = costs;
    }

    private record Rule(
            String bookKind,
            String targetRole,
            String account,
            String side,
            boolean affectsContractual,
            boolean affectsActual,
            boolean secondary) {}

    private record Line(
            String posId,
            String asset,
            String bookKind,
            BigDecimal contractualDelta,
            BigDecimal actualDelta,
            Long stornoOf) {}

    @Transactional
    public BookingResult book(BookingRequest req) {
        validate(req);
        if (REVERSED.equals(req.eventStatus())) dev.replica.common.BookScope.control();
        if (req.refId().startsWith("SYS/")) throw rejected("Reserved reference");
        // One booking per order at a time, so a posting and a Storno of the same order cannot
        // interleave.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", req.refId());
        // Read the business date after the lock, so lock order and date order agree around
        // midnight.
        LocalDate today = LocalDate.now(businessClock);
        LocalDate bookingDate = req.bookingDate() == null ? today : req.bookingDate();
        if (bookingDate.isAfter(today) || bookingDate.isBefore(MIN_BOOKING_DATE)) {
            throw rejected(
                    "bookingDate %s must be between %s and today (%s)"
                            .formatted(bookingDate, MIN_BOOKING_DATE, today));
        }
        req = charges.price(req, bookingDate);
        String key = orders.register(req, bookingDate);
        if (key == null) return new BookingResult(req.refId(), req.eventStatus(), Map.of());
        // Period freezes take the exclusive counterpart of this transaction lock.
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(9182,1)");
        if (REVERSED.equals(req.eventStatus())
                && jdbc.queryForObject(
                        """
                        SELECT EXISTS (SELECT FROM active_posting m JOIN cash_plan p USING(plan_id)
                                       WHERE p.trade_ref=?)
                        """,
                        Boolean.class,
                        req.refId())) throw rejected("Reopen the deferred charge first");
        if (req.bizType().startsWith("SEC_")) {
            costs.lockHolding(key);
        }
        Map<String, List<Long>> posted =
                REVERSED.equals(req.eventStatus())
                        ? storno(req.refId(), bookingDate, key)
                        : post(req, bookingDate, key);
        if (posted.isEmpty()) throw rejected("No original lines to reverse");
        if (req.bizType().startsWith("SEC_")) costs.verify(key);
        if (req.valueDate() != null
                && req.valueDate().isBefore(bookingDate)
                && jdbc.queryForObject(
                        """
                        SELECT EXISTS(SELECT FROM value_movement v JOIN booking_tx t USING(tx_id)
                        JOIN active_posting p ON p.source_pos=v.pos_id
                        WHERE t.event_key=? AND p.kind='INTEREST' AND p.end_day>=v.effective)
                        """,
                        Boolean.class,
                        key)) throw rejected("Value date crosses settled interest");
        return new BookingResult(req.refId(), req.eventStatus(), posted);
    }

    private Map<String, List<Long>> post(BookingRequest req, LocalDate bookingDate, String key) {
        assertTradesInstrument(req);
        List<String> pkos =
                jdbc.queryForList(
                        "SELECT DISTINCT pko_code FROM current_order_rule WHERE ref_id = ? AND"
                            + " event_status = ? ORDER BY pko_code",
                        String.class,
                        req.refId(),
                        req.eventStatus());
        if (pkos.isEmpty()) {
            throw rejected(
                    "No PKO routing for (%s, %s)".formatted(req.bizType(), req.eventStatus()));
        }
        List<String> missing =
                jdbc
                        .queryForList(
                                "SELECT book_kind FROM order_required WHERE ref_id = ? ORDER"
                                        + " BY book_kind",
                                String.class,
                                req.refId())
                        .stream()
                        .filter(kind -> !req.amounts().containsKey(kind))
                        .toList();
        if (!missing.isEmpty()) {
            throw rejected("%s requires book kind(s) %s".formatted(req.bizType(), missing));
        }
        Map<String, List<Long>> posted = new LinkedHashMap<>();
        for (String pko : pkos) {
            claimBatch(req.refId(), pko, req.eventStatus(), key, bookingDate);
            List<Movement> cash = new ArrayList<>();
            List<Rule> rules =
                    jdbc.query(
                            """
                            SELECT book_kind, target_role, target_account, side, affects_contractual, affects_actual, (rule_id%2=1)
                            FROM current_order_rule
                            WHERE pko_code = ? AND ref_id = ? AND event_status = ?
                            ORDER BY rule_id""",
                            (rs, i) ->
                                    new Rule(
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getString(3),
                                            rs.getString(4),
                                            rs.getBoolean(5),
                                            rs.getBoolean(6),
                                            rs.getBoolean(7)),
                            pko,
                            req.refId(),
                            req.eventStatus());
            if (rules.isEmpty()) {
                throw rejected(
                        "No booking rules for (%s, %s, %s)"
                                .formatted(pko, req.bizType(), req.eventStatus()));
            }
            List<String> unknownKinds =
                    req.amounts().keySet().stream()
                            .filter(
                                    kind ->
                                            rules.stream()
                                                    .noneMatch(r -> r.bookKind().equals(kind)))
                            .sorted()
                            .toList();
            if (!unknownKinds.isEmpty()) {
                throw rejected(
                        "No %s rule for book kind(s) %s in %s"
                                .formatted(req.bizType(), unknownKinds, pko));
            }
            List<Line> lines = new ArrayList<>();
            for (Rule rule : rules) {
                BigDecimal amount = req.amounts().get(rule.bookKind());
                if (amount == null) {
                    continue;
                }
                BigDecimal signed = "DR".equals(rule.side()) ? amount : amount.negate();
                if (rule.targetRole().equals("MISSING"))
                    throw rejected("No secondary booking rule for book kind " + rule.bookKind());
                if (rule.targetRole().equals("NET_POSITION")
                        || (rule.secondary()
                                && List.of("CLIENT_ACC", "CLIENT_DEPOT")
                                        .contains(rule.targetRole())))
                    throw rejected("NET_POSITION cannot be a secondary destination");
                var target =
                        keeper.resolve(
                                rule.targetRole(),
                                rule.account(),
                                rule.bookKind(),
                                req,
                                pko,
                                bookingDate);
                if (target.clientCash()) {
                    cash.add(
                            new Movement(
                                    target.posId(),
                                    target.asset(),
                                    rule.bookKind(),
                                    rule.affectsContractual() ? signed : BigDecimal.ZERO,
                                    rule.affectsActual() ? signed : BigDecimal.ZERO));
                    continue;
                }
                lines.add(
                        new Line(
                                target.posId(),
                                target.asset(),
                                rule.bookKind(),
                                rule.affectsContractual() ? signed : BigDecimal.ZERO,
                                rule.affectsActual() ? signed : BigDecimal.ZERO,
                                null));
            }
            sweep(lines, cash, req, pko, bookingDate);
            if (lines.isEmpty()) {
                throw rejected(
                        "Nothing to book for (%s, %s) in %s"
                                .formatted(req.bizType(), req.eventStatus(), pko));
            }
            if (cash.isEmpty() && !req.amounts().containsKey("QUANTITY"))
                throw rejected("Missing client cash movement");
            keeper.net(key, pko, cash);
            posted.put(pko, append(req.refId(), pko, req.eventStatus(), bookingDate, lines, key));
        }
        return posted;
    }

    /** Mirrors every not-yet-reversed line of refId, across all PKOs, in this one transaction. */
    private Map<String, List<Long>> storno(String refId, LocalDate bookingDate, String key) {
        return mirrorAll(refId, bookingDate, key, REVERSED);
    }

    private Map<String, List<Long>> mirrorAll(
            String refId, LocalDate bookingDate, String key, String status) {
        Map<String, List<Line>> mirrorsByPko = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT t.tx_id, t.pko_code, t.pos_id, p.asset, t.book_kind, t.contractual_delta, t.actual_delta
                FROM booking_tx t JOIN position p ON p.pos_id = t.pos_id
                WHERE t.ref_id = ? AND t.storno_of IS NULL
                  AND NOT EXISTS (SELECT 1 FROM booking_tx s WHERE s.storno_of = t.tx_id)
                ORDER BY t.pko_code, t.tx_id""",
                rs -> {
                    mirrorsByPko
                            .computeIfAbsent(rs.getString(2), k -> new ArrayList<>())
                            .add(
                                    new Line(
                                            rs.getString(3),
                                            rs.getString(4),
                                            rs.getString(5),
                                            rs.getBigDecimal(6).negate(),
                                            rs.getBigDecimal(7).negate(),
                                            rs.getLong(1)));
                },
                refId);
        Map<String, List<Long>> posted = new LinkedHashMap<>();
        mirrorsByPko.forEach(
                (pko, mirrors) -> {
                    claimBatch(refId, pko, status, key, bookingDate);
                    jdbc.update(
                            """
                            INSERT INTO position_net
                            SELECT ?,n.pko_code,n.pos_id,n.asset,n.book_kind,-sum(n.contractual_delta),-sum(n.actual_delta)
                            FROM position_net n JOIN booking_event e USING(event_key)
                            WHERE e.ref_id=? AND n.pko_code=? GROUP BY n.pko_code,n.pos_id,n.asset,n.book_kind
                            """,
                            key,
                            refId,
                            pko);
                    posted.put(pko, append(refId, pko, status, bookingDate, mirrors, key));
                });
        return posted;
    }

    private void assertTradesInstrument(BookingRequest req) {
        List<String> allowed =
                jdbc.queryForList(
                        "SELECT instrument_type FROM biz_type_instrument WHERE biz_type = ?",
                        String.class,
                        req.bizType());
        if (allowed.isEmpty()) {
            return;
        }
        if (isBlank(req.assetId())) {
            throw rejected("%s requires an assetId".formatted(req.bizType()));
        }
        String type =
                jdbc
                        .queryForList(
                                "SELECT instrument_type FROM security WHERE asset_id = ?",
                                String.class,
                                req.assetId())
                        .stream()
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        rejected(
                                                "assetId %s is not in the security master and is not a security id"
                                                        .formatted(req.assetId())));
        if (!allowed.contains(type)) {
            throw rejected(
                    "%s does not trade %s (%s)".formatted(req.bizType(), type, req.assetId()));
        }
        if (req.amounts().containsKey("ACCRUED_INTEREST") && !"BOND".equals(type)) {
            throw rejected("%s applies to bonds only, not %s".formatted("ACCRUED_INTEREST", type));
        }
        BigDecimal quantity = req.amounts().get("QUANTITY");
        if (("FUTURE".equals(type) || "OPTION".equals(type))
                && quantity != null
                && quantity.stripTrailingZeros().scale() > 0) {
            throw rejected(
                    "%s contracts must be whole, not %s".formatted(type, quantity.toPlainString()));
        }
    }

    @Transactional
    public BookingResult rebook(String ref, LocalDate requested) {
        dev.replica.common.BookScope.control();
        if (isBlank(ref) || ref.startsWith("SYS/")) throw rejected("Invalid order");
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", ref);
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(9182,1)");
        LocalDate today = LocalDate.now(businessClock);
        LocalDate day = requested == null ? today : requested;
        if (day.isAfter(today) || day.isBefore(MIN_BOOKING_DATE))
            throw rejected("Invalid rebook date");
        if (jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM booking_event WHERE ref_id=? AND"
                    + " event_status='REVERSED')",
                Boolean.class,
                ref)) throw rejected("Order already reversed");
        if (jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM legacy_orders_for_review WHERE ref_id=?)",
                Boolean.class,
                ref)) throw rejected("Legacy order requires review");
        var originals =
                jdbc.queryForList(
                        """
                        SELECT event_key FROM booking_event WHERE ref_id=? AND event_status IN ('TEMP_BOOKED','BOOKED')
                        ORDER BY booking_date,recorded_at,event_key
                        """,
                        String.class,
                        ref);
        if (originals.isEmpty()) throw rejected("Nothing to rebook");
        String mirror = copyEvent(originals.getFirst(), "REBOOKED", day);
        costs.lockHolding(mirror);
        var posted = mirrorAll(ref, day, mirror, "REBOOKED");
        int generation =
                jdbc.queryForObject(
                        """
                        INSERT INTO order_generation VALUES(?,1) ON CONFLICT(ref_id)
                        DO UPDATE SET generation=order_generation.generation+1 RETURNING generation
                        """,
                        Integer.class,
                        ref);
        String lastKey = null;
        for (String original : originals) {
            Map<String, BigDecimal> amounts = new TreeMap<>();
            jdbc.query(
                    "SELECT book_kind,amount FROM event_component WHERE event_key=?",
                    rs -> {
                        amounts.put(rs.getString(1), rs.getBigDecimal(2));
                    },
                    original);
            var r =
                    jdbc.queryForObject(
                            """
                            SELECT biz_type,event_status,client_account_id,depot_id,asset_id,currency,counter_currency
                            FROM booking_event WHERE event_key=?
                            """,
                            (rs, i) ->
                                    new BookingRequest(
                                            ref,
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getString(3),
                                            amounts,
                                            day,
                                            rs.getString(4),
                                            rs.getString(5),
                                            null,
                                            null,
                                            null,
                                            null,
                                            rs.getString(6),
                                            rs.getString(7),
                                            null,
                                            null,
                                            null,
                                            null,
                                            null),
                            original);
            if (original.equals(originals.getFirst())) orders.snapshotRules(r, generation);
            String key = copyEvent(original, "REPLAY", day);
            lastKey = key;
            jdbc.update("INSERT INTO replay_event VALUES(?,?,?)", key, original, generation);
            jdbc.update(
                    "INSERT INTO event_component SELECT ?,book_kind,amount FROM event_component"
                        + " WHERE event_key=?",
                    key,
                    original);
            post(r, day, key)
                    .forEach(
                            (pko, ids) ->
                                    posted.computeIfAbsent(pko, x -> new ArrayList<>())
                                            .addAll(ids));
        }
        if (jdbc.queryForObject(
                "SELECT biz_type LIKE 'SEC_%' FROM booking_event WHERE event_key=?",
                Boolean.class, lastKey)) costs.verify(lastKey);
        return new BookingResult(ref, "REBOOKED", posted);
    }

    private String copyEvent(String original, String status, LocalDate day) {
        String key = java.util.UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,biz_type,
                    client_account_id,depot_id,asset_id,currency,counter_currency,booking_date,actor,value_date)
                SELECT ?,ref_id,?,'INTERNAL',1,payload_hash,biz_type,client_account_id,depot_id,asset_id,currency,
                    counter_currency,?,?,value_date FROM booking_event WHERE event_key=?
                """,
                key,
                status,
                day,
                dev.replica.common.BookScope.actor(),
                original);
        return key;
    }

    private void sweep(
            List<Line> lines, List<Movement> cash, BookingRequest req, String pko, LocalDate date) {
        for (var pos : cash.stream().map(Movement::posId).distinct().toList()) {
            var components = cash.stream().filter(m -> m.posId().equals(pos)).toList();
            Movement first = components.getFirst();
            var net = keeper.resolve("NET_POSITION", "ACC_NET", first.kind(), req, pko, date);
            BigDecimal contract = BigDecimal.ZERO, actual = BigDecimal.ZERO;
            for (var m : components) {
                lines.add(
                        new Line(
                                net.posId(),
                                m.asset(),
                                m.kind(),
                                m.contractual(),
                                m.actual(),
                                null));
                contract = contract.add(m.contractual());
                actual = actual.add(m.actual());
            }
            lines.add(
                    new Line(
                            net.posId(),
                            first.asset(),
                            "TOTAL",
                            contract.negate(),
                            actual.negate(),
                            null));
            lines.add(new Line(pos, first.asset(), "TOTAL", contract, actual, null));
        }
    }

    private void claimBatch(String ref, String pko, String status, String key, LocalDate date) {
        if (jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE pko_code=? AND as_of>=?)",
                Boolean.class,
                pko,
                date)) throw rejected("Position period already frozen");
        jdbc.update(
                "INSERT INTO booking_batch(ref_id,pko_code,event_status,event_key,generation)"
                    + " VALUES(?,?,?,?,coalesce((SELECT generation FROM order_generation WHERE"
                    + " ref_id=?),0))",
                ref,
                pko,
                status,
                key,
                ref);
    }

    private List<Long> append(
            String refId,
            String pko,
            String eventStatus,
            LocalDate bookingDate,
            List<Line> lines,
            String key) {
        // Journal dates of one order never go backwards, so as-of-date views replay it in a
        // meaningful order.
        LocalDate latest =
                jdbc.queryForObject(
                        "SELECT max(booking_date) FROM booking_tx WHERE ref_id = ?",
                        LocalDate.class,
                        refId);
        if (latest != null && bookingDate.isBefore(latest)) {
            throw rejected(
                    "bookingDate %s is before %s, the latest booking of %s"
                            .formatted(bookingDate, latest, refId));
        }
        // Debits equal credits per asset: each currency must net to zero, and each security's
        // quantities net to zero.
        Map<String, BigDecimal[]> netByAsset = new TreeMap<>();
        for (Line line : lines) {
            BigDecimal[] net =
                    netByAsset.computeIfAbsent(
                            line.asset(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            net[0] = net[0].add(line.contractualDelta());
            net[1] = net[1].add(line.actualDelta());
        }
        netByAsset.forEach(
                (asset, net) -> {
                    if (net[0].signum() != 0 || net[1].signum() != 0) {
                        throw rejected(
                                "Unbalanced booking for (%s, %s, %s) in %s: contractual net %s, actual net %s"
                                        .formatted(refId, pko, eventStatus, asset, net[0], net[1]));
                    }
                });
        List<Long> txIds = new ArrayList<>();
        // TreeMap: apply deltas in stable position order within a batch.
        Map<String, BigDecimal[]> netByPosition = new TreeMap<>();
        for (Line line : lines) {
            txIds.add(
                    jdbc.queryForObject(
                            """
                            INSERT INTO booking_tx (ref_id, pko_code, event_status, pos_id, book_kind, booking_date,
                                                    contractual_delta, actual_delta, storno_of, event_key,generation)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,coalesce((SELECT generation FROM order_generation WHERE ref_id=?),0))
                            RETURNING tx_id""",
                            Long.class,
                            refId,
                            pko,
                            eventStatus,
                            line.posId(),
                            line.bookKind(),
                            bookingDate,
                            line.contractualDelta(),
                            line.actualDelta(),
                            line.stornoOf(),
                            key,
                            refId));
            BigDecimal[] net =
                    netByPosition.computeIfAbsent(
                            line.posId(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            net[0] = net[0].add(line.contractualDelta());
            net[1] = net[1].add(line.actualDelta());
        }
        // Post exactly one client movement per asset. The component lines remain available for
        // drilldown.
        jdbc.query(
                """
                SELECT pos_id,-contractual_delta,-actual_delta FROM position_net
                WHERE event_key=? AND pko_code=? AND book_kind='SWEEP'
                """,
                rs -> {
                    String pos = rs.getString(1);
                    var expected = netByPosition.get(pos);
                    BigDecimal contractual = rs.getBigDecimal(2);
                    BigDecimal actual = rs.getBigDecimal(3);
                    if (expected == null
                            || expected[0].compareTo(contractual) != 0
                            || expected[1].compareTo(actual) != 0) {
                        throw rejected("Net sweep differs from journal for " + pos);
                    }
                    netByPosition.put(pos, new BigDecimal[] {contractual, actual});
                },
                key,
                pko);
        netByPosition.forEach((id, net) -> keeper.apply(id, net[0], net[1]));
        return txIds;
    }

    // Only the bank's FX clearing exposure is reclassified. Other cash positions
    // already flow into the GL at their closing rate. Do not translate them twice.
    String adjustFx(String pko, LocalDate day, BigDecimal contract, BigDecimal actual) {
        String key = java.util.UUID.randomUUID().toString();
        String ref = "SYS/FX/" + key;
        String clearing = internalPosition(pko, "FX_CLEARING");
        String pnl = internalPosition(pko, "FX_PNL");
        jdbc.update(
                """
                INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,
                    biz_type,client_account_id,currency,booking_date,actor)
                VALUES(?,?,'REVALUED','INTERNAL',1,?,'FX_REVALUATION','ACC_FX','USD',?,?)
                """,
                key,
                ref,
                OrderLedger.hash(pko, day, contract, actual),
                day,
                dev.replica.common.BookScope.actor());
        claimBatch(ref, pko, "REVALUED", key, day);
        append(
                ref,
                pko,
                "REVALUED",
                day,
                List.of(
                        new Line(
                                clearing,
                                "USD",
                                "FX_REVALUATION",
                                contract.negate(),
                                actual.negate(),
                                null),
                        new Line(pnl, "USD", "FX_REVALUATION", contract, actual, null)),
                key);
        return key;
    }

    private String internalPosition(String pko, String type) {
        return jdbc.queryForObject(
                "SELECT pos_id FROM position WHERE pko_code=? AND pos_type=? AND asset='USD'",
                String.class,
                pko,
                type);
    }

    /**
     * Reuse the same per-asset checks, append-only journal and balance updates as trade booking.
     */
    String postPeriod(String pko, LocalDate day, PeriodPostings.Entry entry) {
        String key = java.util.UUID.randomUUID().toString();
        String ref = "SYS/PERIOD/" + key;
        String account =
                jdbc.queryForObject(
                        """
                        SELECT a.account_id FROM position a JOIN position b USING(pko_code,asset)
                        WHERE a.pos_id=? AND b.pos_id=? AND a.pko_code=? AND a.asset=?
                        """,
                        String.class,
                        entry.source(),
                        entry.destination(),
                        pko,
                        entry.asset());
        jdbc.update(
                """
                INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,
                    biz_type,client_account_id,currency,booking_date,value_date,actor)
                VALUES(?,?,'POSTED','INTERNAL',1,?,?,?,?,?,?,?)
                """,
                key,
                ref,
                OrderLedger.hash(pko, day, entry),
                entry.kind(),
                account,
                entry.asset(),
                day,
                entry.end(),
                dev.replica.common.BookScope.actor());
        claimBatch(ref, pko, "POSTED", key, day);
        var lines =
                List.of(
                        new Line(
                                entry.source(),
                                entry.asset(),
                                entry.kind(),
                                entry.contractual(),
                                entry.actual(),
                                null),
                        new Line(
                                entry.destination(),
                                entry.asset(),
                                entry.kind(),
                                entry.contractual().negate(),
                                entry.actual().negate(),
                                null));
        if (!entry.kind().equals("YEAR_END")) {
            keeper.net(
                    key,
                    pko,
                    List.of(
                            new Movement(
                                    entry.source(),
                                    entry.asset(),
                                    entry.kind(),
                                    entry.contractual(),
                                    entry.actual())));
        }
        append(ref, pko, "POSTED", day, lines, key);
        return key;
    }

    void undoPeriod(String key, LocalDate date) {
        String ref =
                jdbc.queryForObject(
                        "SELECT ref_id FROM booking_event WHERE event_key=? AND source='INTERNAL'",
                        String.class,
                        key);
        String reverseKey = java.util.UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,
                    biz_type,client_account_id,currency,booking_date,value_date,actor)
                SELECT ?,ref_id,'REVERSED','INTERNAL',1,?,biz_type,client_account_id,currency,?,value_date,?
                FROM booking_event WHERE event_key=?
                """,
                reverseKey,
                OrderLedger.hash(key, date),
                date,
                dev.replica.common.BookScope.actor(),
                key);
        if (storno(ref, date, reverseKey).isEmpty()) throw rejected("Missing original adjustment");
    }

    public record Correction(
            String refId,
            String component,
            String targetRole,
            String maker,
            String checker,
            String reason,
            LocalDate bookingDate) {}

    public record Transfer(
            long originalTx,
            String pko,
            String asset,
            String fromPosition,
            String toPosition,
            BigDecimal contractual,
            BigDecimal actual) {}

    /** Reclassify a settled charge without changing customer cash or acquisition costs. */
    @Transactional
    public List<Transfer> rebook(Correction request, boolean preview) {
        if (isBlank(request.refId())
                || isBlank(request.component())
                || isBlank(request.targetRole())
                || !List.of("FEE", "EXTERNAL_FEE", "TAX").contains(request.component())
                || !List.of("FEE_INCOME", "TAX_PAYABLE", "EXTERNAL_PAYABLE")
                        .contains(request.targetRole())) {
            throw rejected("Rebook requires a charge and an internal charge role");
        }
        if (!preview
                && (isBlank(request.reason())
                        || isBlank(request.maker())
                        || isBlank(request.checker())
                        || request.maker().strip().equalsIgnoreCase(request.checker().strip()))) {
            throw rejected("Separate maker, checker and reason required");
        }
        LocalDate date =
                request.bookingDate() == null
                        ? LocalDate.now(businessClock)
                        : request.bookingDate();
        if (date.isAfter(LocalDate.now(businessClock))) throw rejected("Future correction");
        String ref = request.refId();
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", ref);
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(9182,1)");
        if (jdbc.queryForObject(
                """
                SELECT EXISTS(SELECT FROM legacy_orders_for_review WHERE ref_id=?)
                    OR NOT EXISTS(SELECT FROM booking_event WHERE ref_id=? AND event_status='BOOKED')
                """,
                Boolean.class,
                ref,
                ref)) throw rejected("Original settlement required");
        if (jdbc.queryForObject(
                """
                SELECT EXISTS(SELECT FROM position_open_item WHERE ref_id=? AND remaining<>0)
                    OR EXISTS(SELECT FROM booking_event WHERE ref_id=? AND event_status='REVERSED')
                """,
                Boolean.class,
                ref,
                ref)) throw rejected("Correction requires a settled active order");
        List<Transfer> transfers =
                jdbc.query(
                        """
                        SELECT t.tx_id,t.pko_code,p.asset,t.pos_id,d.pos_id,t.contractual_delta,t.actual_delta
                        FROM booking_tx t JOIN position p ON t.pos_id=p.pos_id
                        JOIN system_account a ON a.role=?
                        JOIN position d ON d.account_id=a.account_id AND d.pos_type=a.role AND d.asset=p.asset
                          AND d.pko_code=t.pko_code AND d.pos_id<>p.pos_id
                        JOIN position_container c ON c.container_id=d.container_id
                          AND ? BETWEEN c.valid_from AND coalesce(c.valid_to,'infinity')
                        WHERE t.ref_id=? AND NOT EXISTS(SELECT FROM booking_tx s WHERE s.storno_of=t.tx_id) AND t.book_kind=? AND t.event_status IN ('TEMP_BOOKED','BOOKED')
                          AND p.pos_type IN ('FEE_INCOME','TAX_PAYABLE','EXTERNAL_PAYABLE')
                          AND NOT EXISTS (SELECT FROM position_rebook r WHERE r.original_tx=t.tx_id)
                        ORDER BY t.pko_code,t.tx_id
                        """,
                        (rs, i) ->
                                new Transfer(
                                        rs.getLong(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getBigDecimal(6),
                                        rs.getBigDecimal(7)),
                        request.targetRole(),
                        date,
                        ref,
                        request.component());
        int expected =
                jdbc.queryForObject(
                        """
                        SELECT count(*) FROM booking_tx t JOIN position p USING(pos_id) WHERE t.ref_id=?
                          AND NOT EXISTS(SELECT FROM booking_tx s WHERE s.storno_of=t.tx_id)
                          AND t.book_kind=? AND t.event_status IN ('TEMP_BOOKED','BOOKED')
                          AND p.pos_type IN ('FEE_INCOME','TAX_PAYABLE','EXTERNAL_PAYABLE')
                        """,
                        Integer.class,
                        ref,
                        request.component());
        if (expected == 0 || transfers.size() != expected)
            throw rejected("Missing charge, target or already corrected");
        String previewHash = OrderLedger.hash(transfers);
        if (preview) {
            if (dev.replica.common.BookScope.token() != null && !isBlank(request.reason())) {
                jdbc.update(
                        """
                        INSERT INTO rebook_request VALUES(?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                        """,
                        ref,
                        request.component(),
                        request.targetRole(),
                        date,
                        dev.replica.common.BookScope.actor(),
                        request.reason(),
                        previewHash);
            }
            return transfers;
        }
        if (dev.replica.common.BookScope.token() != null
                && !jdbc.queryForObject(
                        """
                        SELECT EXISTS(SELECT FROM rebook_request WHERE ref_id=? AND component=? AND target_role=?
                            AND effective=? AND maker=? AND reason=? AND preview_hash=?)
                        """,
                        Boolean.class,
                        ref,
                        request.component(),
                        request.targetRole(),
                        date,
                        request.maker(),
                        request.reason(),
                        previewHash)) throw rejected("Independent rebook request required");
        if (dev.replica.common.BookScope.token() != null
                && !request.checker().equals(dev.replica.common.BookScope.actor()))
            throw rejected("Checker identity mismatch");
        String key = java.util.UUID.randomUUID().toString();
        jdbc.update(
                """
                INSERT INTO booking_event(event_key,ref_id,event_status,source,event_version,payload_hash,
                        biz_type,client_account_id,depot_id,asset_id,currency,booking_date,actor)
                SELECT ?,ref_id,'REBOOK','INTERNAL',1,?,biz_type,client_account_id,depot_id,asset_id,currency,?,?
                FROM booking_event WHERE ref_id=? AND event_status='BOOKED' LIMIT 1
                """,
                key,
                OrderLedger.hash(request),
                date,
                dev.replica.common.BookScope.actor(),
                ref);
        String previous = null;
        for (Transfer t : transfers) {
            if (!t.pko().equals(previous)) claimBatch(ref, t.pko(), "REBOOK", key, date);
            previous = t.pko();
            var pair =
                    List.of(
                            new Line(
                                    t.fromPosition(),
                                    t.asset(),
                                    request.component(),
                                    t.contractual().negate(),
                                    t.actual().negate(),
                                    null),
                            new Line(
                                    t.toPosition(),
                                    t.asset(),
                                    request.component(),
                                    t.contractual(),
                                    t.actual(),
                                    null));
            var ids = append(ref, t.pko(), "REBOOK", date, pair, key);
            jdbc.update(
                    "INSERT INTO position_rebook VALUES(?,?,?,?,?,?)",
                    t.originalTx(),
                    ids.get(0),
                    ids.get(1),
                    request.maker(),
                    request.checker(),
                    request.reason());
        }
        return transfers;
    }

    private static void validate(BookingRequest req) {
        if (isBlank(req.refId())
                || isBlank(req.bizType())
                || isBlank(req.eventStatus())
                || isBlank(req.clientAccountId())) {
            throw rejected("refId, bizType, eventStatus and clientAccountId are required");
        }
        if (req.amounts() == null) {
            throw rejected("amounts is required");
        }
        req.amounts()
                .forEach(
                        (kind, amount) -> {
                            if (isBlank(kind)
                                    || amount == null
                                    || amount.signum() <= 0
                                    || amount.stripTrailingZeros().scale() > 12
                                    || amount.compareTo(MAX_AMOUNT) >= 0) {
                                throw rejected(
                                        "Amount for %s must be positive, below 1E17, with at most 12 decimals"
                                                .formatted(kind));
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
