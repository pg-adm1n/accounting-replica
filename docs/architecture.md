# 架构图

本文展示记账、净额、整单重记和表外归集。分批交割、费用更正、对账及冻结流程见 [Position 任务与验收](../TASKS_POSITION_BOOKING_KEEPING.md)。

图用 Mermaid 写，GitHub 上直接渲染。对应代码：`accounting-service`（`BookEngine`、`AccountingController`）、`gl-service`（`BalanceEngine`、`GlController`），表结构见各服务的 Flyway 脚本。

## 1. 服务与数据

```mermaid
flowchart LR
    up["上游订单 / 事件<br/>不在范围内"]
    user["查询方<br/>报表 / 运营"]

    subgraph acc["accounting-service :8082"]
        be["Book Engine<br/>路由扇出 · 规则展开 · 寻户 · Storno"]
        pe["Position keeping<br/>头寸余额 · 按日期回算"]
    end

    subgraph gl["gl-service :8083"]
        bal["Balance Engine<br/>BALSTRU 映射 · 正负重分类 · 汇总 · 试算平衡"]
    end

    accdb[("accounting 库<br/>position · booking_tx · booking_rule ...")]
    gldb[("gl 库<br/>balstru · balacc · balstru_rule")]

    up -- "POST /bookings" --> be
    be -- "同一事务" --> pe
    be --> accdb
    pe --> accdb
    user -- "GET /positions · /bookings" --> pe
    user -- "GET /gl/{balstruId}" --> bal
    bal -- "GET /positions/batch?pko=&asOf=<br/>只读 REST" --> pe
    bal --> gldb
```

accounting-service 是头寸的唯一写入方；gl-service 不存头寸，每次请求都通过 REST 现取。

Book Engine 和 Balance Engine 是参考平台的官方用语。把 Position keeping 画成单独一块是**本项目自己的模块划分**：公开资料里没有名为 "Position Engine" 的独立组件，代码里头寸维护也在 `BookEngine` 的同一事务内完成。

## 2. 一次记账：`POST /bookings`

```mermaid
sequenceDiagram
    autonumber
    participant U as 上游
    participant C as AccountingController
    participant B as BookEngine
    participant DB as accounting 库

    U->>C: POST /bookings (refId, bizType, eventStatus, amounts ...)
    C->>B: book(req)
    B->>B: 校验必填字段、金额（正数、按资产主数据校验精度、上限）
    B->>DB: pg_advisory_xact_lock(refId)，同一订单串行
    B->>B: 取业务时区今天，校验 bookingDate 范围
    alt eventStatus = REVERSED
        B->>DB: 读该 refId 未冲正的分录（当前一代）
        B->>DB: 追加镜像分录（storno_of 指向原分录）
    else 其他状态
        B->>DB: pko_routing 查出要记账的 PKO
        B->>DB: 已冲正？是则 422
        loop 每个 PKO
            B->>DB: 校验请求摘要与成交条件，写入事件批次
            Note over B,DB: 同事件同载荷不重复入账，内容冲突返回 409
            B->>DB: 读 primary_rule 生成主分录；客户现金先记净额头寸，合计再记客户账户
            B->>DB: 读 booking_rule，按 book kind 为每条主分录生成派生（对冲）分录
            B->>B: 按资产校验借贷合计为 0（合同口径 / 实际口径）
            B->>DB: INSERT booking_tx，按 pos_id 顺序更新 position
        end
    end
    B-->>C: BookingResult(postedTxIdsByPko)
    C-->>U: 200，冲突 409，业务拒绝 422（整笔回滚）
```

## 3. 多 PKO 扇出：以 `SEC_BUY` 为例

客户 C 买入 100 股 `US0378331005`，成交金额 10,000 USD。IFRS 在交易日和交割日各记一次；Local GAAP 只在交割日一步记账。

```mermaid
flowchart TB
    t["TEMP_BOOKED<br/>交易日"]
    s["BOOKED<br/>交割日"]
    r["REVERSED<br/>冲正"]

    subgraph ifrs["IFRS_PKO"]
        i1["合同口径<br/>客户现金 DR 10,000（经净额头寸）/ 过渡户 CR 10,000<br/>客户托管 CR 100 / 托管行证券 DR 100"]
        i2["冲过渡户：过渡户 DR / 银行现金 CR（合同）<br/>实际口径：客户现金 DR / 银行现金 CR<br/>客户托管 CR / 托管行证券 DR"]
    end

    subgraph lg["LOCAL_GAAP_PKO"]
        l2["一步记账，两个口径同时<br/>客户现金 DR / 银行现金 CR<br/>托管行证券 DR / 客户托管 CR"]
    end

    t --> i1
    s --> i2
    s --> l2
    r -. "所有 PKO 的分录逐条镜像冲正" .-> ifrs
    r -.-> lg
```

