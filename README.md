# Accounting & GL Replica

本项目模拟银行核心系统的记账与总账处理。技术栈为 Java 21 + Spring Boot 4.2，两个服务通过同步 REST 通信，各用一个 Postgres 库。订单、支付等上游业务不在范围内，由调用方通过 `POST /bookings` 提交事件状态。
最初的 Python + SQLite 单文件原型保留在 `prototype/`。
领域知识（Gemini / ChatGPT 说法与公开资料核对、可信度标注）见 [docs/accounting-gl-knowledge.md](docs/accounting-gl-knowledge.md)。

**当前定位为记账原型。** IFRS 与 Local GAAP 是演示配置，PKO 与准则的对应关系由项目自行设定。`balanced=true` 仅表示根科目汇总相等且未发现未映射头寸，不能单独证明交割完成或报表可发布。

- [实现评审及 7 个实测反例](docs/accounting-gl-review.md)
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
    gl["gl-service<br/>Balance Engine"] -- "GET /positions?pko=&asOf=" --> acc
    acc --> accdb[("accounting 库")]
    gl --> gldb[("gl 库")]
```

更多图（记账时序、多 PKO 扇出、GL 下钻、数据模型、Position 与 PKO 的关系）见 [docs/architecture.md](docs/architecture.md)。

两个库的最终表结构合并在 [db/schema.sql](db/schema.sql)，只供阅读，不含种子数据。建库仍以各服务 `src/main/resources/db/` 下的 Flyway 迁移为准；迁移改了表结构，要同步改这个文件。

## 关键约束

- **主分录与派生分录**：主分录由系统定义（`primary_rule`，银行不定制）；银行只按 book kind 配置派生分录的目标账户（`booking_rule`），每条主分录自动生成一条方向相反的派生（对冲）分录。IFRS 交易日记入过渡户的那条对冲由系统固定（`primary_rule.counter_role`），保证交割日冲掉的正是交易日记入的过渡户；派生分录不能落到客户账户、客户托管户或净额头寸上。客户现金的主分录先记到净额头寸（`ACC_NET`），再把合计记到客户账户，所以客户账户每个事件只有一行 `TOTAL`。
- **借贷平衡在写入时强制**：分录 delta 一律借正贷负（DR = +，CR = −），每个 (订单, PKO, 事件状态) 批次在 Contractual 和 Actual 两个口径上都必须合计为 0，否则拒绝（422）。参考平台在这种情况下记一笔过账差额，本项目有意简化为拒绝。
- **记账与头寸在同一事务**：多 PKO 扇出和 Storno 要么全部落账，要么全部回滚；所以记账（Book Engine）和头寸维护（Position keeping）不拆成两个服务。
- **按批次去重**。通过 `booking_batch (ref_id, pko_code, event_status, generation)` 主键认领。同键重试会跳过已认领的批次，并与 `booking_event` 记录的请求比对，金额、客户、托管户或证券不同则拒绝（422）。一个订单只能是一种业务类型；交割日（`BOOKED`）的请求必须与交易日（`TEMP_BOOKED`）记录的完全一致，否则过渡户会留下余额，所以拒绝。V5 之前记账的事件没有记录，仍无法识别内容变化。
- **重新记账（rebook）**。规则改了以后，`POST /bookings/{refId}/rebook` 把该订单当前一代分录全部镜像冲销（事件状态 `REBOOKED`），再用当前规则把记录下来的每个事件重新记一遍，作为下一代（`generation + 1`）。只有记录了请求内容的事件能重记；已冲正的订单不能重记。
- **按订单串行**。同一 `refId` 的记账用 advisory lock 串行。已有冲正批次的订单拒绝后续新记账。对未知单号冲正只返回空结果，不会阻止后来入账。
- **拒绝空账和错账**：没有对应规则的金额项目、一行分录都不产生的请求、落到非客户头寸的客户角色、超过 17 位整数的金额、现金超过 2 位小数、数量超过 4 位小数，一律 422。
- **分录不可变**：`booking_tx` 的 UPDATE / DELETE / TRUNCATE 由数据库触发器拒绝；冲正只能追加镜像分录，`storno_of` 唯一约束保证每条分录最多被冲正一次。
- **记账日与历史**：每条分录带 `booking_date`（请求可传 `bookingDate`，默认为业务时区 `BUSINESS_ZONE`（默认 Europe/Zurich）的当天；不能是未来，也不能早于同一 `refId` 已有的记账日）。任意日期的头寸和 GL 都由不可变分录流水回算，不需要日终快照。
- **GL 只读**：gl-service 不存头寸，每次请求通过 accounting 的只读接口取数；科目编码在两套 BALSTRU 之间完全独立。
- **科目方向与汇总**：每个科目自带借 / 贷方向（`cred_deb`），汇总按借正贷负的原始余额进行，展示时各科目按自己的方向取正负，所以费用科目和收入科目可以挂在同一个损益父科目下。
- **ledger container 映射**：银行自己的账户（银行现金、过渡户、两个收入户）按账户映射到叶子科目，优先于按头寸类型的映射；客户账户仍按头寸类型和余额方向映射（存款 / 透支重分类）。
- **表外项目**：托管证券按数量进表外部分（9000 / O000），表外部分单独校验借贷相等，不参与资产 = 负债 + 损益的校验。
- **科目只关闭不删除**：删除科目由触发器拒绝；映射到已关闭科目的头寸会列为未映射，试算平衡不通过。

## 业务类型与事件状态

上游每次状态变化都调一次 `POST /bookings`：`TEMP_BOOKED` = 交易日（已成交未交割），`BOOKED` = 交割日，`REVERSED` = 冲正。

| bizType | TEMP_BOOKED（交易日） | BOOKED（交割日） |
|---|---|---|
| `DEPOSIT` | — | IFRS + Local GAAP |
| `WIRE_OUT` | 仅 IFRS（经过渡户） | IFRS 冲过渡户 + Local GAAP 一步记账 |
| `SEC_BUY` / `SEC_SELL` | 仅 IFRS：现金挂过渡户，证券按数量记合同口径 | IFRS 冲过渡户、现金与证券落实际口径；Local GAAP 一步记账 |
| `FUT_BUY` / `FUT_SELL`、`VAR_MARGIN_IN` / `VAR_MARGIN_OUT` | — | IFRS + Local GAAP，两个口径一次记账 |
| `OPT_BUY` / `OPT_SELL`、`OPT_EXERCISE`、`OPT_EXPIRE` | — | IFRS + Local GAAP，两个口径一次记账 |

手续费的目标账户按业务区分：汇出手续费记 `ACC_FEE_INC`（支付手续费收入），证券佣金记 `ACC_FEE_SEC`（证券佣金收入）。

**客户买入证券（`SEC_BUY`）**：金额项 `PRINCIPAL`（现金）、可选 `FEE`、`QUANTITY`（证券数量），另需 `depotId`（客户托管账户）和 `assetId`（证券代码，如 ISIN）。证券头寸在第一次记账时按（托管账户, 证券, PKO）自动开立，客户托管头寸为贷方（银行代客户持有），银行在托管行的头寸为借方。客户证券是托管资产，**不进银行资产负债表**，在 GL 里按数量列在表外部分；也可以在 `GET /positions` 中按数量查看。借贷平衡按资产分别校验：美元合计为 0，每只证券的数量合计为 0。`PRINCIPAL` 和 `QUANTITY` 必填（`required_book_kind`）；同一订单的交割必须落在交易日用过的同一客户账户、托管账户和证券上。

**标的类型**：证券主数据表 `security` 记录代码、类型（`EQUITY` / `BOND` / `FUND` / `FUTURE` / `OPTION`），衍生品另有合约乘数和到期日。`biz_type_instrument` 规定每个业务类型能交易哪些类型，这些业务类型的请求必须带主数据里有的 `assetId`。所有金额（成交金额、应计利息、变动保证金、权利金、行权结算款）都由上游算好传入，accounting 不看价格和乘数。现金最多 2 位小数，`QUANTITY` 最多 4 位（基金份额）；债券的 `QUANTITY` 是面值。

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
| accounting | `POST /bookings` | 提交事件状态记账；`REVERSED` 触发 Storno |
| accounting | `POST /bookings/{refId}/rebook?bookingDate=` | 冲销当前一代分录，用当前规则重新记账 |
| accounting | `GET /positions?pko=&asOf=` | 实时头寸，或回算到某日日终的头寸 |
| accounting | `GET /bookings?refId=` / `?posId=&asOf=` | 某订单在所有 PKO 的分录，或某头寸的分录 |
| gl | `GET /gl/{balstruId}?asOf=` | 科目树、试算平衡，可按日期查历史 |
| gl | `GET /gl/{balstruId}/accounts/{balaccId}?asOf=` | 下钻：该科目由哪些头寸、经哪条规则（借方/贷方）构成；父科目汇总其下所有叶子 |

下钻链路：GL 科目 → `contributions[].posId` → `GET /bookings?posId=` → 分录的 `refId` → `GET /bookings?refId=`。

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

## 尚未覆盖

已知限制：借贷不平时直接拒绝，不像参考平台那样记过账差额；净额头寸是每个 PKO 一行，所有记账都会更新它，并发高时会成为热点行；表外证券按数量相加，不同证券的数量加在一起只表示件数，没有估值；rebook 只能重记 V5 迁移之后记录了请求内容的事件；重放会与记录下来的请求比对，内容不同则拒绝，但 V5 之前记账的事件没有记录，仍只按 (订单, PKO, 事件状态) 判断；rebook 本身不幂等，客户端超时重试会再产生一代分录，且重记的所有事件都落在同一个记账日；表外校验把不同证券的数量加在一起，只在数据被破坏时才会掩盖问题；ledger container 规则只在余额方向匹配时生效，不匹配时回落到按头寸类型的规则；V5 和 gl V3 迁移会覆盖数据库里已有的自定义记账规则和按头寸类型的 GL 映射，只适合本项目的种子配置；对从未记账的订单发 `REVERSED` 不会关闭订单；accounting 不校验事件顺序（如 WIRE_OUT 未经 TEMP_BOOKED 直接 BOOKED），这由上游订单流程保证；记账日可以倒签（不早于 2000-01-01），没有期间锁定（Closing 不在范围内），所以倒签会改变已查询过的历史余额；`GET /bookings?posId=` 没有分页；没有托管账户主数据，托管账户是否属于该客户不校验；卖出不校验持仓，客户托管头寸可以被卖成空头（期货本来就可以做空，现货和期权的持仓检查由上游负责）；期权只支持多头，卖出开仓（写期权）需要保证金，未实现；期货初始保证金未实现，只有每日变动保证金；accounting 不用合约乘数和到期日做任何校验，到期后仍可记账；客户的期货、期权合约和托管证券一起映射到 GL 的客户托管科目（9020 / O200），没有单独科目；接口返回的现金金额现在带 4 位小数（如 `100.0000`），GL 报表仍显示 2 位，所以 gl V4 要和 accounting V6 一起或先于它部署（旧版 GL 遇到 4 位小数的数量会报错）；`SEC_SELL` 交易日到交割日之间过渡户是借方余额（应收市场），IFRS GL 仍把它显示在负债科目 2020 下，为负数；e2e 的内嵌 Postgres 只带了 darwin-arm64 和 linux-amd64 二进制。


规则配置服务（规则目前由 Flyway 种子数据提供）、多币种与 FX 重估、证券批次核算、日终切日与倒签、Cost/Fee 引擎、前端工作台。
