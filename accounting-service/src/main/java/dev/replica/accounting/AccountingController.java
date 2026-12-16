package dev.replica.accounting;

import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;
import dev.replica.common.PositionBatch;
import dev.replica.common.PositionBatch.Totals;
import dev.replica.common.PositionView;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.TreeMap;

@RestController
class AccountingController {

    /** One journal line, for drill-down from a GL account or an order. */
    record BookingLine(
            long txId,
            String refId,
            String pkoCode,
            String eventStatus,
            String posId,
            String bookKind,
            LocalDate bookingDate,
            BigDecimal contractualDelta,
            BigDecimal actualDelta,
            Long stornoOf,
            String eventKey,
            int generation) {}

    private static final String LINE_COLUMNS =
            """
            SELECT tx_id, ref_id, pko_code, event_status, pos_id, book_kind, booking_date,
                   contractual_delta, actual_delta, storno_of, event_key,generation
            FROM booking_tx""";

    private final BookEngine bookEngine;
    private final JdbcTemplate jdbc;

    private final Clock clock;
    private final MarketData market;

    AccountingController(BookEngine bookEngine, JdbcTemplate jdbc, Clock clock, MarketData market) {
        this.clock = clock;
        this.market = market;
        this.bookEngine = bookEngine;
        this.jdbc = jdbc;
    }

    @PostMapping("/bookings")
    BookingResult book(@RequestBody BookingRequest request) {
        return bookEngine.book(request);
    }

    @PostMapping("/bookings/{refId}/rebook")
    BookingResult regenerate(
            @org.springframework.web.bind.annotation.PathVariable String refId,
            @RequestParam(required = false) LocalDate bookingDate) {
        return bookEngine.rebook(refId, bookingDate);
    }

    @PostMapping("/bookings/rebook")
    List<BookEngine.Transfer> rebook(
            @RequestBody BookEngine.Correction request,
            @RequestParam(defaultValue = "true") boolean preview) {
        return bookEngine.rebook(request, preview);
    }

    /**
     * Live positions, or with {@code asOf} the balances rebuilt from journal lines booked up to
     * that date.
     */
    @GetMapping("/positions")
    List<PositionView> positions(
            @RequestParam String pko,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate asOf) {
        requirePko(pko);
        if (asOf == null) {
            return jdbc.query(
                    """
                    SELECT pos_id, account_id, pko_code, pos_type, asset, asset_kind,
                           contractual_balance, actual_balance, version, container_id
                    FROM position WHERE pko_code = ? ORDER BY pos_id""",
                    (rs, i) ->
                            new PositionView(
                                    rs.getString(1),
                                    rs.getString(2),
                                    rs.getString(3),
                                    rs.getString(4),
                                    rs.getString(5),
                                    rs.getString(6),
                                    rs.getBigDecimal(7),
                                    rs.getBigDecimal(8),
                                    rs.getLong(9),
                                    rs.getString(10)),
                    pko);
        }
        return jdbc.query(
                """
                WITH latest AS (
                    SELECT snapshot_id,as_of FROM active_snapshot
                    WHERE pko_code=? AND as_of<=? ORDER BY as_of DESC LIMIT 1)
                SELECT p.pos_id,p.account_id,p.pko_code,p.pos_type,p.asset,p.asset_kind,
                       coalesce(b.contractual,0)+coalesce(sum(t.contractual_delta),0),
                       coalesce(b.actual,0)+coalesce(sum(t.actual_delta),0),p.container_id
                FROM position p LEFT JOIN latest s ON true
                LEFT JOIN position_pillar b ON b.snapshot_id=s.snapshot_id AND b.pos_id=p.pos_id
                LEFT JOIN booking_tx t ON t.pos_id=p.pos_id AND t.booking_date<=?
                     AND t.booking_date>coalesce(s.as_of,'-infinity')
                WHERE p.pko_code=?
                GROUP BY p.pos_id,b.contractual,b.actual ORDER BY p.pos_id""",
                (rs, i) ->
                        new PositionView(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getString(6),
                                rs.getBigDecimal(7),
                                rs.getBigDecimal(8),
                                null,
                                rs.getString(9)),
                pko,
                asOf,
                asOf,
                pko);
    }

    void requirePko(String pko) {
        if (!jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM pko WHERE pko_code=?)", Boolean.class, pko)) {
            throw BookEngine.rejected("Unknown PKO " + pko);
        }
    }

    @GetMapping("/positions/batch")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PositionBatch batch(
            @RequestParam String pko, @RequestParam(required = false) LocalDate asOf) {
        LocalDate date = asOf == null ? LocalDate.now(clock) : asOf;
        List<PositionView> rows = positions(pko, asOf);
        var rates = new TreeMap<String, BigDecimal>();
        var totals = new TreeMap<String, Totals>();
        for (var p : rows) {
            totals.merge(
                    p.asset(),
                    new Totals(p.contractualBalance().abs(), p.actualBalance().abs()),
                    (a, b) ->
                            new Totals(
                                    a.contractual().add(b.contractual()),
                                    a.actual().add(b.actual())));
            if (p.assetKind().equals("CASH")
                    && (p.contractualBalance().signum() != 0 || p.actualBalance().signum() != 0)) {
                rates.computeIfAbsent(p.asset(), a -> market.quote(a, date).price());
            }
        }
        Long snapshot =
                jdbc.queryForObject(
                        """
                        SELECT max(snapshot_id) FROM active_snapshot JOIN period_close USING(snapshot_id)
                        WHERE pko_code=? AND as_of=?
                        """,
                        Long.class,
                        pko,
                        date);
        return new PositionBatch(
                pko,
                date,
                rows.size(),
                rows,
                rates,
                totals,
                dev.replica.common.BookScope.scope(),
                snapshot);
    }

    /**
     * Journal lines of one order across all PKOs, or of one position (optionally up to {@code
     * asOf}).
     */
    @GetMapping("/bookings")
    List<BookingLine> bookings(
            @RequestParam(required = false) String refId,
            @RequestParam(required = false) String posId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate asOf) {
        if ((refId == null) == (posId == null)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Give exactly one of refId or posId");
        }
        return refId != null
                ? jdbc.query(
                        LINE_COLUMNS
                                + " WHERE ref_id = ? AND booking_date <= coalesce(?, booking_date)"
                                + " ORDER BY tx_id",
                        AccountingController::line,
                        refId,
                        asOf)
                : jdbc.query(
                        LINE_COLUMNS
                                + " WHERE pos_id = ? AND booking_date <= coalesce(?, booking_date)"
                                + " ORDER BY tx_id",
                        AccountingController::line,
                        posId,
                        asOf);
    }

    private static BookingLine line(ResultSet rs, int i) throws SQLException {
        return new BookingLine(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getObject(7, LocalDate.class),
                rs.getBigDecimal(8),
                rs.getBigDecimal(9),
                rs.getObject(10, Long.class),
                rs.getString(11),
                rs.getInt(12));
    }
}
