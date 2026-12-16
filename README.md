# Accounting & GL Replica

本项目模拟银行核心系统的记账与总账处理。技术栈为 Java 21 + Spring Boot 4.2，两个服务通过同步 REST 通信，各用一个 Postgres 库。订单、支付等上游业务不在范围内，由调用方通过 `POST /bookings` 提交事件状态。
最初的 Python + SQLite 单文件原型保留在 `prototype/`。
领域知识（Gemini / ChatGPT 说法与公开资料核对、可信度标注）见 [docs/accounting-gl-knowledge.md](docs/accounting-gl-knowledge.md)。

**当前定位为记账原型。** IFRS 与 Local GAAP 是演示配置，PKO 与准则的对应关系由项目自行设定。`balanced=true` 仅表示根科目汇总相等且未发现未映射头寸，不能单独证明交割完成或报表可发布。

- [Position 头寸管理与跨模块集成需求](docs/position-booking-keeping-requirements.md)
- [Position Booking 与 Keeping 任务、接口及验收样例](TASKS_POSITION_BOOKING_KEEPING.md)
- [历史评审及 7 个实测反例](docs/accounting-gl-review.md)
- [七人研发路线图、ACPC 记账设计与上下游联调验收](docs/accounting-gl-roadmap.md) · [查看分工图](docs/accounting-gl-roadmap.png)

## 服务

| 服务 | 端口 | 职责 | 数据 |
|---|---|---|---|
| `accounting-service` | 8082 | Book Engine + Position keeping：PKO 路由扇出、规则展开、寻户、不可变分录、头寸、跨 PKO Storno。**头寸的唯一写入方** | `accounting` |
| `gl-service` | 8083 | Balance Engine：按 BALSTRU 只读拉取某个 PKO 的头寸，正负重分类、科目树汇总、试算平衡；支持按日期查历史和科目下钻 | `gl` |

命名说明：Book Engine、Balance Engine 是参考平台的官方用语；Position keeping 在参考平台中指头寸管理这一职能（官方课程名为 "Position- and Bookkeeping (PKP)"），公开资料里没有名为 "Position Engine" 的独立组件。本项目把头寸维护划为 accounting-service 内的一个模块边界，这是**本项目自己的抽象**，不代表参考平台的组件划分。依据见 [知识文档 3.2 节](docs/accounting-gl-knowledge.md)。

```mermaid
flowchart LR
    up["上游订单 / 事件"] -- "POST /bookings" --> acc["accounting-service<br/>Book Engine + Position keeping"]
    gl["gl-service<br/>Balance Engine"] -- "GET /positions/batch?pko=&asOf=" --> acc
    acc --> accdb[("accounting 库")]
    gl --> gldb[("gl 库")]
```

更多图（记账时序、多 PKO 扇出、GL 下钻、数据模型、Position 与 PKO 的关系）见 [docs/architecture.md](docs/architecture.md)。

## 关键约束

- **借贷平衡在写入时强制**：分录 delta 一律借正贷负（DR = +，CR = −），每个 (订单, PKO, 事件状态, 代次, 事件键) 批次在 Contractual 和 Actual 两个口径上都必须合计为 0，否则拒绝（422）。
- **记账与头寸在同一事务**：多 PKO 扇出和 Storno 要么全部落账，要么全部回滚；所以记账（Book Engine）和头寸维护（Position keeping）不拆成两个服务。
- **按事件去重**。以来源和事件 ID 标识新请求。未传 ID 时沿用订单号和状态。同键同内容重试返回空的新增分录集合，改动载荷返回 409。通过 `GET /positions/events?refId=...` 查询原凭证。
- **按订单串行**。成交时保存路由、分录规则和系统账户。分批交割显式传 `partial=true` 和唯一 `eventId`。冲正必须匹配原单的业务类型和客户，未知原单拒绝。
- **按资产校验**。每个币种、每只证券分别检查借贷相等。托管归属、资产有效期、金额精度和累计余额越界检查失败时整笔回滚。
- **分录不可变**：`booking_tx` 的 UPDATE / DELETE / TRUNCATE 由数据库触发器拒绝；冲正只能追加镜像分录，`storno_of` 唯一约束保证每条分录最多被冲正一次。
- **记账日与历史**：每条分录带 `booking_date`（请求可传 `bookingDate`，默认为业务时区 `BUSINESS_ZONE`（默认 Europe/Zurich）的当天；不能是未来，也不能早于同一 `refId` 已有的记账日）。历史头寸从最近一次冻结快照及后续流水回算，无快照时回放全部流水。冻结日及之前禁止新增记账。
- **GL 获取头寸**。gl-service 只读 Accounting 的头寸批次。发布时独立保存报表、贡献明细和映射规则。