每对分录里，前一项是主分录（系统定义），后一项是派生分录（银行按 book kind 配置目标账户）。借贷平衡按资产分别校验：USD 合计为 0，每只证券的数量合计为 0。证券是客户托管资产，在 GL 里按数量列在表外部分。

## 4. GL 查询与下钻

```mermaid
sequenceDiagram
    participant Q as 查询方
    participant G as gl-service
    participant A as accounting-service

    Q->>G: GET /gl/IFRS_BS_PNL?asOf=2026-12-10
    G->>A: GET /positions/batch?pko=IFRS_PKO&asOf=2026-12-10
    A-->>G: 由 booking_tx 回算的头寸
    G->>G: 按 balstru_rule 映射到叶子科目<br/>先按账户（ledger container），再按头寸类型<br/>余额方向决定存款 / 透支重分类；证券只进表外科目
    G->>G: 按原始余额（借正贷负）汇总科目树<br/>各科目按自己的借 / 贷方向展示<br/>表内、表外分别校验借贷相等
    G-->>Q: 科目余额

    Q->>G: GET /gl/IFRS_BS_PNL/accounts/1020
    G-->>Q: contributions[]：posId、规则方向、金额
    Q->>A: GET /bookings?posId=...
    A-->>Q: 该头寸的分录（含 refId）
    Q->>A: GET /bookings?refId=...
    A-->>Q: 该订单在所有 PKO 的分录
```

## 5. 数据模型

```mermaid
erDiagram
    pko ||--o{ position : "pko_code"
    pko ||--o{ pko_routing : "pko_code"
    pko ||--o{ primary_rule : "pko_code"
    pko ||--o{ booking_rule : "pko_code"
    pko ||--o{ booking_batch : "pko_code"
    pko_routing }o--o{ primary_rule : "按 bizType + eventStatus + PKO 选主分录规则"
    primary_rule }o--o| booking_rule : "按 book kind 找派生分录目标"
    booking_rule }o--|| system_account : "dest_role 寻户"
    booking_batch ||--|{ booking_tx : "一批 = 订单 + PKO + 事件状态 + 代次 + 事件键"
    position ||--o{ booking_tx : "分录落到头寸"
    booking_tx |o--o| booking_tx : "storno_of 冲正 / 重记前冲销"
    position_container ||--o{ position : "账户归属"
    booking_event ||--o{ position_net : "分项和扫平"
    booking_event ||--o{ event_component : "事件请求的金额"

    position {
        text pos_id PK
        text account_id
        text pko_code FK
        text pos_type "含 NET 净额头寸"
        text asset "币种或证券代码"
        text asset_kind "CASH 或 SECURITY"
        numeric contractual_balance
        numeric actual_balance
    }
    booking_batch {
        text ref_id PK
        text pko_code PK
        text event_status PK "含 REVERSED、REBOOKED"
        int generation PK
        text event_key PK
    }
    booking_tx {
        bigint tx_id PK
        text ref_id FK
        int generation FK
        text event_key FK
        text pos_id FK
        text book_kind "含 TOTAL"
        date booking_date
        numeric contractual_delta
        numeric actual_delta
        bigint storno_of FK "唯一"
    }
    primary_rule {
        text pko_code FK
        text biz_type
        text event_status
        text book_kind
        text target_role
        text side "DR 或 CR"
        boolean affects_contractual
        boolean affects_actual
        text counter_role "系统固定的对冲角色，可空"
    }
    booking_rule {
        text pko_code FK
        text biz_type
        text event_status
        text book_kind "唯一键之一"
        text dest_role
    }
    pko_routing {
        text biz_type PK
        text event_status PK
        text pko_code PK
    }
    system_account {
        text role PK
        text account_id
    }
    booking_event {
        text event_key PK
        text ref_id
        text event_status
        bigint event_version
        text biz_type
        text client_account_id
        text depot_id
        text asset_id
    }
    event_component {
        text event_key PK
        text book_kind PK
        numeric amount
    }
    pko {
        text pko_code PK
        text name
    }
```

