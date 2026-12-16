package dev.replica.common;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public record PositionBatch(
        String pko,
        LocalDate date,
        int count,
        List<PositionView> positions,
        Map<String, BigDecimal> usdRates,
        Map<String, Totals> controls,
        String scope,
        Long closedSnapshot) {
    public record Totals(BigDecimal contractual, BigDecimal actual) {}
}
