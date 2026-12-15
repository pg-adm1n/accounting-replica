package dev.replica.gl;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class GlController {

    private final BalanceEngine balanceEngine;

    GlController(BalanceEngine balanceEngine) {
        this.balanceEngine = balanceEngine;
    }

    @GetMapping("/gl/{balstruId}")
    BalanceEngine.Report gl(@PathVariable String balstruId) {
        return balanceEngine.generate(balstruId);
    }
}
