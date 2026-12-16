# 架构图

本文展示基础路径。完整的事件、未结、批次及估值接口见 [Position 任务与验收](../TASKS_POSITION_BOOKING_KEEPING.md)。按笔计费、主分录与对手分录、净额头寸、总账容器及重记的目标结构见[七人研发路线图](accounting-gl-roadmap.md)。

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
    B->>B: 校验必填字段、金额（正数、资产精度、上限）
    B->>DB: pg_advisory_xact_lock(refId)，同一订单串行
    B->>B: 取业务时区今天，校验 bookingDate 范围
    B->>DB: 核对事件摘要、原单及未结项，验证期间可写
    alt eventStatus = REVERSED
        B->>DB: 读该 refId 未冲正的分录
        B->>DB: 追加镜像分录（storno_of 指向原分录）
    else 其他状态
        B->>DB: 首次保存主分录模板、对手规则和账户，按 order_rule 找 PKO
        B->>DB: 已冲正？是则 422
        loop 每个 PKO
            B->>DB: 按事件键插入 booking_batch
            B->>DB: 读 order_rule，寻户并计算客户净额
            B->>B: 按资产校验借贷合计为 0（合同口径 / 实际口径）
            B->>DB: INSERT booking_tx，按 pos_id 顺序更新 position
        end
    end
    B-->>C: BookingResult(postedTxIdsByPko)
    C-->>U: 200，事件冲突 409，业务拒绝 422（整笔回滚）
```

## 3. 多 PKO 扇出：以 `SEC_BUY` 为例

客户 C 买入 100 股 `US0378331005`，成交金额 10,000 USD。IFRS 在交易日和交割日各记一次；Local GAAP 只在交割日一步记账。

```mermaid
flowchart TB
    t["TEMP_BOOKED<br/>交易日"]
    s["BOOKED<br/>交割日"]
    r["REVERSED<br/>冲正"]

    subgraph ifrs["IFRS_PKO"]
        i1["合同口径<br/>客户现金 DR 10,000 / 过渡户 CR 10,000<br/>托管行证券 DR 100 / 客户托管 CR 100"]
        i2["冲过渡户：过渡户 DR / 银行现金 CR（合同）<br/>实际口径：客户现金 DR / 银行现金 CR<br/>托管行证券 DR / 客户托管 CR"]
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

借贷平衡按资产分别校验：USD 合计为 0，每只证券的数量合计为 0。证券是客户托管资产，不进 GL。

## 4. GL 查询与下钻

```mermaid
sequenceDiagram
    participant Q as 查询方
    participant G as gl-service
    participant A as accounting-service

    Q->>G: GET /gl/IFRS_BS_PNL?asOf=2026-12-10
    G->>A: GET /positions/batch?pko=IFRS_PKO&asOf=2026-12-10
    A-->>G: 由 booking_tx 回算的头寸
    G->>G: 跳过 SECURITY 头寸，按 balstru_rule 映射到科目<br/>余额方向决定存款 / 透支重分类
    G->>G: 科目树汇总、试算平衡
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
    pko ||--o{ primary_template : "固定客户分录"
    pko ||--o{ counterpart_rule : "内部对手分录"
    pko ||--o{ booking_batch : "pko_code"
    pko_routing }o--o{ order_rule : "按订单保存路由和规则"
    counterpart_rule }o--|| system_account : "target_role 寻户（非客户角色）"
    booking_batch ||--|{ booking_tx : "订单 + PKO + 事件状态 + 事件键"
    booking_event ||--o{ event_component : "订单条款及交割金额"
    booking_event ||--o{ position_net : "净额与明细"
    position_container ||--o{ position : "承载头寸"
    position ||--o{ booking_tx : "分录落到头寸"
    booking_tx |o--o| booking_tx : "storno_of 冲正"

    position {
        text pos_id PK
        text account_id
        text pko_code FK
        text pos_type
        text asset "币种或证券代码"
        text asset_kind "CASH 或 SECURITY"
        numeric contractual_balance
        numeric actual_balance
    }
    booking_batch {
        text ref_id PK
        text pko_code PK
        text event_status PK
        text event_key PK
    }
    booking_tx {
        bigint tx_id PK
        text ref_id FK
        text pos_id FK
        text book_kind
        date booking_date
        numeric contractual_delta
        numeric actual_delta
        bigint storno_of FK "唯一"
    }
    booking_rule {
        text pko_code FK
        text biz_type
        text event_status
        text book_kind
        text target_role
        text side "DR 或 CR"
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
        text category "ASSET / LIABILITY / PNL"
    }
    balstru_rule {
        int rule_id PK
        text pos_type
        text balance_side "ANY / DEBIT / CREDIT"
        text target_balacc_id FK
    }
```

