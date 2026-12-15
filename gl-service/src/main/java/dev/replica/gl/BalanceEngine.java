package dev.replica.gl;

import dev.replica.common.PositionView;
import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriBuilder;

/**
 * Read-only GL: pulls one PKO's positions from accounting-service (live, or rebuilt as of a date)
 * and maps them onto a BALSTRU chart. Only cash positions are on balance: securities held for clients are
 * custody assets of the client, kept in quantities, and stay out of the bank's GL. Positions are debit-positive; liability and P&L accounts are
 * presented credit-positive. Never writes back to accounting.
 */
@Service
class BalanceEngine {

    private static final ParameterizedTypeReference<List<PositionView>> POSITIONS = new ParameterizedTypeReference<>() {
    };

    record Structure(String name, String pkoCode, String basis) {
    }

    record Rule(String posType, String side, String target) {
    }

    record Node(String balaccId, String parentId, String name, String nodeType, String category) {
    }

    record Account(String balaccId, String parentId, String name, String nodeType, String category, BigDecimal amount) {
    }

    record Report(String balstruId, String name, String pkoCode, String basis, LocalDate asOf, List<Account> accounts,
                  BigDecimal assets, BigDecimal liabilitiesAndPnl, List<String> unmappedPositions, boolean balanced) {
    }

    /** One position's share of a leaf account: its debit-positive balance, the rule side it matched, and the amount it adds as presented. */
    record Contribution(String leafId, String posId, String accountId, String posType, String ruleSide,
                        BigDecimal balance, BigDecimal presentedAmount) {
    }

    record Drilldown(String balstruId, String balaccId, String name, String nodeType, String category, LocalDate asOf,
                     BigDecimal amount, List<Contribution> contributions) {
    }

    private record Computation(Structure structure, List<Node> nodes, Map<String, BigDecimal> amounts,
                               List<Contribution> contributions, List<String> unmapped) {
    }

    private final JdbcTemplate jdbc;
    private final RestClient accounting;

    BalanceEngine(JdbcTemplate jdbc, RestClient accountingClient) {
        this.jdbc = jdbc;
        this.accounting = accountingClient;
    }

    Report generate(String balstruId, LocalDate asOf) {
        Computation c = compute(balstruId, asOf);
        BigDecimal assets = BigDecimal.ZERO;
        BigDecimal liabilitiesAndPnl = BigDecimal.ZERO;
        List<Account> accounts = new ArrayList<>();
        for (Node n : c.nodes()) {
            BigDecimal amount = c.amounts().get(n.balaccId());
            accounts.add(new Account(n.balaccId(), n.parentId(), n.name(), n.nodeType(), n.category(), amount));
            if (n.parentId() == null) {
                if ("ASSET".equals(n.category())) {
                    assets = assets.add(amount);
                } else {
                    liabilitiesAndPnl = liabilitiesAndPnl.add(amount);
                }
            }
        }
        boolean balanced = assets.compareTo(liabilitiesAndPnl) == 0 && c.unmapped().isEmpty();
        return new Report(balstruId, c.structure().name(), c.structure().pkoCode(), c.structure().basis(), asOf,
                accounts, assets, liabilitiesAndPnl, c.unmapped(), balanced);
    }

    /** The positions behind one account; for an OWNER node, the positions behind every leaf below it. */
    Drilldown drilldown(String balstruId, String balaccId, LocalDate asOf) {
        Computation c = compute(balstruId, asOf);
        Node node = c.nodes().stream().filter(n -> n.balaccId().equals(balaccId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown account %s in %s".formatted(balaccId, balstruId)));
        List<Contribution> below = c.contributions().stream()
                .filter(con -> isSameOrBelow(con.leafId(), balaccId, c.nodes()))
                .toList();
        return new Drilldown(balstruId, balaccId, node.name(), node.nodeType(), node.category(), asOf,
                c.amounts().get(balaccId), below);
    }

    private Computation compute(String balstruId, LocalDate asOf) {
        Structure stru = jdbc.query("SELECT name, pko_code, balance_basis FROM balstru WHERE balstru_id = ?",
                        (rs, i) -> new Structure(rs.getString(1), rs.getString(2), rs.getString(3)), balstruId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown balstru " + balstruId));
        List<Node> nodes = jdbc.query("""
                SELECT balacc_id, parent_id, name, node_type, category
                FROM balacc WHERE balstru_id = ? ORDER BY balacc_id""",
                (rs, i) -> new Node(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                balstruId);
        Map<String, Node> nodeById = new HashMap<>();
        nodes.forEach(n -> nodeById.put(n.balaccId(), n));
        List<Rule> rules = jdbc.query("""
                SELECT pos_type, balance_side, target_balacc_id
                FROM balstru_rule WHERE balstru_id = ? ORDER BY rule_id""",
                (rs, i) -> new Rule(rs.getString(1), rs.getString(2), rs.getString(3)), balstruId);
        List<PositionView> positions = accounting.get()
                .uri(b -> positionsUri(b, stru.pkoCode(), asOf))
                .retrieve()
                .body(POSITIONS);

        List<Contribution> contributions = new ArrayList<>();
        List<String> unmapped = new ArrayList<>();
        for (PositionView p : positions) {
            if (p.assetKind() == null) {
                throw new IllegalStateException("accounting-service sent no assetKind for " + p.posId());
            }
            if ("SECURITY".equals(p.assetKind())) {
                continue;
            }
            BigDecimal balance = "CONTRACTUAL".equals(stru.basis()) ? p.contractualBalance() : p.actualBalance();
            if (balance.signum() == 0) {
                continue;
            }
            Optional<Rule> rule = rules.stream()
                    .filter(r -> r.posType().equals(p.posType()) && matchesSide(r.side(), balance))
                    .findFirst();
            if (rule.isEmpty()) {
                unmapped.add(p.posId());
                continue;
            }
            Node leaf = nodeById.get(rule.get().target());
            BigDecimal presented = "ASSET".equals(leaf.category()) ? balance : balance.negate();
            contributions.add(new Contribution(leaf.balaccId(), p.posId(), p.accountId(), p.posType(), rule.get().side(),
                    balance.setScale(2), presented.setScale(2)));
        }

        Map<String, BigDecimal> amounts = new HashMap<>();
        for (Node n : nodes) {
            if ("LEAF".equals(n.nodeType())) {
                amounts.put(n.balaccId(), contributions.stream()
                        .filter(con -> con.leafId().equals(n.balaccId()))
                        .map(Contribution::presentedAmount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2));
            }
        }
        for (Node n : nodes) {
            rollup(n, nodes, amounts);
        }
        return new Computation(stru, nodes, amounts, contributions, unmapped);
    }

    private static URI positionsUri(UriBuilder b, String pko, LocalDate asOf) {
        b.path("/positions").queryParam("pko", pko);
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
            id = nodes.stream().filter(n -> n.balaccId().equals(current)).findFirst().map(Node::parentId).orElse(null);
        }
        return false;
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
        BigDecimal total = nodes.stream()
                .filter(child -> node.balaccId().equals(child.parentId()))
                .map(child -> rollup(child, nodes, amounts))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2);
        amounts.put(node.balaccId(), total);
        return total;
    }
}
