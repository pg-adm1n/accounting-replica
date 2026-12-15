import sqlite3
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path


def fmt_dec(val: Decimal) -> str:
    return f"{val.quantize(Decimal('0.01'))}"


class OptimisticLockError(RuntimeError):
    """头寸乐观锁版本冲突异常。"""


@dataclass(frozen=True)
class PositionSnapshot:
    pos_id: str
    account_id: str
    pko_code: str
    pos_type: str
    contractual_balance: Decimal
    actual_balance: Decimal
    version: int


@dataclass(frozen=True)
class BookingRequest:
    """单次记账请求不再指定 PKO，由 BookEngine 依据 pko_routing 自动扇出。"""
    ref_id: str
    biz_type: str
    event_status: str
    client_account_id: str
    amounts: dict[str, Decimal]


class PositionEngine:
    """头寸引擎：按 (account_id, pko_code) 解析头寸，维护双余额口径与乐观锁。"""

    def __init__(self, conn: sqlite3.Connection):
        self.conn = conn

    def get_by_account(
        self, account_id: str, pko_code: str, cur: sqlite3.Cursor | None = None
    ) -> PositionSnapshot:
        c = cur or self.conn.cursor()
        row = c.execute(
            """
            SELECT pos_id, account_id, pko_code, pos_type,
                   contractual_balance, actual_balance, version
            FROM positions
            WHERE account_id = ? AND pko_code = ?
            """,
            (account_id, pko_code),
        ).fetchone()
        if not row:
            raise ValueError(f"Position not found for account={account_id}, pko={pko_code}")
        return PositionSnapshot(
            pos_id=row[0],
            account_id=row[1],
            pko_code=row[2],
            pos_type=row[3],
            contractual_balance=Decimal(row[4]),
            actual_balance=Decimal(row[5]),
            version=row[6],
        )

    def get_by_id(self, pos_id: str, cur: sqlite3.Cursor | None = None) -> PositionSnapshot:
        c = cur or self.conn.cursor()
        row = c.execute(
            """
            SELECT pos_id, account_id, pko_code, pos_type,
                   contractual_balance, actual_balance, version
            FROM positions WHERE pos_id = ?
            """,
            (pos_id,),
        ).fetchone()
        if not row:
            raise ValueError(f"Position not found: {pos_id}")
        return PositionSnapshot(
            pos_id=row[0],
            account_id=row[1],
            pko_code=row[2],
            pos_type=row[3],
            contractual_balance=Decimal(row[4]),
            actual_balance=Decimal(row[5]),
            version=row[6],
        )

    def apply_delta(
        self,
        cur: sqlite3.Cursor,
        pos_id: str,
        contractual_delta: Decimal,
        actual_delta: Decimal,
        expected_version: int | None = None,
    ) -> PositionSnapshot:
        snap = self.get_by_id(pos_id, cur=cur)
        check_version = snap.version if expected_version is None else expected_version
        if snap.version != check_version:
            raise OptimisticLockError(
                f"Version conflict on {pos_id}: expected={check_version}, actual={snap.version}"
            )

        new_c = snap.contractual_balance + contractual_delta
        new_a = snap.actual_balance + actual_delta

        cur.execute(
            """
            UPDATE positions
            SET contractual_balance = ?,
                actual_balance = ?,
                version = version + 1
            WHERE pos_id = ? AND version = ?
            """,
            (fmt_dec(new_c), fmt_dec(new_a), pos_id, check_version),
        )
        if cur.rowcount != 1:
            raise OptimisticLockError(f"Concurrent update on {pos_id} at v{check_version}")

        return PositionSnapshot(
            pos_id=snap.pos_id,
            account_id=snap.account_id,
            pko_code=snap.pko_code,
            pos_type=snap.pos_type,
            contractual_balance=new_c,
            actual_balance=new_a,
            version=check_version + 1,
        )