`balstru_rule` 和 accounting 的 `position` 之间没有外键：两者在不同的库里，靠 `pko_code`、`pos_type` 和可选的 `container_id` 在运行时对上。

## 6. Position 与 PKO

每个头寸只属于一个 PKO：同一个账户、同一个资产在每个 PKO 下各有一行头寸，余额互不影响。`pko` 表是 PKO 的主数据，`position`、`pko_routing`、`booking_rule`、`booking_batch` 的 `pko_code` 都用外键指向它；`booking_tx` 通过指向 `booking_batch` 和 `position (pos_id, pko_code)` 的外键间接受约束，所以一条 IFRS 分录不可能落到 Local GAAP 的头寸上。

### 一个账户，每个 PKO 一行头寸

下图是种子数据，加上客户 C 买入 `US0378331005` 后自动开立的证券头寸。Local GAAP 交割日一步记账、不经过渡户，所以没有过渡户头寸。

```mermaid
flowchart LR
    subgraph ifrs["IFRS_PKO"]
        i_cli_a["POS_IFRS_CLI_A<br/>CLIENT_CASH · USD"]
        i_cli_b["POS_IFRS_CLI_B<br/>CLIENT_CASH · USD"]
        i_cli_c["POS_IFRS_CLI_C<br/>CLIENT_CASH · USD"]
        i_bank["POS_IFRS_BANK<br/>BANK_CASH · USD"]
        i_susp["POS_IFRS_SUSP<br/>SETTLEMENT_SUSPENSE · USD"]
        i_fee["POS_IFRS_FEE<br/>FEE_INCOME · USD"]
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
        a_dep_c["DEP_CLIENT_C"]
        a_dep_cust["DEP_CUSTODIAN"]
    end

    subgraph lgaap["LOCAL_GAAP_PKO"]
        l_cli_a["POS_LGAAP_CLI_A<br/>CLIENT_CASH · USD"]
        l_cli_b["POS_LGAAP_CLI_B<br/>CLIENT_CASH · USD"]
        l_cli_c["POS_LGAAP_CLI_C<br/>CLIENT_CASH · USD"]
        l_bank["POS_LGAAP_BANK<br/>BANK_CASH · USD"]
        l_fee["POS_LGAAP_FEE<br/>FEE_INCOME · USD"]
        l_dep_c["LOCAL_GAAP_PKO/DEP_CLIENT_C/US0378331005<br/>CLIENT_SECURITIES · 证券"]
        l_dep_cust["LOCAL_GAAP_PKO/DEP_CUSTODIAN/US0378331005<br/>CUSTODY_SECURITIES · 证券"]
    end

    i_cli_a --- a_cli_a --- l_cli_a
    i_cli_b --- a_cli_b --- l_cli_b
    i_cli_c --- a_cli_c --- l_cli_c
    i_bank --- a_bank --- l_bank
    i_susp --- a_susp
    i_fee --- a_fee --- l_fee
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
        batch["booking_batch<br/>认领 (refId, pko_code, eventStatus, eventKey)"]
        rules["order_rule<br/>按 pko_code 取该 PKO 自己的规则"]
        role["target_role → 账户<br/>CLIENT_ACC → clientAccountId<br/>CLIENT_DEPOT → depotId<br/>其他角色 → system_account"]
        pos["position<br/>按 (account_id, asset, pko_code) 找头寸<br/>证券头寸不存在则自动开立"]
        tx["booking_tx<br/>(pos_id, pko_code) 外键指向该 PKO 的头寸"]
        batch --> rules --> role --> pos --> tx
    end

    tx --> gl["GL：每个 BALSTRU 只读一个 PKO<br/>IFRS_BS_PNL ← IFRS_PKO 合同口径<br/>LGAAP_BS_PNL ← LOCAL_GAAP_PKO 实际口径"]
```
