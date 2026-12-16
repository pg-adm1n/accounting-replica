package dev.replica.gl;

import dev.replica.common.PositionBatch;
import dev.replica.common.PositionBatch.Totals;
import dev.replica.common.PositionView;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only GL: pulls one PKO's positions from accounting-service (live, or rebuilt as of a date)
 * and maps them onto a BALSTRU chart. Never writes back to accounting.
 *
 * <p>Amounts roll up as raw debit-positive balances; each account is then presented by its own
 * balance side (D shows the raw balance, C shows it negated), so debit and credit accounts can
 * share an owner. Rules naming an account (a ledger container) win over rules naming a position
 * type. Securities are custody holdings: they map only to OFF_BALANCE accounts, in quantities, and
 * that section must net to zero on its own.
 */
@Service
class BalanceEngine {

    record Structure(String name, String pkoCode, String basis) {}

    record Rule(String accountId, String posType, String side, String target, String container) {}

    record Node(
            String balaccId,
            String parentId,
            String name,
            String nodeType,
            String category,
            String credDeb,
            boolean closed) {}

    record Account(
            String balaccId,
            String parentId,
            String name,
            String nodeType,
            String category,
            String credDeb,
            boolean closed,
            BigDecimal amount) {}

    record Report(
            String balstruId,
            String name,
            String pkoCode,
            String basis,
            LocalDate asOf,
            List<Account> accounts,
            BigDecimal assets,
            BigDecimal liabilitiesAndPnl,
            List<String> unmappedPositions,
            boolean balanced) {}

    /**
     * One position's share of a leaf account: its debit-positive balance, the rule side it matched,
     * and the amount it adds as presented.
     */
    record Contribution(
            String leafId,
            String posId,
            String accountId,
            String posType,
            String asset,
            String ruleSide,
            BigDecimal balance,
            BigDecimal presentedAmount,
            String containerId,
            String currency,
            BigDecimal rate,
            BigDecimal raw) {}

    record Drilldown(
            String balstruId,
            String balaccId,
            String name,
            String nodeType,
            String category,
            LocalDate asOf,
            BigDecimal amount,
            List<Contribution> contributions) {}

    /** {@code raw} holds debit-positive balances per account, rolled up the tree. */
    private record Computation(
            Structure structure,
            List<Node> nodes,
            Map<String, BigDecimal> raw,
            List<Contribution> contributions,
            List<String> unmapped,
            Long snapshot,
            List<Rule> rules) {}

    private final JdbcTemplate jdbc;
    private final RestClient accounting;

    private final tools.jackson.databind.json.JsonMapper json;

    BalanceEngine(
            JdbcTemplate jdbc,
            RestClient accountingClient,
            tools.jackson.databind.json.JsonMapper json) {
        this.json = json;
        this.jdbc = jdbc;
        this.accounting = accountingClient;
    }

    Report generate(String balstruId, LocalDate asOf) {
        return report(balstruId, asOf, compute(balstruId, asOf));
    }

    private Report report(String balstruId, LocalDate asOf, Computation c) {
        BigDecimal assets = BigDecimal.ZERO;
        BigDecimal liabilitiesAndPnl = BigDecimal.ZERO;
        BigDecimal offBalanceNet = BigDecimal.ZERO;
        List<Account> accounts = new ArrayList<>();
        for (Node n : c.nodes()) {
            BigDecimal raw = c.raw().get(n.balaccId());
            accounts.add(
                    new Account(
                            n.balaccId(),
                            n.parentId(),
                            n.name(),
                            n.nodeType(),
                            n.category(),
                            n.credDeb(),
                            n.closed(),
                            presented(n, raw)));
            if (n.parentId() == null) {
                switch (n.category()) {
                    case "ASSET" -> assets = assets.add(raw);
                    case "OFF_BALANCE" -> offBalanceNet = offBalanceNet.add(raw);
                    default -> liabilitiesAndPnl = liabilitiesAndPnl.subtract(raw);
                }
            }
        }
        // Debits equal credits on the balance sheet, and separately in the off-balance section.
        var byAsset = new HashMap<String, BigDecimal>();
        c.contributions().stream()
                .filter(x -> x.rate() == null)
                .forEach(x -> byAsset.merge(x.asset(), x.balance(), BigDecimal::add));
        boolean balanced =
                byAsset.values().stream().allMatch(x -> x.signum() == 0)
                        && assets.compareTo(liabilitiesAndPnl) == 0
                        && offBalanceNet.signum() == 0
                        && c.unmapped().isEmpty();
        return new Report(
                balstruId,
                c.structure().name(),
                c.structure().pkoCode(),
                c.structure().basis(),
                asOf,
                accounts,
                scaled(assets),
                scaled(liabilitiesAndPnl),
                c.unmapped(),
                balanced);
    }