class BookEngine:
    """Multi-PKO 记账引擎：单次请求按 pko_routing 扇出多套准则规则并在同一事务内原子落账。"""

    def __init__(
        self,
        conn: sqlite3.Connection,
        position_engine: PositionEngine,
        system_accounts: dict[str, str],
    ):
        self.conn = conn
        self.position_engine = position_engine
        self.system_accounts = system_accounts  # target_role -> account_id

    def _resolve_account_id(self, target_role: str, client_account_id: str) -> str:
        if target_role == "CLIENT_ACC":
            return client_account_id
        if target_role not in self.system_accounts:
            raise ValueError(f"Unmapped system account role: {target_role}")
        return self.system_accounts[target_role]

    def post(self, req: BookingRequest) -> dict[str, list[int]]:
        """返回 {pko_code: [tx_id, ...]}，所有命中的 PKO 共享同一数据库事务边界。"""
        cur = self.conn.cursor()
        cur.execute("BEGIN")
        try:
            # 1. 查询当前 (biz_type, event_status) 需要触发的所有 PKO
            target_pkos = [
                row[0]
                for row in cur.execute(
                    """
                    SELECT pko_code FROM pko_routing
                    WHERE biz_type = ? AND event_status = ?
                    ORDER BY pko_code
                    """,
                    (req.biz_type, req.event_status),
                ).fetchall()
            ]
            if not target_pkos:
                raise RuntimeError(
                    f"No PKO routing configured for ({req.biz_type}, {req.event_status})"
                )

            posted_by_pko: dict[str, list[int]] = {}

            # 2. 按 PKO 分别校验幂等、展开规则、寻户并落账
            for pko_code in target_pkos:
                dup = cur.execute(
                    """
                    SELECT 1 FROM booking_tx
                    WHERE ref_id = ? AND pko_code = ? AND event_status = ? AND is_storno = 0
                    LIMIT 1
                    """,
                    (req.ref_id, pko_code, req.event_status),
                ).fetchone()
                if dup:
                    raise RuntimeError(
                        f"Duplicate booking rejected: ref_id={req.ref_id}, pko={pko_code}, event={req.event_status}"
                    )

                rules = cur.execute(
                    """
                    SELECT book_kind, target_role, sign, affects_contractual, affects_actual
                    FROM booking_rules
                    WHERE pko_code = ? AND biz_type = ? AND event_status = ?
                    ORDER BY rule_id
                    """,
                    (pko_code, req.biz_type, req.event_status),
                ).fetchall()
                if not rules:
                    raise RuntimeError(
                        f"No booking rules for ({pko_code}, {req.biz_type}, {req.event_status})"
                    )

                tx_ids: list[int] = []
                for book_kind, target_role, sign, aff_c, aff_a in rules:
                    base_amt = req.amounts.get(book_kind, Decimal("0.00"))
                    if base_amt == Decimal("0.00"):
                        continue

                    account_id = self._resolve_account_id(target_role, req.client_account_id)
                    pos = self.position_engine.get_by_account(account_id, pko_code, cur=cur)

                    signed_amt = base_amt * Decimal(sign)
                    c_delta = signed_amt if aff_c else Decimal("0.00")
                    a_delta = signed_amt if aff_a else Decimal("0.00")

                    cur.execute(
                        """
                        INSERT INTO booking_tx
                            (ref_id, pko_code, pos_id, book_kind, event_status,
                             contractual_delta, actual_delta, is_storno)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 0)
                        """,
                        (
                            req.ref_id, pko_code, pos.pos_id, book_kind,
                            req.event_status, fmt_dec(c_delta), fmt_dec(a_delta),
                        ),
                    )
                    tx_ids.append(cur.lastrowid)
                    self.position_engine.apply_delta(cur, pos.pos_id, c_delta, a_delta)

                posted_by_pko[pko_code] = tx_ids

            cur.execute("COMMIT")
            return posted_by_pko
        except Exception:
            cur.execute("ROLLBACK")
            raise

    def storno(self, ref_id: str) -> dict[str, list[int]]:
        """跨 PKO 原子冲正：一次性回退 ref_id 在所有 PKO 下尚未冲正的历史分录。"""
        cur = self.conn.cursor()
        cur.execute("BEGIN")
        try:
            orig_txs = cur.execute(
                """
                SELECT t.tx_id, t.pko_code, t.pos_id, t.book_kind,
                       t.contractual_delta, t.actual_delta
                FROM booking_tx t
                WHERE t.ref_id = ?
                  AND t.is_storno = 0
                  AND NOT EXISTS (
                      SELECT 1 FROM booking_tx s WHERE s.storno_ref_tx_id = t.tx_id
                  )
                ORDER BY t.pko_code, t.tx_id
                """,
                (ref_id,),
            ).fetchall()
            if not orig_txs:
                raise RuntimeError(f"Nothing to storno for ref_id={ref_id}")

            reversed_by_pko: dict[str, list[int]] = {}
            for orig_tx_id, pko_code, pos_id, book_kind, raw_c, raw_a in orig_txs:
                mirror_c = -Decimal(raw_c)
                mirror_a = -Decimal(raw_a)

                cur.execute(
                    """
                    INSERT INTO booking_tx
                        (ref_id, pko_code, pos_id, book_kind, event_status,
                         contractual_delta, actual_delta, is_storno, storno_ref_tx_id)
                    VALUES (?, ?, ?, ?, 'REVERSED', ?, ?, 1, ?)
                    """,
                    (
                        ref_id, pko_code, pos_id, book_kind,
                        fmt_dec(mirror_c), fmt_dec(mirror_a), orig_tx_id,
                    ),
                )
                reversed_by_pko.setdefault(pko_code, []).append(cur.lastrowid)
                self.position_engine.apply_delta(cur, pos_id, mirror_c, mirror_a)

            cur.execute("COMMIT")
            return reversed_by_pko
        except Exception:
            cur.execute("ROLLBACK")
            raise


