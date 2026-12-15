package dev.replica.accounting;

import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;
import dev.replica.common.PositionView;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class AccountingController {

    /** One journal line, for drill-down from a GL account or an order. */
    record BookingLine(long txId, String refId, String pkoCode, String eventStatus, int generation, String posId,
                       String bookKind, LocalDate bookingDate, BigDecimal contractualDelta, BigDecimal actualDelta,
                       Long stornoOf) {
    }

    private static final String LINE_COLUMNS = """
            SELECT tx_id, ref_id, pko_code, event_status, generation, pos_id, book_kind, booking_date,
                   contractual_delta, actual_delta, storno_of
            FROM booking_tx""";

    private final BookEngine bookEngine;
    private final JdbcTemplate jdbc;

    AccountingController(BookEngine bookEngine, JdbcTemplate jdbc) {
        this.bookEngine = bookEngine;
        this.jdbc = jdbc;
    }

    @PostMapping("/bookings")
    BookingResult book(@RequestBody BookingRequest request) {
        return bookEngine.book(request);
    }

    /** Mirror the order's current bookings and post its events again with the rules in force now. */
    @PostMapping("/bookings/{refId}/rebook")
    BookingResult rebook(@PathVariable String refId,
                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bookingDate) {
        return bookEngine.rebook(refId, bookingDate);
    }

    /** Live positions, or with {@code asOf} the balances rebuilt from journal lines booked up to that date. */
    @GetMapping("/positions")
    List<PositionView> positions(@RequestParam String pko,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        if (asOf == null) {
            return jdbc.query("""
                    SELECT pos_id, account_id, pko_code, pos_type, asset, asset_kind,
                           contractual_balance, actual_balance, version
                    FROM position WHERE pko_code = ? ORDER BY pos_id""",
                    (rs, i) -> new PositionView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getBigDecimal(7), rs.getBigDecimal(8), rs.getLong(9)),
                    pko);
        }
        return jdbc.query("""
                SELECT p.pos_id, p.account_id, p.pko_code, p.pos_type, p.asset, p.asset_kind,
                       COALESCE(SUM(t.contractual_delta), 0.00), COALESCE(SUM(t.actual_delta), 0.00)
                FROM position p
                LEFT JOIN booking_tx t ON t.pos_id = p.pos_id AND t.booking_date <= ?
                WHERE p.pko_code = ?
                GROUP BY p.pos_id
                ORDER BY p.pos_id""",
                (rs, i) -> new PositionView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getBigDecimal(7), rs.getBigDecimal(8), null),
                asOf, pko);
    }

    /** Journal lines of one order across all PKOs, or of one position (optionally up to {@code asOf}). */
    @GetMapping("/bookings")
    List<BookingLine> bookings(@RequestParam(required = false) String refId,
                               @RequestParam(required = false) String posId,
                               @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        if ((refId == null) == (posId == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give exactly one of refId or posId");
        }
        return refId != null
                ? jdbc.query(LINE_COLUMNS + " WHERE ref_id = ? AND booking_date <= coalesce(?, booking_date) ORDER BY tx_id",
                        AccountingController::line, refId, asOf)
                : jdbc.query(LINE_COLUMNS + " WHERE pos_id = ? AND booking_date <= coalesce(?, booking_date) ORDER BY tx_id",
                        AccountingController::line, posId, asOf);
    }

    private static BookingLine line(ResultSet rs, int i) throws SQLException {
        return new BookingLine(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                rs.getString(6), rs.getString(7), rs.getObject(8, LocalDate.class), rs.getBigDecimal(9), rs.getBigDecimal(10),
                rs.getObject(11, Long.class));
    }
}
