package dev.replica.gl;

import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class GlController {

    private final BalanceEngine balanceEngine;

    GlController(BalanceEngine balanceEngine) {
        this.balanceEngine = balanceEngine;
    }

    /** GL report, live or as of the end of {@code asOf}. */
    @GetMapping("/gl/{balstruId}")
    BalanceEngine.Report gl(@PathVariable String balstruId,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return balanceEngine.generate(balstruId, asOf);
    }

    /** Drill-down: which positions, and through which rule, make up one account's amount. */
    @GetMapping("/gl/{balstruId}/accounts/{balaccId}")
    BalanceEngine.Drilldown account(@PathVariable String balstruId, @PathVariable String balaccId,
                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        return balanceEngine.drilldown(balstruId, balaccId, asOf);
    }
}