def seed_multi_pko(conn: sqlite3.Connection) -> None:
    cur = conn.cursor()
    cur.execute("BEGIN")

    # 1. 为逻辑账户分别在 IFRS_PKO 与 LOCAL_GAAP_PKO 下开立平行头寸
    #    注意：LOCAL_GAAP_PKO 按交割日一步记账，不需要交割过渡户头寸
    cur.executemany(
        "INSERT INTO positions (pos_id, account_id, pko_code, pos_type) VALUES (?, ?, ?, ?)",
        [
            # IFRS_PKO 头寸组
            ("POS_IFRS_BANK",     "ACC_BANK_CASH", "IFRS_PKO",       "BANK_CASH"),
            ("POS_IFRS_SUSP",     "ACC_SUSPENSE",  "IFRS_PKO",       "SETTLEMENT_SUSPENSE"),
            ("POS_IFRS_FEE",      "ACC_FEE_INC",   "IFRS_PKO",       "FEE_INCOME"),
            ("POS_IFRS_CLI_A",    "ACC_CLIENT_A",  "IFRS_PKO",       "CLIENT_CASH"),
            ("POS_IFRS_CLI_B",    "ACC_CLIENT_B",  "IFRS_PKO",       "CLIENT_CASH"),
            # LOCAL_GAAP_PKO 头寸组
            ("POS_LGAAP_BANK",    "ACC_BANK_CASH", "LOCAL_GAAP_PKO", "BANK_CASH"),
            ("POS_LGAAP_FEE",     "ACC_FEE_INC",   "LOCAL_GAAP_PKO", "FEE_INCOME"),
            ("POS_LGAAP_CLI_A",   "ACC_CLIENT_A",  "LOCAL_GAAP_PKO", "CLIENT_CASH"),
            ("POS_LGAAP_CLI_B",   "ACC_CLIENT_B",  "LOCAL_GAAP_PKO", "CLIENT_CASH"),
        ],
    )

    # 2. 配置 PKO 触发路由
    cur.executemany(
        "INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES (?, ?, ?)",
        [
            ("DEPOSIT",  "BOOKED",      "IFRS_PKO"),
            ("DEPOSIT",  "BOOKED",      "LOCAL_GAAP_PKO"),
            # WIRE_OUT 执行阶段：仅 IFRS（交易日准则）记账，LOCAL_GAAP 等待交割
            ("WIRE_OUT", "TEMP_BOOKED", "IFRS_PKO"),
            # WIRE_OUT 交割阶段：单次请求同时触发 IFRS 与 LOCAL_GAAP
            ("WIRE_OUT", "BOOKED",      "IFRS_PKO"),
            ("WIRE_OUT", "BOOKED",      "LOCAL_GAAP_PKO"),
        ],
    )

    # 3. 分别为两套 PKO 配置记账规则
    cur.executemany(
        """
        INSERT INTO booking_rules
            (pko_code, biz_type, event_status, book_kind, target_role, sign, affects_contractual, affects_actual)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """,
        [
            # --- DEPOSIT: 两套准则一致，T+0 双口径同步落账 ---
            ("IFRS_PKO",       "DEPOSIT", "BOOKED", "PRINCIPAL", "BANK_CASH",  +1, 1, 1),
            ("IFRS_PKO",       "DEPOSIT", "BOOKED", "PRINCIPAL", "CLIENT_ACC", +1, 1, 1),
            ("LOCAL_GAAP_PKO", "DEPOSIT", "BOOKED", "PRINCIPAL", "BANK_CASH",  +1, 1, 1),
            ("LOCAL_GAAP_PKO", "DEPOSIT", "BOOKED", "PRINCIPAL", "CLIENT_ACC", +1, 1, 1),

            # --- WIRE_OUT (IFRS_PKO): 交易日确认过渡户与手续费，交割日冲平并落 Actual ---
            ("IFRS_PKO", "WIRE_OUT", "TEMP_BOOKED", "PRINCIPAL", "CLIENT_ACC",          -1, 1, 0),
            ("IFRS_PKO", "WIRE_OUT", "TEMP_BOOKED", "PRINCIPAL", "SETTLEMENT_SUSPENSE", +1, 1, 0),
            ("IFRS_PKO", "WIRE_OUT", "TEMP_BOOKED", "FEE",       "CLIENT_ACC",          -1, 1, 0),
            ("IFRS_PKO", "WIRE_OUT", "TEMP_BOOKED", "FEE",       "FEE_INCOME",          +1, 1, 0),

            ("IFRS_PKO", "WIRE_OUT", "BOOKED",      "PRINCIPAL", "SETTLEMENT_SUSPENSE", -1, 1, 0),
            ("IFRS_PKO", "WIRE_OUT", "BOOKED",      "PRINCIPAL", "BANK_CASH",           -1, 1, 1),
            ("IFRS_PKO", "WIRE_OUT", "BOOKED",      "PRINCIPAL", "CLIENT_ACC",          -1, 0, 1),
            ("IFRS_PKO", "WIRE_OUT", "BOOKED",      "FEE",       "CLIENT_ACC",          -1, 0, 1),
            ("IFRS_PKO", "WIRE_OUT", "BOOKED",      "FEE",       "FEE_INCOME",          +1, 0, 1),

            # --- WIRE_OUT (LOCAL_GAAP_PKO): 交割日一步确认本金与手续费，不经过渡户 ---
            ("LOCAL_GAAP_PKO", "WIRE_OUT", "BOOKED", "PRINCIPAL", "BANK_CASH",  -1, 1, 1),
            ("LOCAL_GAAP_PKO", "WIRE_OUT", "BOOKED", "PRINCIPAL", "CLIENT_ACC", -1, 1, 1),
            ("LOCAL_GAAP_PKO", "WIRE_OUT", "BOOKED", "FEE",       "CLIENT_ACC", -1, 1, 1),
            ("LOCAL_GAAP_PKO", "WIRE_OUT", "BOOKED", "FEE",       "FEE_INCOME", +1, 1, 1),
        ],
    )
    cur.execute("COMMIT")