    /**
     * The positions behind one account; for an OWNER node, the positions behind every leaf below
     * it.
     */
    Drilldown drilldown(String balstruId, String balaccId, LocalDate asOf) {
        Computation c = compute(balstruId, asOf);
        Node node =
                c.nodes().stream()
                        .filter(n -> n.balaccId().equals(balaccId))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.NOT_FOUND,
                                                "Unknown account %s in %s"
                                                        .formatted(balaccId, balstruId)));
        List<Contribution> below =
                c.contributions().stream()
                        .filter(con -> isSameOrBelow(con.leafId(), balaccId, c.nodes()))
                        .toList();
        return new Drilldown(
                balstruId,
                balaccId,
                node.name(),
                node.nodeType(),
                node.category(),
                asOf,
                presented(node, c.raw().get(balaccId)),
                below);
    }

    record Published(
            long id,
            long snapshotId,
            Report report,
            List<Contribution> contributions,
            List<Rule> rules) {}

    record Contents(Report report, List<Contribution> contributions, List<Rule> rules) {}

    @org.springframework.transaction.annotation.Transactional(
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Published publish(String chart, LocalDate day) {
        Computation c = compute(chart, day);
        if (c.snapshot() == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Closed cutoff required");
        Report report = report(chart, day, c);
        if (!report.balanced())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Incomplete report");
        var payload = json.writeValueAsString(new Contents(report, c.contributions(), c.rules()));
        jdbc.update(
                """
                INSERT INTO frozen_report(balstru_id,snapshot_id,as_of,payload,actor)
                VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                """,
                chart,
                c.snapshot(),
                day,
                payload,
                dev.replica.common.BookScope.actor());
        long id =
                jdbc.queryForObject(
                        "SELECT report_id FROM frozen_report WHERE balstru_id=? AND snapshot_id=?",
                        Long.class,
                        chart,
                        c.snapshot());
        return published(chart, id);
    }

    Published published(String chart, long id) {
        return jdbc
                .query(
                        "SELECT snapshot_id,payload FROM frozen_report WHERE report_id=? AND"
                                + " balstru_id=?",
                        (rs, i) -> {
                            Contents c = json.readValue(rs.getString(2), Contents.class);
                            return new Published(
                                    id, rs.getLong(1), c.report(), c.contributions(), c.rules());
                        },
                        id,
                        chart)
                .stream()
                .findFirst()
                .orElseThrow(
                        () ->
                                new ResponseStatusException(
                                        HttpStatus.NOT_FOUND, "Unknown publication"));
    }

    private void validateChart(Map<String, Node> nodes, List<Rule> rules) {
        if (nodes.isEmpty() || rules.isEmpty()) throw invalidChart();
        for (Node node : nodes.values()) {
            var chain = new java.util.HashSet<String>();
            Node current = node;
            while (current.parentId() != null) {
                if (!chain.add(current.balaccId())) throw invalidChart();
                current = nodes.get(current.parentId());
                if (current == null
                        || !current.nodeType().equals("OWNER")
                        || !current.category().equals(node.category())) throw invalidChart();
            }
        }
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            Node target = nodes.get(r.target());
            if (target == null || !target.nodeType().equals("LEAF")) throw invalidChart();
            for (Rule other : rules.subList(0, i)) {
                if (java.util.Objects.equals(r.posType(), other.posType())
                        && java.util.Objects.equals(r.accountId(), other.accountId())
                        && (r.container() == null
                                || other.container() == null
                                || r.container().equals(other.container()))
                        && (r.side().equals("ANY")
                                || other.side().equals("ANY")
                                || r.side().equals(other.side()))) throw invalidChart();
            }
        }
    }

    private ResponseStatusException invalidChart() {
        return new ResponseStatusException(
                HttpStatus.UNPROCESSABLE_CONTENT, "Invalid chart or overlapping rules");
    }

    private Computation compute(String balstruId, LocalDate asOf) {
        Structure stru =
                jdbc
                        .query(
                                "SELECT name, pko_code, balance_basis FROM balstru WHERE balstru_id"
                                    + " = ?",
                                (rs, i) ->
                                        new Structure(
                                                rs.getString(1), rs.getString(2), rs.getString(3)),
                                balstruId)
                        .stream()
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.NOT_FOUND,
                                                "Unknown balstru " + balstruId));
        List<Node> nodes =
                jdbc.query(
                        """
                        SELECT balacc_id, parent_id, name, node_type, category, cred_deb, closed
                        FROM balacc WHERE balstru_id = ? ORDER BY balacc_id""",
                        (rs, i) ->
                                new Node(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getString(6),
                                        rs.getBoolean(7)),
                        balstruId);
        Map<String, Node> nodeById = new HashMap<>();
        nodes.forEach(n -> nodeById.put(n.balaccId(), n));
        // Off-balance and balance-sheet accounts never share a tree, so each section rolls up and
        // balances on its own.
        for (Node n : nodes) {
            Node parent = n.parentId() == null ? null : nodeById.get(n.parentId());
            if (parent != null
                    && "OFF_BALANCE".equals(n.category())
                            != "OFF_BALANCE".equals(parent.category())) {
                throw new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "Balance structure %s mixes off-balance and balance-sheet accounts: %s under %s"
                                .formatted(balstruId, n.balaccId(), parent.balaccId()));
            }
        }
        // Ledger-container rules (by account) first, then rules by position type.
        List<Rule> rules =
                jdbc.query(
                        """
                        SELECT account_id, pos_type, balance_side, target_balacc_id, container_id
                        FROM balstru_rule WHERE balstru_id = ? ORDER BY (account_id IS NULL), rule_id""",
                        (rs, i) ->
                                new Rule(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5)),
                        balstruId);
        validateChart(nodeById, rules);
        PositionBatch batch;
        try {
            batch =
                    accounting
                            .get()
                            .uri(b -> positionsUri(b, stru.pkoCode(), asOf))
                            .retrieve()
                            .body(PositionBatch.class);
        } catch (RestClientResponseException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Position batch unavailable for " + stru.pkoCode(), e);
        }
        if (batch == null
                || !dev.replica.common.BookScope.scope().equals(batch.scope())
                || !stru.pkoCode().equals(batch.pko())
                || batch.date() == null
                || asOf != null && !asOf.equals(batch.date())
                || batch.count() != batch.positions().size()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Incomplete position batch");
        }
        List<PositionView> positions = batch.positions();
        var controls = new HashMap<String, Totals>();
        var seen = new java.util.HashSet<String>();
        for (var p : positions) {
            if (!seen.add(p.posId()) || !batch.pko().equals(p.pkoCode())) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, "Duplicate or misrouted position");
            }
            controls.merge(
                    p.asset(),
                    new Totals(p.contractualBalance().abs(), p.actualBalance().abs()),
                    (a, b) ->
                            new Totals(
                                    a.contractual().add(b.contractual()),
                                    a.actual().add(b.actual())));
        }
        if (!controls.equals(batch.controls()))
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Control totals differ");

        List<Contribution> contributions = new ArrayList<>();
        List<String> unmapped = new ArrayList<>();
        for (PositionView p : positions) {
            if (p.assetKind() == null) {
                throw new IllegalStateException(
                        "accounting-service sent no assetKind for " + p.posId());
            }
            BigDecimal balance =
                    "CONTRACTUAL".equals(stru.basis()) ? p.contractualBalance() : p.actualBalance();
            if (balance.signum() == 0) {
                continue;
            }
            Optional<Rule> rule =
                    rules.stream()
                            .filter(
                                    r ->
                                            (r.accountId() == null
                                                            || r.accountId().equals(p.accountId()))
                                                    && (r.posType() == null
                                                            || r.posType().equals(p.posType()))
                                                    && (r.container() == null
                                                            || r.container()
                                                                    .equals(p.containerId()))
                                                    && matchesSide(r.side(), balance))
                            .findFirst();
            Node leaf = rule.map(r -> nodeById.get(r.target())).orElse(null);
            // Unmapped: no rule, a closed or non-leaf target, or a security outside the off-balance
            // section (or the reverse).
            if (leaf == null
                    || leaf.closed()
                    || !"LEAF".equals(leaf.nodeType())
                    || "SECURITY".equals(p.assetKind()) != "OFF_BALANCE".equals(leaf.category())) {
                unmapped.add(p.posId());
                continue;
            }
            boolean security = "SECURITY".equals(p.assetKind());
            BigDecimal rate = security ? null : batch.usdRates().get(p.asset());
            if (!security && (rate == null || rate.signum() <= 0))
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing FX rate");
            BigDecimal rawAmount =
                    security
                            ? balance
                            : balance.multiply(rate).setScale(2, java.math.RoundingMode.HALF_EVEN);
            contributions.add(
                    new Contribution(
                            leaf.balaccId(),
                            p.posId(),
                            p.accountId(),
                            p.posType(),
                            p.asset(),
                            rule.get().side(),
                            scaled(balance),
                            presented(leaf, rawAmount),
                            p.containerId(),
                            security ? null : p.asset(),
                            rate,
                            rawAmount));
        }

        Map<String, BigDecimal> raw = new HashMap<>();
        for (Node n : nodes) {
            if ("LEAF".equals(n.nodeType())) {
                raw.put(
                        n.balaccId(),
                        contributions.stream()
                                .filter(con -> con.leafId().equals(n.balaccId()))
                                .map(Contribution::raw)
                                .reduce(BigDecimal.ZERO, BigDecimal::add));
            }
        }
        for (Node n : nodes) {
            rollup(n, nodes, raw);
        }
        return new Computation(
                stru, nodes, raw, contributions, unmapped, batch.closedSnapshot(), rules);
    }

    private static URI positionsUri(UriBuilder b, String pko, LocalDate asOf) {
        b.path("/positions/batch").queryParam("pko", pko);
        if (asOf != null) {
            b.queryParam("asOf", asOf);
        }
        return b.build();
    }

    private static boolean isSameOrBelow(String leafId, String ancestorId, List<Node> nodes) {
        for (String id = leafId; id != null; ) {
            if (id.equals(ancestorId)) {
                return true;
            }
            String current = id;
            id =
                    nodes.stream()
                            .filter(n -> n.balaccId().equals(current))
                            .findFirst()
                            .map(Node::parentId)
                            .orElse(null);
        }
        return false;
    }

    /**
     * Debit-side accounts show the raw debit-positive balance; credit-side accounts show it
     * negated.
     */
    private static BigDecimal presented(Node node, BigDecimal raw) {
        return scaled("D".equals(node.credDeb()) ? raw : raw.negate());
    }

    /** Cash keeps 2 decimals; a quantity keeps the up to 4 it was booked with (fund units). */
    private static BigDecimal scaled(BigDecimal amount) {
        return amount.setScale(Math.max(2, amount.stripTrailingZeros().scale()));
    }

    private static boolean matchesSide(String side, BigDecimal balance) {
        return switch (side) {
            case "DEBIT" -> balance.signum() > 0;
            case "CREDIT" -> balance.signum() < 0;
            default -> true;
        };
    }

    private static BigDecimal rollup(Node node, List<Node> nodes, Map<String, BigDecimal> amounts) {
        BigDecimal known = amounts.get(node.balaccId());
        if (known != null) {
            return known;
        }
        BigDecimal total =
                nodes.stream()
                        .filter(child -> node.balaccId().equals(child.parentId()))
                        .map(child -> rollup(child, nodes, amounts))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
        amounts.put(node.balaccId(), total);
        return total;
    }
}