- **主分录及派生分录**。系统模板 `primary_rule` 与对手规则 `booking_rule` 在首次记账时按订单保存。每个现金币种先经过净额头寸，再按 `TOTAL` 汇总到账。分批交割按事件键去重，整单重记另有代次。
- **GL 方向与表外**。账户规则优先于类型规则，按科目的借贷方向展示余额，已关闭科目禁止归集。托管与清算合约按资产独立检查表外数量平衡。证券佣金沿用 4020 / P200，汇兑损益使用 4040 / P400。
- **数据库升级**。沿用 Accounting V1–V6、GL V1–V4，后续迁移分别至 V12、V8。参考结构见 [db/schema.sql](db/schema.sql)。仅在有记录的情况下恢复旧订单条款。V5 以前无法可靠恢复的订单保留流水并列入人工核对。早期本地试验分支的同号迁移与此版本不兼容，请勿直接用于已有试验库。

## 业务类型与事件状态

上游每次状态变化都调一次 `POST /bookings`：`TEMP_BOOKED` = 交易日（已成交未交割），`BOOKED` = 交割日，`REVERSED` = 冲正。

| bizType | TEMP_BOOKED（交易日） | BOOKED（交割日） |
|---|---|---|
| `FX_SPOT` | — | 两币种通过各自的外汇清算头寸平衡 |
| `DEPOSIT` | — | IFRS + Local GAAP |
| `WIRE_OUT` | 仅 IFRS（经过渡户） | IFRS 冲过渡户 + Local GAAP 一步记账 |
| `SEC_BUY` / `SEC_SELL` | 仅 IFRS：现金挂过渡户，证券按数量记合同口径 | IFRS 冲过渡户、现金与证券落实际口径；Local GAAP 一步记账 |
| `FUT_BUY` / `FUT_SELL`、`VAR_MARGIN_IN` / `VAR_MARGIN_OUT` | — | IFRS + Local GAAP，两个口径一次记账 |
| `OPT_BUY` / `OPT_SELL`、`OPT_EXERCISE`、`OPT_EXPIRE` | — | IFRS + Local GAAP，两个口径一次记账 |

手续费的目标账户按业务区分：汇出手续费记 `ACC_FEE_INC`（支付手续费收入），证券佣金记 `ACC_FEE_SEC`（证券佣金收入）。

**客户买入证券（`SEC_BUY`）**：金额项 `PRINCIPAL`（现金）、可选 `FEE`、`QUANTITY`（证券数量），另需 `depotId`（客户托管账户）和 `assetId`（证券代码，如 ISIN）。证券头寸在第一次记账时按（托管账户, 证券, PKO）自动开立，客户托管头寸为贷方（银行代客户持有），银行在托管行的头寸为借方。客户证券是托管资产，**不进银行资产负债表**，在 GL 里按数量列在表外部分；也可以在 `GET /positions` 中按数量查看。借贷平衡按资产分别校验：美元合计为 0，每只证券的数量合计为 0。`PRINCIPAL` 和 `QUANTITY` 必填（`required_book_kind`）；同一订单的交割必须落在交易日用过的同一客户账户、托管账户和证券上。

**标的类型**：证券主数据表 `security` 记录代码、类型（`EQUITY` / `BOND` / `FUND` / `FUTURE` / `OPTION`），衍生品另有合约乘数和到期日。`biz_type_instrument` 规定每个业务类型能交易哪些类型，这些业务类型的请求必须带主数据里有的 `assetId`。所有金额（成交金额、应计利息、变动保证金、权利金、行权结算款）都由上游算好传入，accounting 不看价格和乘数。现金精度由资产主数据控制，股票数量最多 8 位、基金和债券最多 4 位，期货和期权按整数张记账；债券的 `QUANTITY` 是面值。

