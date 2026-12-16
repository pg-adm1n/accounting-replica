# Position Booking 与 Keeping 任务及验收

本轮针对 [D2 头寸与估值](docs/accounting-gl-roadmap.md) 的七类功能，按法人和业务单元隔离账套，每个账套预置两套 PKO，覆盖存款、汇出、托管证券买卖和即期换汇。运行 `mvn verify` 时，每个用例独立创建两个临时数据库。历史评审 R1–R7 对应改动前的版本。

## 已实现与验证

| 任务 | 实现与验收 |
|---|---|
| [x] 事件去重和订单校验 | OrderLedger 按订单加事务锁，首次保存 PKO、分录规则和目标账户。同一事件 8 次并发请求仅入账一次。修改金额返回 409，未知订单冲正和错客户冲正返回 422 |
| [x] 合同及实际余额 | 按账户、资产、PKO 更新。逐资产双口径校验。第二套 PKO 期间已冻结时第一套写入一起回滚 |
| [x] 未结项 | 按订单和金额项计算成交、已交、剩余和逾期状态。100 股交 99 股默认拒绝。显式分批交 60 股后剩 40 股，交完清零 |
| [x] 净额头寸 | 客户现金明细按事件、PKO、头寸和资产汇总，SWEEP 与明细等额反向，客户头寸一次更新。10,000 本金、15 佣金、5 税和 2 外部费用合计 10,022 |
| [x] 总账容器 | PositionKeeper 按容器找户，校验日期和角色。税、外部费用及佣金独立归集。支持已交割费用的目标户更正和整单冲正 |
| [x] 资产数量 | 托管账户必须匹配客户，种子证券支持 8 位数量。按交易日及交割日检查库存，拒绝超卖 |
| [x] 成本批次 | 成交后按实际交割流水算 FIFO 或移动加权平均。10 股成本 100，再买 10 股成本 200，卖 12 股收入 300。FIFO 剩余成本 160、已实现收益 160，移动平均剩余成本 120 |
| [x] 外汇与估值 | 即期两腿、日行情、原币折 USD、证券市值、未实现差额、冻结批量估值和两日变动拆解。缺价整批失败，可补价重跑 |
| [x] 期间与对账 | 期初、借贷发生额、期末、实时余额对流水、银行现金和托管行数量对账。冻结后用快照加后续流水查询，拒绝倒签 |
| [x] 升级兼容 | Accounting 由 V4 或 V6 升至 V12，GL 升至 V8。旧流水可读，未取得成交条款的历史订单列入 legacy_orders_for_review 并禁止续记 |

## 复现分批交割

按 [README](README.md) 启动两个服务后，在空白样本库执行。第二笔只交付 60 股、现金 6,000 并结清三项费用，第三笔交清剩余本金和数量。

```bash
curl -fsS localhost:8082/bookings -H 'Content-Type: application/json' -d '{
  "refId":"S100","bizType":"SEC_BUY","eventStatus":"TEMP_BOOKED","eventId":"S100-trade",
  "clientAccountId":"ACC_CLIENT_C","depotId":"DEP_CLIENT_C","assetId":"US0378331005",
  "amounts":{"PRINCIPAL":10000,"QUANTITY":100,"FEE":15,"TAX":5,"EXTERNAL_FEE":2}}'
curl -fsS localhost:8082/bookings -H 'Content-Type: application/json' -d '{
  "refId":"S100","bizType":"SEC_BUY","eventStatus":"BOOKED","eventId":"S100-1","partial":true,
  "clientAccountId":"ACC_CLIENT_C","depotId":"DEP_CLIENT_C","assetId":"US0378331005",
  "amounts":{"PRINCIPAL":6000,"QUANTITY":60,"FEE":15,"TAX":5,"EXTERNAL_FEE":2}}'
curl -fsS 'localhost:8082/positions/open-items?refId=S100'
curl -fsS localhost:8082/bookings -H 'Content-Type: application/json' -d '{
  "refId":"S100","bizType":"SEC_BUY","eventStatus":"BOOKED","eventId":"S100-2",
  "clientAccountId":"ACC_CLIENT_C","depotId":"DEP_CLIENT_C","assetId":"US0378331005",
  "amounts":{"PRINCIPAL":4000,"QUANTITY":40}}'
curl -fsS 'localhost:8082/positions/open-items?refId=S100&includeClosed=true'
curl -fsS 'localhost:8082/positions/lots?posId=IFRS_PKO/DEP_CLIENT_C/US0378331005'
```

