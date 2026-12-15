package dev.replica.gl;

import dev.replica.common.PositionView;
import java.math.BigDecimal;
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

/**
 * Read-only GL: pulls one PKO's positions from accounting-service on each request and maps them
 * onto a BALSTRU chart. Positions are debit-positive; liability and P&L accounts are presented
 * credit-positive. Never writes back to accounting.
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

    record Report(String balstruId, String name, String pkoCode, String basis, List<Account> accounts,
                  BigDecimal assets, BigDecimal liabilitiesAndPnl, List<String> unmappedPositions, boolean balanced) {
    }

    private final JdbcTemplate jdbc;
    private final RestClient accounting;

    BalanceEngine(JdbcTemplate jdbc, RestClient accountingClient) {
        this.jdbc = jdbc;
        this.accounting = accountingClient;
    }

    Report generate(String balstruId) {
        Structure stru = jdbc.query("SELECT name, pko_code, balance_basis FROM balstru WHERE balstru_id = ?",
                        (rs, i) -> new Structure(rs.getString(1), rs.getString(2), rs.getString(3)), balstruId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown balstru " + balstruId));
        List<Node> nodes = jdbc.query("""
                SELECT balacc_id, parent_id, name, node_type, category
                FROM balacc WHERE balstru_id = ? ORDER BY balacc_id""",
                (rs, i) -> new Node(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
                balstruId);
        List<Rule> rules = jdbc.query("""
                SELECT pos_type, balance_side, target_balacc_id
                FROM balstru_rule WHERE balstru_id = ? ORDER BY rule_id""",
                (rs, i) -> new Rule(rs.getString(1), rs.getString(2), rs.getString(3)), balstruId);
        List<PositionView> positions = accounting.get()
                .uri("/positions?pko={pko}", stru.pkoCode())
                .retrieve()
                .body(POSITIONS);

        Map<String, BigDecimal> debitByLeaf = new HashMap<>();
        List<String> unmapped = new ArrayList<>();
        for (PositionView p : positions) {
            BigDecimal balance = "CONTRACTUAL".equals(stru.basis()) ? p.contractualBalance() : p.actualBalance();
            if (balance.signum() == 0) {
                continue;
            }
            Optional<Rule> rule = rules.stream()
                    .filter(r -> r.posType().equals(p.posType()) && matchesSide(r.side(), balance))
                    .findFirst();
            if (rule.isPresent()) {
                debitByLeaf.merge(rule.get().target(), balance, BigDecimal::add);
            } else {
                unmapped.add(p.posId());
            }
        }

        Map<String, BigDecimal> amounts = new HashMap<>();
        for (Node n : nodes) {
            if ("LEAF".equals(n.nodeType())) {
                BigDecimal debit = debitByLeaf.getOrDefault(n.balaccId(), BigDecimal.ZERO);
                amounts.put(n.balaccId(), "ASSET".equals(n.category()) ? debit : debit.negate());
            }
        }
        for (Node n : nodes) {
            rollup(n, nodes, amounts);
        }

        BigDecimal assets = BigDecimal.ZERO;
        BigDecimal liabilitiesAndPnl = BigDecimal.ZERO;
        List<Account> accounts = new ArrayList<>();
        for (Node n : nodes) {
            BigDecimal amount = amounts.get(n.balaccId()).setScale(2);
            accounts.add(new Account(n.balaccId(), n.parentId(), n.name(), n.nodeType(), n.category(), amount));
            if (n.parentId() == null) {
                if ("ASSET".equals(n.category())) {
                    assets = assets.add(amount);
                } else {
                    liabilitiesAndPnl = liabilitiesAndPnl.add(amount);
                }
            }
        }
        boolean balanced = assets.compareTo(liabilitiesAndPnl) == 0 && unmapped.isEmpty();
        return new Report(balstruId, stru.name(), stru.pkoCode(), stru.basis(), accounts,
                assets, liabilitiesAndPnl, unmapped, balanced);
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
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        amounts.put(node.balaccId(), total);
        return total;
    }
}
