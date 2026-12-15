import sqlite3
from decimal import Decimal
from pathlib import Path

from accounting_core_v3 import (
    BookEngine,
    BookingRequest,
    PositionEngine,
    seed_multi_pko,
)


class BalanceEngine:
    """GL 模块核心：按 BALSTRU 绑定的 PKO 与口径只读拉取 Position，动态归集科目树。"""

    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn

    def generate_gl(self, balstru_id: str) -> dict:
        cur = self.conn.cursor()
        row = cur.execute(
            "SELECT name, pko_code, balance_basis FROM balstru WHERE balstru_id = ?",
            (balstru_id,),
        ).fetchone()
        if not row:
            raise ValueError(f"Unknown balstru_id: {balstru_id}")
        stru_name, pko_code, balance_basis = row

        bal_col = "contractual_balance" if balance_basis == "CONTRACTUAL" else "actual_balance"

        accounts = cur.execute(
            """
            SELECT balacc_id, parent_id, name, node_type, category
            FROM balacc WHERE balstru_id = ? ORDER BY balacc_id
            """,
            (balstru_id,),
        ).fetchall()

        rules = cur.execute(
            """
            SELECT pos_type, balance_cond, target_balacc_id, use_abs
            FROM balstru_rule WHERE balstru_id = ? ORDER BY rule_id
            """,
            (balstru_id,),
        ).fetchall()

        # 只读拉取指定 PKO 与口径的头寸余额
        positions = cur.execute(
            f"SELECT pos_id, pos_type, {bal_col} FROM positions WHERE pko_code = ?",
            (pko_code,),
        ).fetchall()

        totals: dict[str, Decimal] = {acc[0]: Decimal("0.00") for acc in accounts}
        for _, pos_type, raw_bal in positions:
            bal = Decimal(raw_bal)
            for r_pos_type, cond, target_acc, use_abs in rules:
                if r_pos_type != pos_type:
                    continue
                matched = (
                    cond == "ALL"
                    or (cond == "POSITIVE" and bal >= 0)
                    or (cond == "NEGATIVE" and bal < 0)
                )
                if matched:
                    totals[target_acc] += abs(bal) if use_abs else bal
                    break

        children_map: dict[str | None, list[str]] = {}
        meta_map: dict[str, tuple] = {}
        for acc_id, parent_id, name, node_type, category in accounts:
            children_map.setdefault(parent_id, []).append(acc_id)
            meta_map[acc_id] = (name, node_type, category)

        def rollup(acc_id: str) -> Decimal:
            if meta_map[acc_id][1] == "OWNER":
                totals[acc_id] = sum(
                    (rollup(c) for c in children_map.get(acc_id, [])), Decimal("0.00")
                )
            return totals[acc_id]

        for root_id in children_map.get(None, []):
            rollup(root_id)

        return {
            "balstru_id": balstru_id,
            "name": stru_name,
            "pko_code": pko_code,
            "basis": balance_basis,
            "totals": totals,
            "meta": meta_map,
            "children": children_map,
        }


def seed_gl_structures(conn: sqlite3.Connection) -> None:
    cur = conn.cursor()
    cur.execute("BEGIN")

    # 1. 定义两套完全独立的 Balance Structure
    cur.executemany(
        "INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES (?, ?, ?, ?)",
        [
            ("IFRS_BS_PNL",  "IFRS 报表 (交易日口径)",       "IFRS_PKO",       "CONTRACTUAL"),
            ("LGAAP_BS_PNL", "Local GAAP 报表 (交割日口径)", "LOCAL_GAAP_PKO", "ACTUAL"),
        ],
    )

    # 2. 定义两套不同编码体系的会计科目树 (BALACC)
    cur.executemany(
        "INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category) VALUES (?, ?, ?, ?, ?, ?)",
        [
            # IFRS 科目体系 (数字编码，含过渡户科目 2020)
            ("IFRS_BS_PNL", "1000", None,   "资产总计",           "OWNER", "ASSET"),
            ("IFRS_BS_PNL", "1010", "1000", "存放同业现金",        "LEAF",  "ASSET"),
            ("IFRS_BS_PNL", "1020", "1000", "客户透支 (重分类)",    "LEAF",  "ASSET"),
            ("IFRS_BS_PNL", "2000", None,   "负债总计",           "OWNER", "LIABILITY"),
            ("IFRS_BS_PNL", "2010", "2000", "客户活期存款",        "LEAF",  "LIABILITY"),
            ("IFRS_BS_PNL", "2020", "2000", "在途交割过渡款",       "LEAF",  "LIABILITY"),
            ("IFRS_BS_PNL", "4000", None,   "损益总计",           "OWNER", "PNL"),
            ("IFRS_BS_PNL", "4010", "4000", "手续费收入",          "LEAF",  "PNL"),

            # Local GAAP 科目体系 (字母前缀编码，无过渡户科目)
            ("LGAAP_BS_PNL", "A000", None,   "资产合计",          "OWNER", "ASSET"),
            ("LGAAP_BS_PNL", "A100", "A000", "银行现金",          "LEAF",  "ASSET"),
            ("LGAAP_BS_PNL", "A200", "A000", "客户垫款/透支",      "LEAF",  "ASSET"),
            ("LGAAP_BS_PNL", "L000", None,   "负债合计",          "OWNER", "LIABILITY"),
            ("LGAAP_BS_PNL", "L100", "L000", "吸收客户存款",       "LEAF",  "LIABILITY"),
            ("LGAAP_BS_PNL", "P000", None,   "当期损益",          "OWNER", "PNL"),
            ("LGAAP_BS_PNL", "P100", "P000", "中间业务费收入",     "LEAF",  "PNL"),
        ],
    )

    # 3. 定义各自的动态归集规则 (BALSTRU_RULE)
    cur.executemany(
        """
        INSERT INTO balstru_rule (balstru_id, pos_type, balance_cond, target_balacc_id, use_abs)
        VALUES (?, ?, ?, ?, ?)
        """,
        [
            # IFRS 映射规则
            ("IFRS_BS_PNL",  "BANK_CASH",           "ALL",      "1010", 0),
            ("IFRS_BS_PNL",  "CLIENT_CASH",         "POSITIVE", "2010", 0),
            ("IFRS_BS_PNL",  "CLIENT_CASH",         "NEGATIVE", "1020", 1),
            ("IFRS_BS_PNL",  "SETTLEMENT_SUSPENSE", "ALL",      "2020", 0),
            ("IFRS_BS_PNL",  "FEE_INCOME",          "ALL",      "4010", 0),

            # Local GAAP 映射规则
            ("LGAAP_BS_PNL", "BANK_CASH",           "ALL",      "A100", 0),
            ("LGAAP_BS_PNL", "CLIENT_CASH",         "POSITIVE", "L100", 0),
            ("LGAAP_BS_PNL", "CLIENT_CASH",         "NEGATIVE", "A200", 1),
            ("LGAAP_BS_PNL", "FEE_INCOME",          "ALL",      "P100", 0),
        ],
    )
    cur.execute("COMMIT")


