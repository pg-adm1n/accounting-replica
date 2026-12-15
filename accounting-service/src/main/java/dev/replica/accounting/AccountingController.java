package dev.replica.accounting;

import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;
import dev.replica.common.PositionView;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AccountingController {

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

    @GetMapping("/positions")
    List<PositionView> positions(@RequestParam String pko) {
        return jdbc.query("""
                SELECT pos_id, account_id, pko_code, pos_type, currency,
                       contractual_balance, actual_balance, version
                FROM position WHERE pko_code = ? ORDER BY pos_id""",
                (rs, i) -> new PositionView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getBigDecimal(6), rs.getBigDecimal(7), rs.getLong(8)),
                pko);
    }
}