## 调用约定

- `refId` 在账套内唯一。每个事件使用不同的 `eventId`，同一来源内不可复用。默认 `source=REST`、`currency=USD`。可始终省略版本，或首单传 `eventVersion=1` 后逐次递增。省略事件 ID 时按订单和状态去重。重试原请求只返回新增分录，原凭证通过 events 查询。
- `WIRE_OUT`、`SEC_BUY`、`SEC_SELL` 先成交后交割。成交可提供约定交割日 `dueDate`。每次交割都要提供本金，证券还需数量。分批按各项剩余额校验，最终一批必须全部核销。上游提供各批的金额和费用分摊。
- `FX_SPOT` 直接提交 BOOKED。示例为 `"currency":"USD","counterCurrency":"EUR","amounts":{"PRINCIPAL":110,"COUNTER":100}`。客户付出 110 USD，收到 100 EUR。支持 USD、EUR、CHF、JPY。每个非零外币现金余额在查询 GL 或冻结头寸前需有该日美元汇率。
- `POST /bookings/rebook` 默认预览，提交用 `?preview=false`。示例为 `{"refId":"S100","component":"FEE","targetRole":"TAX_PAYABLE","maker":"A","checker":"B","reason":"修正目标户"}`。只允许在佣金收入、代收税、外部应付之间更正内部费用目标，每条原分录最多更正一次。客户扣款和证券成本保持原值。启用认证后的复核流程见下文。

以下接口均在 accounting 服务的 `/positions` 下。日期格式为 YYYY-MM-DD。历史查询以记账日为界。

| 方法与路径 | 参数及结果 |
|---|---|
| GET /books、/events、/net | 账簿目录。events 传 refId 查原始交易号，net 传 refId 和 pko 查客户分项及 SWEEP |
| GET /open-items | 可选 refId、asOf、includeClosed。按订单核销，冲正后的原单排除 |
| GET /batch | pko、可选 asOf。返回头寸、币种汇率、条数和逐资产绝对额控制总数，GL 拒绝未知 PKO 或缺价 |
| GET /lots、/valuation | posId、asOf、method。lots 可省略日期，默认 FIFO，可选 AVERAGE。客户托管数量在流水中为贷方负数，在成本批次中为正数 |
| POST /quotes | 传 `{"asset":"EUR","date":"2026-12-15","price":1.1,"currency":"USD","source":"fixture"}`。证券报价将 asset 改成证券代码。每个资产每日一条，不回填前日价格 |
| GET /revaluation | posId、from、to。期初市值加价格影响、汇率影响和按期末价计量的数量变动等于期末市值 |
| GET /turnover | pko、from、to、可选 posId。分别输出两种口径的借贷发生额和余额 |
| GET /reconciliation | pko。返回实时头寸与全量流水的差异 |
| POST /reconciliation | pko、asOf。传入以银行现金或托管行 posId 为键、借正贷负余额为值的完整对账单，返回差异项 |
| POST /snapshots、GET /snapshots | POST 传 pko、asOf 生成不可变快照并锁定截至当日的期间，重复调用返回原 ID。GET 传 id 查询 |
| POST /valuations、GET /valuations | id 为快照 ID，method 同 lots。POST 对非零实际头寸整批估值并保存，GET 查询已保存结果 |

## 第二轮验收

当前测试入口为 [EndToEndTest](e2e-tests/src/test/java/dev/replica/e2e/EndToEndTest.java)。在 Java 21 和 PostgreSQL 17.12 上运行 `mvn verify`，18 项通过。测试在临时库中执行。

