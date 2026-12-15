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
 * and maps them onto a BALSTRU chart. Never writes back to accounting.
 *
 * <p>Amounts roll up as raw debit-positive balances; each account is then presented by its own
 * balance side (D shows the raw balance, C shows it negated), so debit and credit accounts can share
 * an owner. Rules naming an account (a ledger container) win over rules naming a position type.
 * Securities are custody holdings: they map only to OFF_BALANCE accounts, in quantities, and that
 * section must net to zero on its own.
 */
@Service
class BalanceEngine {

    private static final ParameterizedTypeReference<List<PositionView>> POSITIONS = new ParameterizedTypeReference<>() {
    };

    record Structure(String name, String pkoCode, String basis) {
    }

    record Rule(String accountId, String posType, String side, String target) {
    }

    record Node(String balaccId, String parentId, String name, String nodeType, String category, String credDeb,
                boolean closed) {
    }

    record Account(String balaccId, String parentId, String name, String nodeType, String category, String credDeb,
                   boolean closed, BigDecimal amount) {
    }

    record Report(String balstruId, String name, String pkoCode, String basis, LocalDate asOf, List<Account> accounts,
                  BigDecimal assets, BigDecimal liabilitiesAndPnl, List<String> unmappedPositions, boolean balanced) {
    }

    /** One position's share of a leaf account: its debit-positive balance, the rule side it matched, and the amount it adds as presented. */
    record Contribution(String leafId, String posId, String accountId, String posType, String asset, String ruleSide,
                        BigDecimal balance, BigDecimal presentedAmount) {
    }

    record Drilldown(String balstruId, String balaccId, String name, String nodeType, String category, LocalDate asOf,
                     BigDecimal amount, List<Contribution> contributions) {
    }

    /** {@code raw} holds debit-positive balances per account, rolled up the tree. */
    private record Computation(Structure structure, List<Node> nodes, Map<String, BigDecimal> raw,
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
        BigDecimal offBalanceNet = BigDecimal.ZERO;
        List<Account> accounts = new ArrayList<>();
        for (Node n : c.nodes()) {
            BigDecimal raw = c.raw().get(n.balaccId());
            accounts.add(new Account(n.balaccId(), n.parentId(), n.name(), n.nodeType(), n.category(), n.credDeb(),
                    n.closed(), presented(n, raw)));
            if (n.parentId() == null) {
                switch (n.category()) {
                    case "ASSET" -> assets = assets.add(raw);
                    case "OFF_BALANCE" -> offBalanceNet = offBalanceNet.add(raw);
                    default -> liabilitiesAndPnl = liabilitiesAndPnl.subtract(raw);
                }
            }
        }
        // Debits equal credits on the balance sheet, and separately in the off-balance section.
        boolean balanced = assets.compareTo(liabilitiesAndPnl) == 0 && offBalanceNet.signum() == 0 && c.unmapped().isEmpty();
        return new Report(balstruId, c.structure().name(), c.structure().pkoCode(), c.structure().basis(), asOf,
                accounts, scaled(assets), scaled(liabilitiesAndPnl), c.unmapped(), balanced);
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
                presented(node, c.raw().get(balaccId)), below);
    }

    private Computation compute(String balstruId, LocalDate asOf) {
        Structure stru = jdbc.query("SELECT name, pko_code, balance_basis FROM balstru WHERE balstru_id = ?",
                        (rs, i) -> new Structure(rs.getString(1), rs.getString(2), rs.getString(3)), balstruId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown balstru " + balstruId));
        List<Node> nodes = jdbc.query("""
                SELECT balacc_id, parent_id, name, node_type, category, cred_deb, closed
                FROM balacc WHERE balstru_id = ? ORDER BY balacc_id""",
                (rs, i) -> new Node(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getBoolean(7)),
                balstruId);
        Map<String, Node> nodeById = new HashMap<>();
        nodes.forEach(n -> nodeById.put(n.balaccId(), n));
        // Off-balance and balance-sheet accounts never share a tree, so each section rolls up and balances on its own.
        for (Node n : nodes) {
            Node parent = n.parentId() == null ? null : nodeById.get(n.parentId());
            if (parent != null && "OFF_BALANCE".equals(n.category()) != "OFF_BALANCE".equals(parent.category())) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "Balance structure %s mixes off-balance and balance-sheet accounts: %s under %s"
                                .formatted(balstruId, n.balaccId(), parent.balaccId()));
            }
        }
        // Ledger-container rules (by account) first, then rules by position type.
        List<Rule> rules = jdbc.query("""
                SELECT account_id, pos_type, balance_side, target_balacc_id
                FROM balstru_rule WHERE balstru_id = ? ORDER BY (account_id IS NULL), rule_id""",
                (rs, i) -> new Rule(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), balstruId);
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
            BigDecimal balance = "CONTRACTUAL".equals(stru.basis()) ? p.contractualBalance() : p.actualBalance();
            if (balance.signum() == 0) {
                continue;
            }
            Optional<Rule> rule = rules.stream()
                    .filter(r -> (r.accountId() == null || r.accountId().equals(p.accountId()))
                            && (r.posType() == null || r.posType().equals(p.posType()))
                            && matchesSide(r.side(), balance))
                    .findFirst();
            Node leaf = rule.map(r -> nodeById.get(r.target())).orElse(null);
            // Unmapped: no rule, a closed or non-leaf target, or a security outside the off-balance section (or the reverse).
            if (leaf == null || leaf.closed() || !"LEAF".equals(leaf.nodeType())
                    || "SECURITY".equals(p.assetKind()) != "OFF_BALANCE".equals(leaf.category())) {
                unmapped.add(p.posId());
                continue;
            }
            contributions.add(new Contribution(leaf.balaccId(), p.posId(), p.accountId(), p.posType(), p.asset(),
                    rule.get().side(), scaled(balance), presented(leaf, balance)));
        }

        Map<String, BigDecimal> raw = new HashMap<>();
        for (Node n : nodes) {
            if ("LEAF".equals(n.nodeType())) {
                raw.put(n.balaccId(), contributions.stream()
                        .filter(con -> con.leafId().equals(n.balaccId()))
                        .map(Contribution::balance)
                        .reduce(BigDecimal.ZERO, BigDecimal::add));
            }
        }
        for (Node n : nodes) {
            rollup(n, nodes, raw);
        }
        return new Computation(stru, nodes, raw, contributions, unmapped);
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

    /** Debit-side accounts show the raw debit-positive balance; credit-side accounts show it negated. */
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
        BigDecimal total = nodes.stream()
                .filter(child -> node.balaccId().equals(child.parentId()))
                .map(child -> rollup(child, nodes, amounts))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        amounts.put(node.balaccId(), total);
        return total;
    }
}