def dump_parallel_positions(conn: sqlite3.Connection, title: str) -> None:
    print(f"\n{'=' * 72}\n{title}\n{'=' * 72}")
    for pko in ("IFRS_PKO", "LOCAL_GAAP_PKO"):
        print(f"[{pko}]")
        for acc_id, c_bal, a_bal, ver in conn.execute(
            """
            SELECT account_id, contractual_balance, actual_balance, version
            FROM positions WHERE pko_code = ? ORDER BY account_id
            """,
            (pko,),
        ):
            print(f"  {acc_id:<14} | C={Decimal(c_bal):>10.2f} | A={Decimal(a_bal):>10.2f} | v{ver}")


def main() -> None:
    conn = sqlite3.connect(":memory:", isolation_level=None)
    conn.executescript(Path("accounting_schema_v3.sql").read_text(encoding="utf-8"))
    seed_multi_pko(conn)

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

    # 1. 存现 10,000 USD：单次请求同时写入 IFRS_PKO 与 LOCAL_GAAP_PKO
    res1 = book_engine.post(BookingRequest(
        ref_id="ORD-001", biz_type="DEPOSIT", event_status="BOOKED",
        client_account_id="ACC_CLIENT_A", amounts={"PRINCIPAL": Decimal("10000.00")},
    ))
    print("ORD-001 posted tx_ids:", res1)

    # 2. 汇出执行 TEMP_BOOKED：仅 IFRS_PKO 确认交易日头寸与手续费，LOCAL_GAAP_PKO 保持不动
    res2 = book_engine.post(BookingRequest(
        ref_id="ORD-002", biz_type="WIRE_OUT", event_status="TEMP_BOOKED",
        client_account_id="ACC_CLIENT_B",
        amounts={"PRINCIPAL": Decimal("2000.00"), "FEE": Decimal("15.00")},
    ))
    print("ORD-002 TEMP_BOOKED tx_ids:", res2)
    dump_parallel_positions(conn, "阶段 1：ORD-002 交易日执行（两套准则口径分化）")

    # 3. 汇出交割 BOOKED：单次请求同时触发 IFRS_PKO（冲过渡户）与 LOCAL_GAAP_PKO（一步确认）
    res3 = book_engine.post(BookingRequest(
        ref_id="ORD-002", biz_type="WIRE_OUT", event_status="BOOKED",
        client_account_id="ACC_CLIENT_B",
        amounts={"PRINCIPAL": Decimal("2000.00"), "FEE": Decimal("15.00")},
    ))
    print("\nORD-002 BOOKED tx_ids:", res3)
    dump_parallel_positions(conn, "阶段 2：ORD-002 交割日清算（两套准则余额完全收敛）")

    # 4. 联合 Storno 冲正：一次性回退 IFRS_PKO (9 条) 与 LOCAL_GAAP_PKO (4 条)
    res4 = book_engine.storno("ORD-002")
    print("\nORD-002 STORNO tx_ids:", res4)
    dump_parallel_positions(conn, "阶段 3：ORD-002 跨 PKO 原子冲正后（两套准则同步归零）")


if __name__ == "__main__":
    main()