| 任务 | 验收结果 |
|---|---|
| [x] 分账与授权 | 两个法人使用同一订单号和同一客户号分别存入 100 和 250。GL 分别返回 100 和 250。未认证返回 401，跨账套和普通写入员发起冲正返回 403 |
| [x] 分录分层 | primary_template 和 counterpart_rule 分别引用主分录模板及派生分录规则。首次记账时复制路由、规则、系统账户和必填组件，存量单不受新规则影响 |
| [x] 订单版本与更正 | 选择显式版本后从 1 开始顺序递增，重放不占版本。旧单冲回和新单写入同一事务，新单失败时原单保留。重记复核绑定申请人、目标、日期、原因和差异摘要 |
| [x] 头寸状态与快照 | 客户头寸可开立、冻结、解冻、停用和销户。写入检查状态。增量快照由上个有效快照加期间流水生成，并与全量流水独立比对 |
| [x] 按笔收费 | 使用 BUY_USD_1 试算 10,000 美元，按 0.2% 收取并封顶 15。传入费用与规则冲突时拒绝 |
| [x] 对账与关账 | 保存对账单和差异，按最新无差异对账单关账。USD 110 换 EUR 100，期末汇率 1.20 时，FX 清算借方净额 10 转入损益。缺证券价则全部回滚 |
| [x] 重开与报表版本 | 双人重开最近有效期间，镜像冲回清算调整及期间分录。旧快照和已发布 GL 继续可查，重新关账后清算调整不会重复累加 |

### 账套与访问

未设置 `BOOK_ACCESS` 时，服务仅接受来自回环地址的默认账套 `BANK/RETAIL` 请求。该模式用于本机演示，不校验操作员身份，不能重开，不应放在反向代理后对外开放。演示库的两个 PKO 使用 USD 本位币。

多账套运行时，在两个服务进程中配置相同的 `BOOK_ACCESS`，每条记录采用 `法人/业务单元:人员:角色:令牌` 格式，多条记录以英文分号分隔。令牌应独立随机生成，至少 24 字符。不要将令牌写进仓库。请求头使用 `Authorization: Bearer <令牌>` 和 `X-Book-Scope: EAST/PRIVATE`。GL 会转发这两个请求头给 Accounting，须将 ACCOUNTING_URL 指向受信任的服务。原账套使用 public schema，其他配置的账套在两个库中独立迁移。账套内按 PKO 核算。

- READ 可查询。
- WRITE 可查询并向 `POST /bookings` 提交普通交易。
- CONTROL 可执行冲正、重记、改状态、导入行情、关账和发布报表。重开需两个不同的 CONTROL 操作员。认证模式下，重记预览携带原因时记录实际发起人，复核必须由另一人使用同一份申请执行。

### 新增接口

| 请求 | 行为 |
|---|---|
| GET /bookings/fee?schedule=BUY_USD_1&bizType=SEC_BUY&currency=USD&principal=10000&tradeDate=2026-12-10 | 返回计费基数、费率、限额前金额和应收金额。成交请求传 `feeSchedule` 时计算或验证 FEE。交割按已锁定金额核销，不再传计费规则 |
| POST /bookings/replace | 提交 `reversal`、`replacement` 两份完整记账请求及 `reason`。使用不同订单号，两份请求都要有事件 ID。两阶段产品的新单仍需后续交割 |
| POST /positions/open | 传 `pko`、`accountId`、`asset` 和 `reason`。仅对有效容器和适用资产开户 |
| GET /positions/state?posId=POS_IFRS_CLI_A | 查询当前状态、版本号及变更记录 |
| POST /positions/state | 传 `posId`、`version`、`state` 和 `reason`。ACTIVE 可转 FROZEN，FROZEN 可恢复 ACTIVE。客户头寸清零且账户无未结项后可转 INACTIVE，随后可恢复或永久转 CLOSED |
| GET /positions/snapshots/verify?id=1 | 复核有效快照和流水，空数组表示无差异 |

### 关账及重开顺序

