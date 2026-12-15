# 架构图

图用 Mermaid 写，GitHub 上直接渲染。对应代码：`accounting-service`（`BookEngine`、`AccountingController`）、`gl-service`（`BalanceEngine`、`GlController`），表结构见各服务的 Flyway 脚本。

## 1. 服务与数据

```mermaid
flowchart LR
    up["上游订单 / 事件<br/>不在范围内"]
    user["查询方<br/>报表 / 运营"]

    subgraph acc["accounting-service :8082"]
        be["Book Engine<br/>路由扇出 · 规则展开 · 寻户 · Storno"]
        pe["Position Engine<br/>头寸余额 · 按日期回算"]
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
    bal -- "GET /positions?pko=&asOf=<br/>只读 REST" --> pe
    bal --> gldb
```

accounting-service 是头寸的唯一写入方；gl-service 不存头寸，每次请求都通过 REST 现取。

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
    B->>B: 校验必填字段、金额（正数、2 位小数、上限）
    B->>DB: pg_advisory_xact_lock(refId)，同一订单串行
    B->>B: 取业务时区今天，校验 bookingDate 范围
    alt eventStatus = REVERSED
        B->>DB: 读该 refId 未冲正的分录
        B->>DB: 追加镜像分录（storno_of 指向原分录）
    else 其他状态
        B->>DB: pko_routing 查出要记账的 PKO
        B->>DB: 已冲正？是则 422
        loop 每个 PKO
            B->>DB: INSERT booking_batch ON CONFLICT DO NOTHING
            Note over B,DB: 已存在 = 重放，跳过该 PKO
            B->>DB: 读 booking_rule，展开分录行并寻户
            B->>B: 按资产校验借贷合计为 0（合同口径 / 实际口径）
            B->>DB: INSERT booking_tx，按 pos_id 顺序更新 position
        end
    end
    B-->>C: BookingResult(postedTxIdsByPko)
    C-->>U: 200，失败时 422（整笔回滚）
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
    G->>A: GET /positions?pko=IFRS_PKO&asOf=2026-12-10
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
    pko_routing }o--o{ booking_rule : "按 bizType + eventStatus + PKO 选规则"
    booking_rule }o--|| system_account : "target_role 寻户（非客户角色）"
    booking_batch ||--|{ booking_tx : "一批 = 订单 + PKO + 事件状态"
    position ||--o{ booking_tx : "分录落到头寸"
    booking_tx |o--o| booking_tx : "storno_of 冲正"

    position {
        text pos_id PK
        text account_id
        text pko_code
        text pos_type
        text asset "USD 或 ISIN"
        text asset_kind "CASH 或 SECURITY"
        numeric contractual_balance
        numeric actual_balance
    }
    booking_batch {
        text ref_id PK
        text pko_code PK
        text event_status PK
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
        text pko_code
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

`balstru_rule` 和 accounting 的 `position` 之间没有外键：两者在不同的库里，靠 `pko_code` 和 `pos_type` 在运行时对上。