def render_gl(balance_engine: BalanceEngine, balstru_id: str) -> None:
    gl = balance_engine.generate_gl(balstru_id)
    print(f"\n[{gl['balstru_id']}] {gl['name']}  (PKO={gl['pko_code']}, Basis={gl['basis']})")

    def walk(parent_id: str | None = None, indent: int = 0) -> None:
        for acc_id in gl["children"].get(parent_id, []):
            name, node_type, _ = gl["meta"][acc_id]
            tag = "[OWNER]" if node_type == "OWNER" else "[LEAF] "
            print(f"  {'  ' * indent}{acc_id:<4} {tag} {name:<14} : {gl['totals'][acc_id]:>10.2f}")
            walk(acc_id, indent + 1)

    walk()

    roots = {gl["meta"][r][2]: gl["totals"][r] for r in gl["children"].get(None, [])}
    assets = roots.get("ASSET", Decimal("0.00"))
    liab_pnl = roots.get("LIABILITY", Decimal("0.00")) + roots.get("PNL", Decimal("0.00"))
    print(f"  -> Trial Balance: Assets({assets:.2f}) == Liab+PnL({liab_pnl:.2f}) : {assets == liab_pnl}")


def main() -> None:
    conn = sqlite3.connect(":memory:", isolation_level=None)
    conn.executescript(Path("accounting_schema_v3.sql").read_text(encoding="utf-8"))
    conn.executescript(Path("gl_schema_v3.sql").read_text(encoding="utf-8"))
    seed_multi_pko(conn)
    seed_gl_structures(conn)

    pos_engine = PositionEngine(conn)
    book_engine = BookEngine(
        conn,
        position_engine=pos_engine,
        system_accounts={
            "BANK_CASH": "ACC_BANK_CASH",
            "SETTLEMENT_SUSPENSE": "ACC_SUSPENSE",
            "FEE_INCOME": "ACC_FEE_INC",
        },
    )
    balance_engine = BalanceEngine(conn)

    # 1. 客户 A 存现 10,000 USD
    book_engine.post(BookingRequest(
        ref_id="ORD-001", biz_type="DEPOSIT", event_status="BOOKED",
        client_account_id="ACC_CLIENT_A", amounts={"PRINCIPAL": Decimal("10000.00")},
    ))

    # 2. 客户 B 透支汇出 2,000 USD + 15 USD 手续费 (交易日执行)
    book_engine.post(BookingRequest(
        ref_id="ORD-002", biz_type="WIRE_OUT", event_status="TEMP_BOOKED",
        client_account_id="ACC_CLIENT_B",
        amounts={"PRINCIPAL": Decimal("2000.00"), "FEE": Decimal("15.00")},
    ))
    print("=" * 68 + "\n阶段 1：ORD-002 交易日执行（两套准则总账报表分化）\n" + "=" * 68)
    render_gl(balance_engine, "IFRS_BS_PNL")
    render_gl(balance_engine, "LGAAP_BS_PNL")

    # 3. ORD-002 正式交割
    book_engine.post(BookingRequest(
        ref_id="ORD-002", biz_type="WIRE_OUT", event_status="BOOKED",
        client_account_id="ACC_CLIENT_B",
        amounts={"PRINCIPAL": Decimal("2000.00"), "FEE": Decimal("15.00")},
    ))
    print("\n" + "=" * 68 + "\n阶段 2：ORD-002 交割日清算（两套准则总账结果收敛，科目编码各自独立）\n" + "=" * 68)
    render_gl(balance_engine, "IFRS_BS_PNL")
    render_gl(balance_engine, "LGAAP_BS_PNL")


if __name__ == "__main__":
    main()