1. 提交 `POST /positions/statements`，样本为 `{"pko":"IFRS_PKO","date":"2026-12-10","source":"fixture","balances":{"POS_IFRS_BANK":100}}`。balances 需覆盖该日非零的银行现金和托管行实际持仓。通过 `GET /positions/statements?id=1` 查询差异。修正后提交新批次。
2. 调用 `POST /positions/close?runId=1`，服务再次核对余额、计算清算汇差、生成冻结快照和 FIFO 估值。在同一事务内执行，缺价失败后可补价重试。单独调用 snapshots 只冻结，不会自动关账，已有冻结需先重开。
3. 调用 GL 的 `POST /gl/IFRS_BS_PNL/publications?asOf=2026-12-10`，发布该日已关账、映射完整且平衡的报表。通过 `GET /gl/IFRS_BS_PNL/publications/1` 读取冻结的报表、贡献明细和规则。普通 GL 查询仍使用当前映射。
4. 需要重开时，制单人向 `POST /positions/reopen-requests` 提交 `{"snapshotId":1,"reason":"补录交割"}`。复核人调用 `POST /positions/reopen?requestId=1`。每个 PKO 从最新期间逐期重开，旧快照保留。重新关账需提交新对账单。


## 第三轮验收

新增 Accounting V11、V12 和 GL V8。Java 21、内嵌 PostgreSQL 17.12 下 `mvn verify` 共通过 23 项测试。以下为研发样例，计息、收费、日历及结转政策需要业务签核。

| 测试场景 | 已验证的结果 |
|---|---|
| 起息日与闰年 | 2024-02-26 存入 36,600 美元，2 月 28 日起息。按 10% 年利率和 ACT_ACT，2 月 29 日累计 20，3 月 1 日累计 30。重跑同一批次不增加金额 |
| 月末顺延与递延 | 8 月 31 日为周六，9 月 2 日在样本日历中为假日。9 月 3 日收月费 5、递延费 7，下一次仍在 9 月 30 日计费。10 月 1 日取消后累计 17 |
| 关账失败 | 冻结费用目标账户导致关账失败，整批回滚。解冻并重新入队后仅入账一次 |
| 年结与重开 | 12 月 31 日的 15 美元费用收入结转至留存收益，重开时反向追加，再次关账后仅保留一次扣费 |
| 定时任务 | 两个账套独立执行各自队列。只有一个账套设置 8 美元费用，另一账套的同号账户仍为零。未完成上年结转时跨年关账被拒绝 |
| 明细对账 | 内部 100 对外部 40 加 60 通过。39 加 60 即使期末余额正确也产生差异。期间新入账再冲正导致明细变化时须重交 |

### 按头寸配置收费和存款利息

以下路径在 Accounting 的 `/positions` 下。计划绑定一个 PKO 的一个美元客户现金头寸，需要同时处理两个 PKO 时分别配置。启用认证后写操作需要 CONTROL。用 `POST /plans` 每次提交一个对象。下例为一个月费计划和一个存款计息计划。

```json
{"planId":"monthly-A","posId":"POS_IFRS_CLI_A","kind":"PERIODIC","fee":5,"intervalMonths":1,"starts":"2024-08-31","ends":"2024-11-30"}
```

```json
{"planId":"deposit-A","posId":"POS_IFRS_CLI_A","kind":"INTEREST","starts":"2024-02-26","ends":"2024-03-01","annualRate":0.10,"basis":"ACT_ACT"}
```

- PERIODIC 支持 1、3、12 个月的间隔，按首次日期推算。周末及 `non_business_day` 表中日期顺延至下一工作日。表由账套维护，初始为空。
- DEFERRED 传入固定 fee 和 tradeRef，starts 和 ends 均为约定扣费日，省略 intervalMonths。仅适用于已全额交割且未收取 FEE 的汇出或证券交易。计划日期须晚于交割记账日。已经执行的递延费需先重开对应期间才能冲正原交易。
- INTEREST 按每日实际存款余额计单利，计入首尾两日，透支部分不计息。使用 valueDate，未提供时采用 bookingDate。ACT_360 和 ACT_365 使用固定分母，ACT_ACT 按各自然年 365 或 366 天计算。每次关账汇总后按 HALF_EVEN 舍入到美分，已入账利息不再计息。跨越已结息区间的补记需先重开。
- `GET /plans?posId=POS_IFRS_CLI_A` 查计划。用 `POST /plans/cancel` 提交 `{"planId":"monthly-A","effective":"2024-10-01","reason":"终止服务"}`，生效日及之后停止收费或计息。已冻结期间不能直接修改。
- `GET /period-postings?snapshotId=1` 查本次收费、结息及年结明细。正负号对应来源头寸的借贷变动。零利息记录计算期间，不产生零金额凭证。

### 关账与任务执行