| bizType | 标的 | 金额项（* 必填） | 记账 |
|---|---|---|---|
| `SEC_BUY` | 股票、债券、基金 | `PRINCIPAL`*、`QUANTITY`*、`FEE`、`ACCRUED_INTEREST`（仅债券） | 应计利息和成交金额一样由客户付给市场 |
| `SEC_SELL` | 股票、债券、基金 | 同上 | `SEC_BUY` 的反向：客户交出证券、收到现金，手续费仍由客户付 |
| `FUT_BUY` / `FUT_SELL` | 期货 | `QUANTITY`*（张数）、`FEE` | 客户托管户对清算所（`DEP_CCP`）记张数，可多可空 |
| `VAR_MARGIN_IN` / `VAR_MARGIN_OUT` | 期货 | `VARIATION_MARGIN`* | 每日盯市盈亏：客户收到 / 付出现金，对方是银行现金 |
| `OPT_BUY` / `OPT_SELL` | 期权 | `QUANTITY`*、`PREMIUM`*、`FEE` | 只做多头：买入付权利金，卖出平仓收权利金 |
| `OPT_EXERCISE` | 期权 | `QUANTITY`*、`PRINCIPAL`、`FEE` | 平掉合约；现金交割时 `PRINCIPAL` 是客户收到的结算款，实物交割由上游另记一笔 `SEC_BUY` / `SEC_SELL` |
| `OPT_EXPIRE` | 期权 | `QUANTITY`* | 到期作废，平掉合约 |

## 接口

| 服务 | 接口 | 说明 |
|---|---|---|
| accounting | `POST /bookings/{refId}/rebook` | 镜像当前代并用当前规则重放原始事件。每次成功调用产生新代次，超时先查询流水 |
| accounting | `POST /bookings/rebook` | 已交割费用的目标户更正，默认预览，认证模式下需双人复核 |
| accounting | `POST /bookings` | 提交事件状态记账；`REVERSED` 触发 Storno |
| accounting | `GET /positions?pko=&asOf=` | 实时头寸，或回算到某日日终的头寸 |
| accounting | `GET /bookings?refId=` / `?posId=&asOf=` | 某订单在所有 PKO 的分录，或某头寸的分录 |
| gl | `GET /gl/{balstruId}?asOf=` | 科目树、试算平衡，可按日期查历史 |
| gl | `GET /gl/{balstruId}/accounts/{balaccId}?asOf=` | 下钻：该科目由哪些头寸、经哪条规则（借方/贷方）构成；父科目汇总其下所有叶子 |

下钻链路：GL 科目 → `contributions[].posId` → `GET /bookings?posId=` → 分录的 `refId` → `GET /bookings?refId=`。

## 收费、计息与年结

Accounting 支持按美元客户头寸配置周期费、递延费和起息日存款单利。提交对账单后可同步关账或显式入队。定时执行默认关闭。自然年末按币种结转损益。详见[第三轮验收、任务队列和明细对账](TASKS_POSITION_BOOKING_KEEPING.md#第三轮验收)。

## 构建与测试

需要 JDK 21+ 和 Maven。端到端测试用内嵌 Postgres 同时启动两个服务，按不同记账日跑完存款 → 汇出（交易日）→ 交割 → Storno，在每一步以及事后按每个日期核对 IFRS 和 Local GAAP 两套总账，并验证下钻链路：

```bash
mvn verify
```

## 本地运行

```bash
docker compose up -d
mvn -q install -DskipTests
mvn -pl accounting-service spring-boot:run
mvn -pl gl-service spring-boot:run
```

```bash
curl -s -X POST localhost:8082/bookings -H 'Content-Type: application/json' \
  -d '{"refId":"ORD-2","bizType":"WIRE_OUT","eventStatus":"TEMP_BOOKED","clientAccountId":"ACC_CLIENT_B","amounts":{"PRINCIPAL":2000.00,"FEE":15.00}}'
curl -s localhost:8083/gl/IFRS_BS_PNL
```

## 使用边界

默认仅允许本机回环地址使用演示账套。多法人部署需在两个服务配置相同的 `BOOK_ACCESS`。每个账套下有两套 PKO，使用 USD 本位币。对账、关账、重开和 GL 发布是独立操作。详见[第二轮验收、接口与剩余工作](TASKS_POSITION_BOOKING_KEEPING.md#第二轮验收)。
