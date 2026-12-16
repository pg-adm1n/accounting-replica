package dev.replica.gl;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
class GlController {

    private final BalanceEngine balanceEngine;

    GlController(BalanceEngine balanceEngine) {
        this.balanceEngine = balanceEngine;
    }

    /** GL report, live or as of the end of {@code asOf}. */
    @GetMapping("/gl/{balstruId}")
    BalanceEngine.Report gl(
            @PathVariable String balstruId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate asOf) {
        return balanceEngine.generate(balstruId, asOf);
    }

    @org.springframework.web.bind.annotation.PostMapping("/gl/{balstruId}/publications")
    BalanceEngine.Published publish(@PathVariable String balstruId, @RequestParam LocalDate asOf) {
        return balanceEngine.publish(balstruId, asOf);
    }

    @GetMapping("/gl/{balstruId}/publications/{id}")
    BalanceEngine.Published published(@PathVariable String balstruId, @PathVariable long id) {
        return balanceEngine.published(balstruId, id);
    }

    /** Drill-down: which positions, and through which rule, make up one account's amount. */
    @GetMapping("/gl/{balstruId}/accounts/{balaccId}")
    BalanceEngine.Drilldown account(
            @PathVariable String balstruId,
            @PathVariable String balaccId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate asOf) {
        return balanceEngine.drilldown(balstruId, balaccId, asOf);
    }
}