```mermaid
erDiagram
    balstru ||--|{ balacc : "科目树"
    balacc |o--o{ balacc : "parent_id"
    balstru ||--|{ balstru_rule : "映射规则"
    balstru_rule }o--|| balacc : "目标叶子科目"

    balstru {
        text balstru_id PK
        text pko_code "读哪个 PKO"
        text balance_basis "CONTRACTUAL 或 ACTUAL"
    }
    balacc {
        text balstru_id PK
        text balacc_id PK
        text parent_id FK
        text node_type "OWNER 或 LEAF"
        text category "ASSET / LIABILITY / PNL / EQUITY / OFF_BALANCE"
        char cred_deb "D 借方 或 C 贷方"
        boolean closed "只关闭，不删除"
    }
    balstru_rule {
        int rule_id PK
        text account_id "ledger container，优先"
        text pos_type
        text balance_side "ANY / DEBIT / CREDIT"
        text target_balacc_id FK
    }
```

`balstru_rule` 和 accounting 的 `position` 之间没有外键：两者在不同的库里，靠 `account_id`、`pos_type` 和 `pko_code` 在运行时对上。

## 6. Position 与 PKO

每个头寸只属于一个 PKO：同一个账户、同一个资产在每个 PKO 下各有一行头寸，余额互不影响。`pko` 表是 PKO 的主数据，`position`、`pko_routing`、`booking_rule`、`booking_batch` 的 `pko_code` 都用外键指向它；`booking_tx` 通过指向 `booking_batch` 和 `position (pos_id, pko_code)` 的外键间接受约束，所以一条 IFRS 分录不可能落到 Local GAAP 的头寸上。

### 一个账户，每个 PKO 一行头寸

下图是种子数据，加上客户 C 买入 `US0378331005` 后自动开立的证券头寸。`ACC_FEE_INC` 和 `ACC_FEE_SEC` 头寸类型相同，GL 靠账户把它们映射到不同科目；`ACC_NET` 是净额头寸，每次记账后都回到 0。Local GAAP 交割日一步记账、不经过渡户，所以没有过渡户头寸。

```mermaid
flowchart LR
    subgraph ifrs["IFRS_PKO"]
        i_cli_a["POS_IFRS_CLI_A<br/>CLIENT_CASH · USD"]
        i_cli_b["POS_IFRS_CLI_B<br/>CLIENT_CASH · USD"]
        i_cli_c["POS_IFRS_CLI_C<br/>CLIENT_CASH · USD"]
        i_bank["POS_IFRS_BANK<br/>BANK_CASH · USD"]
        i_susp["POS_IFRS_SUSP<br/>SETTLEMENT_SUSPENSE · USD"]
        i_fee["POS_IFRS_FEE<br/>FEE_INCOME · USD"]
        i_fee_sec["POS_IFRS_FEE_SEC<br/>FEE_INCOME · USD"]
        i_net["POS_IFRS_NET<br/>NET · USD"]
        i_dep_c["IFRS_PKO/DEP_CLIENT_C/US0378331005<br/>CLIENT_SECURITIES · 证券"]
        i_dep_cust["IFRS_PKO/DEP_CUSTODIAN/US0378331005<br/>CUSTODY_SECURITIES · 证券"]
    end

    subgraph accts["账户 account_id"]
        a_cli_a["ACC_CLIENT_A"]
        a_cli_b["ACC_CLIENT_B"]
        a_cli_c["ACC_CLIENT_C"]
        a_bank["ACC_BANK_CASH"]
        a_susp["ACC_SUSPENSE"]
        a_fee["ACC_FEE_INC"]
        a_fee_sec["ACC_FEE_SEC"]
        a_net["ACC_NET"]
        a_dep_c["DEP_CLIENT_C"]
        a_dep_cust["DEP_CUSTODIAN"]
    end

    subgraph lgaap["LOCAL_GAAP_PKO"]
        l_cli_a["POS_LGAAP_CLI_A<br/>CLIENT_CASH · USD"]
        l_cli_b["POS_LGAAP_CLI_B<br/>CLIENT_CASH · USD"]
        l_cli_c["POS_LGAAP_CLI_C<br/>CLIENT_CASH · USD"]
        l_bank["POS_LGAAP_BANK<br/>BANK_CASH · USD"]
        l_fee["POS_LGAAP_FEE<br/>FEE_INCOME · USD"]
        l_fee_sec["POS_LGAAP_FEE_SEC<br/>FEE_INCOME · USD"]
        l_net["POS_LGAAP_NET<br/>NET · USD"]
        l_dep_c["LOCAL_GAAP_PKO/DEP_CLIENT_C/US0378331005<br/>CLIENT_SECURITIES · 证券"]
        l_dep_cust["LOCAL_GAAP_PKO/DEP_CUSTODIAN/US0378331005<br/>CUSTODY_SECURITIES · 证券"]
    end

    i_cli_a --- a_cli_a --- l_cli_a
    i_cli_b --- a_cli_b --- l_cli_b
    i_cli_c --- a_cli_c --- l_cli_c
    i_bank --- a_bank --- l_bank
    i_susp --- a_susp
    i_fee --- a_fee --- l_fee
    i_fee_sec --- a_fee_sec --- l_fee_sec
    i_net --- a_net --- l_net
    i_dep_c -.- a_dep_c -.- l_dep_c
    i_dep_cust -.- a_dep_cust -.- l_dep_cust
```