收到对账单后，使用 `POST /close?runId=1` 同步关账，或用 `POST /close-jobs?runId=1` 入队。已开始计划的账套须走关账流程，避免直接冻结跳过计费。关账先核对，再按到期日处理费用、按起息日结息、调整清算汇差，最后生成快照和估值。费用及利息的凭证记账日为关账日。12 月 31 日还会将手续费收入、存款利息支出和汇兑损益按币种转至留存收益。已关账的快照显示结转后余额，结转分录可按快照 ID 回查。

- `GET /close-jobs?runId=1` 查状态、尝试次数和失败信息。`POST /close-jobs/execute?runId=1` 执行排队中的任务。失败后修正原因再入队，成功的任务不会重新扣款。
- 默认不启用定时触发。要按业务时区每日 23 时处理已排队任务，设置 Spring 属性 `accounting.close-cron` 为 `0 0 23 * * *`。调度器逐账套读取队列，不自动创建对账单或批准重开。GL 发布仍需单独调用。
- 重开需独立复核，保留原始凭证和快照，反向追加期间分录及清算调整。重新关账需提交新批次。

### 对账明细和差异工单

`POST /statements` 可追加 lines。每行用 txId 关联银行现金或托管行实际分录，使用外部唯一行号 lineId、头寸 posId、资产 asset、带借贷符号的 movement 和起息日 valueDate。示例中的 25 需换成对应的实际分录号。

```json
{"pko":"IFRS_PKO","date":"2024-03-01","source":"bank","balances":{"POS_IFRS_BANK":100},"lines":[
  {"txId":25,"lineId":"a","posId":"POS_IFRS_BANK","asset":"USD","movement":40,"valueDate":"2024-03-01"},
  {"txId":25,"lineId":"b","posId":"POS_IFRS_BANK","asset":"USD","movement":60,"valueDate":"2024-03-01"}
]}
```

明细覆盖上次有效关账次日至本次截止日，首次从 2000-01-01 开始。省略 lines 仅核对余额，空数组表示声明期间无明细。同一 PKO 和日期一旦提交过明细，后续批次须继续提供。余额差异见 differences，明细差异见 issues。任一项有差异都会阻止该批关账。

通过 `GET /cases?runId=1` 查询账龄、责任人、备注和后续核对通过的批次号。用 `POST /cases/assign` 提交 `{"caseId":1,"owner":"ops","note":"核对托管回单"}`。分派只记录处置，不改变账务。修正后重新交单，关账时再次核对。

## 分支整合

- 证券、期货、期权业务及表外科目见 [README](README.md)。新订单同时保留分录代次和事件键。客户现金流水按币种汇总为 TOTAL，明细在净额头寸及 /positions/net 查询。
- 整单重记 `POST /bookings/{refId}/rebook` 由 CONTROL 操作，按最新配置生成新代次。原事件不重新核销未结项。费用目标户更正仍走独立的双人复核接口。调用方应避免重复提交整单重记。
- 兼容分支历史的 V5/V6 已记录请求。旧规则未保存版本时使用升级时的规则。未经迁移的试验库不可混用。历史证券的托管归属、既往代次成本及业务条件仍需核实。

## 使用边界及后续任务

- [ ] 对接生产身份服务、独立数据库账号、真实主数据和签核的核算政策。当前使用静态令牌和 schema 隔离，数据库连接池共用服务账号。账套间不支持跨法人转账及集团抵销。
- [ ] 补充多币种和分层利率、利息税、月季应计与非自然年会计期间。当前起息日仅用于计息和对账，头寸历史仍按记账日查询。
- [ ] 补齐复杂费率及减免、跨成本币种批次和公司行动。当前买入含费、卖出扣费，成本按估值日汇率折算。自动损益仅处理即期外汇清算净额。未实现自营投资、远期和掉期。
- [ ] 补录历史订单条款和批次成本。缺少原始数据的旧单及相关证券头寸保持写入限制。
- [ ] 对接外部报文自动接收及外部参考号映射。现有明细核对需提供内部 txId，尚无容差策略。GL 发布是单独操作，尚无跨服务发布编排。
- [ ] 验证生产规模、故障恢复及平行跑账。快照生成仍执行全量核验，证券成本仍从历史流水回算。