实线是种子数据里预先开好的现金头寸；虚线是证券头寸，在该 PKO 第一次记到这只证券时自动开立（IFRS 在交易日，Local GAAP 在交割日）。约束 `UNIQUE (account_id, asset, pko_code)` 保证一个账户、一个资产在一个 PKO 下只有一行。

### 记账时怎么按 PKO 找到头寸

```mermaid
flowchart TB
    req["POST /bookings<br/>bizType · eventStatus · clientAccountId · depotId · assetId · amounts"]
    route["pko_routing<br/>(bizType, eventStatus) → 一个或多个 pko_code"]
    req --> route
    route --> perpko

    subgraph perpko["对每个 PKO 分别执行"]
        direction TB
        batch["booking_batch<br/>认领 (refId, pko_code, eventStatus, generation, eventKey)"]
        rules["primary_rule + booking_rule<br/>按 pko_code 取该 PKO 的主分录规则和派生分录目标"]
        role["角色 → 账户<br/>CLIENT_ACC → clientAccountId（经净额头寸）<br/>CLIENT_DEPOT → depotId<br/>其他角色 → system_account"]
        pos["position<br/>按 (account_id, asset, pko_code) 找头寸<br/>证券头寸不存在则自动开立"]
        tx["booking_tx<br/>(pos_id, pko_code) 外键指向该 PKO 的头寸"]
        batch --> rules --> role --> pos --> tx
    end

    tx --> gl["GL：每个 BALSTRU 只读一个 PKO<br/>IFRS_BS_PNL ← IFRS_PKO 合同口径<br/>LGAAP_BS_PNL ← LOCAL_GAAP_PKO 实际口径"]
```

## 7. 主分录、派生分录与净额头寸

以 IFRS 交易日的汇出（2,000 USD，手续费 15 USD）为例。左边是系统定义的主分录，右边是派生分录：手续费的目标账户由银行按 book kind 配置；交易日记入过渡户的那条由系统固定，保证交割日冲掉的是同一个过渡户。客户账户只看到一行合计。

```mermaid
flowchart LR
    subgraph primary["主分录（primary_rule，系统定义）"]
        p1["净额头寸 DR 2,000<br/>PRINCIPAL"]
        p2["净额头寸 DR 15<br/>FEE"]
        t1["净额头寸 CR 2,015<br/>TOTAL"]
        t2["客户 B 账户 DR 2,015<br/>TOTAL"]
    end
    subgraph secondary["派生分录（booking_rule，银行配置）"]
        s1["过渡户 CR 2,000<br/>PRINCIPAL → 过渡户（系统固定 counter_role）"]
        s2["支付手续费收入 CR 15<br/>FEE → FEE_INCOME"]
    end
    p1 -- 对冲 --> s1
    p2 -- 对冲 --> s2
    p1 & p2 -. 合计 .-> t1
    t1 -.- t2
```

净额头寸每次记账后都回到 0，所以不出现在 GL 里。

## 8. 重新记账（rebook）

```mermaid
sequenceDiagram
    participant O as 运营
    participant B as BookEngine
    participant DB as accounting 库

    O->>DB: 修改 booking_rule（例如手续费改记另一个收入户）
    O->>B: POST /bookings/{refId}/rebook
    B->>DB: 订单加锁；已冲正则 422
    B->>DB: 检查当前一代的每个事件都记录了请求内容
    B->>DB: 当前一代分录全部镜像冲销（REBOOKED，代次不变）
    loop 当前一代记录的每个事件
        B->>DB: 用当前规则重新记账，代次 + 1
    end
    B-->>O: BookingResult（REBOOKED）
    Note over B,DB: 之后上游重放旧事件是空操作；新事件和 Storno 都落在新一代
```
