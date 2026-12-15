# Avaloq Accounting & GL 实现评审

评审基线为 2026-12-15 的 `feat/spring-microservices`，提交 `f87e59e`。范围包括 Java 两服务、公共接口、Flyway 脚本及 HTTP 端到端测试。Python 原型仅作历史参考。后续工作见[实施路线图](avaloq-accounting-gl-roadmap.md)。

**结论：保留当前记账事务和头寸模型，暂缓用它生成正式账表。** 现有实现能演示三类业务、两套记账规则、按日回算和科目下钻。即使借贷相等，系统仍可能把未完成交割视为完成，或把取错账簿的空报表标成平衡。优先修复事件、冲正和报表完整性，再增加产品。

## 1. 公开证据能支持到哪一步

| 资料与证据等级 | 这次核对到的内容 | 对本项目的影响 |
|---|---|---|
| [Avaloq Core Platform 产品手册，第 4–5 页](https://marketplace.oracle.com/media/154670772/other/avaloq-core-brochure-ACP.pdf#page=5) · 官方 | 统一模型展示业务伙伴、容器、头寸和资产，支持多实体、可配置工作流、实时记账与余额处理、关账前临时交易 | 可以沿用事件驱动记账和头寸归集。手册未将临时交易等同于未交割，也未规定 REST 拆分 |
| [Avaloq Academy 课程目录](https://www.avaloq.com/_Resources/Persistent/1/5/a/e/15aefb6fb38d9e203f9332e1d936c82c4a243976/Learning-with-Avaloq-Academy.pdf) · 官方 | 定制课程列出 Cost、Book、Balance，Technical Operations 涵盖后台作业、日终处理与监控 | 费用计算、关账编排和运行监控都要排期。未取得真实作业依赖图 |
| [Avaloq 财资、风险与合规](https://www.avaloq.com/platforms/core-platform/treasury-risk-and-compliance)及[对账岗位职责](https://www.avaloq.com/careers/job-openings/banking-specialist-reconciliations-pune-744000156462329) · 官方 | 报送支持内置能力和外部集成，运营范围涉及同业现金、证券及衍生品头寸对账 | 规划可追溯的报送数据和外部对账接口。岗位描述仅说明运营需求 |
| [Frankfurter Bankgesellschaft 选型报道](https://www.cio.de/article/3664637/anbieterwechsel-avaloq-statt-tata.html) · 历史客户案例 | 客户提到多准则能力 | 支持把多准则列为目标，无法据此确定底层实现 |
| [ACP 学习卡第 3 页](https://card2brain.ch/box/avaloq_acp_?max=40&offset=80)及[ACCP 学习卡](https://card2brain.ch/box/20201126_avaloq_qa) · 非官方 | 前者明确提及不同 PKO 可用不同记账逻辑支持 Multi-GAAP，也涉及 lot 和 pillar。后者描述头寸记账及 ledger container 到叶子科目的映射 | 这次找到此前笔记缺少的第三方佐证。可以试验按 PKO 分派策略和中间归集维度。一对一基数、表结构和刷新时序仍待验证 |

**口径边界。** [IFRS 9 概览](https://www.ifrs.org/issued-standards/list-of-standards/ifrs-9-financial-instruments/)涵盖确认、分类、计量及减值等要求。[澳大利亚 AASB 9 附录 B3.1.3–B3.1.6](https://standards.aasb.gov.au/node/3993)举出常规金融资产买卖采用交易日或结算日会计并按分类一致应用的规则。由此不能推出所有 IFRS 业务都在交易日确认，也不能将该规则直接套到汇出或客户代管业务。外币初始折算及期末货币性项目应另行评估，参见 [IAS 21 第 21–23 段](https://www.ifrs.org/content/dam/ifrs/publications/pdf-standards/english/2024/issued/part-a/ias-21-the-effects-of-changes-in-foreign-exchange-rates.pdf?bypass=on#page=9)。种子里的 `IFRS_PKO` 和 `LOCAL_GAAP_PKO` 是演示策略，当前没有指定当地司法辖区和生效版本。

本次未能直接打开 [PKP 课程页](https://avaloq.academy/en/position-and-bookkeeping-pkp/k!110496/)。公开资料不足以验证某版 Avaloq 的字段、状态枚举、PKO 数量、冲正规则、Pillar 算法或任务编号。要判断与目标实例是否等价，需要同版本配置和授权的脱敏输入、分录、头寸、日结及报表样本。

### 教材复核后的实现差距

以下根据 ACPC Student Book 2022-02 版补充设计审查，原有实测结果仍对应 `f87e59e`。章节依据见[领域知识文档](avaloq-accounting-gl-knowledge.md)。

| 核对项 | 当前实现与风险 | 对应验收 |
|---|---|---|
| 按笔费用与交易入账，第 4–9、21–28 页 | 单一 FEE 和通用分录规则缺少按费种寻户、主分录边界及客户明细汇总 | M1 明确主分录模板，M2 逐项试算并校验净额头寸归零，M5 验证递延和周期收费 |
| 头寸归集，第 29–38 页 | 相同头寸类型可能对应不同内部账户。只看类型与方向会掩盖错户 | M2 建立总账容器，M3 交换两项费用的目标户，验证独立核对能发现错列 |
| 重记，第 37 页 | 整单冲正后关闭原单，无法直接表达保留交易并更正目标户 | M3 展示重记差异，M4 审批并追加关联更正，原冻结版本仍可查询 |
| 接口与权限，第 76–81、117–119 页 | 需保留原始消息和交易的关联，区分读取、冲正、重记与发布权限 | M1 从消息追到凭证，M4 验证超时补发和无权重开 |

后续提交 `c446c98` 增加了 [Accounting PKO 主数据及外键](../accounting-service/src/main/resources/db/accounting/V4__pko_master.sql)。它约束记账库内的引用。GL 库仍需验证跨库账簿及输入完整性，保留 R7 回归项。

## 2. 实测结果

原仓库用 JDK 21、Maven 和内嵌 PostgreSQL 14.25（macOS x86_64）运行 `mvn verify`，**4 项通过，0 失败，0 跳过**。[现有测试](../e2e-tests/src/test/java/dev/replica/e2e/EndToEndTest.java)覆盖存款及汇出全流程、证券买入、部分拒绝路径和流水不可修改。关闭服务时 Tomcat 记录了两次 `AsynchronousCloseException`，发生在优雅停机阶段，未导致断言失败。未做 PostgreSQL 17 认证、负载或灾备演练。

另在同一提交的临时副本中复用测试启动器，用独立空库运行以下探测。业务代码与原始迁移不变。以下为观测到的行为，未把错误行为固化为仓库的通过条件。P0 表示应在扩大业务范围前修复，P1 表示正式关账前必须达标。

| 编号 | 操作 | 观测结果 | 修复后应满足 |
|---|---|---|---|
| R1 · P0 | A 存 100，单号 D。相同单号及状态改为 90 重发 | 返回空的 `postedTxIdsByPko`，与合法重试相同 | 同键异载荷报冲突，同载荷重试可查询原结果 |
| R2 · P0 | A 汇出 W，先挂账 100，后交割 90 | 交割成功。2020 显示 10，客户合同余额 0、实际余额 −10，`balanced=true` | 当前全额模式拒绝差异，原挂账保持待交割。分批模式另记剩余 10，允许继续交割 |
| R3 · P0 | 冲回 W 后，另起 O 直接交割汇出 100 | 成功。2010 显示 100，2020 显示 −100，汇总为 0 且平衡 | 当前两阶段规则拒绝缺少前序的交割 |
| R4 · P0 | 冲回 O。对 A 的存款 D，用客户 B、类型 WIRE_OUT 提交冲正 | 两套 PKO 共追加 4 条镜像分录 | 以原交易定位，核对主体、业务和授权，冲突请求不得写账 |
| R5 · P0 | 对不存在的 N 先冲正，再用 N 存款 100 | 冲正返回空结果，随后存款成功 | 区分未知原单、待匹配撤销、已冲正重试，禁止静默丢失撤销意图 |
| R6 · P0 | C 买入 S，成交 100 股，交割 99 股，本金均为 10,000 | 客户证券合同数 −100、实际数 −99，现金 GL 仍平衡 | 全额交割须逐项匹配证券数量。托管对账独立于现金 GL |
| R7 · P0 | 仅在临时 GL 库把 IFRS 结构的 PKO 改为不存在的 `TYPO` | 已有交易的报表变成全零，未映射列表为空且 `balanced=true` | 校验账簿存在性和输入完整性。有效空账可出零报表，未知账簿必须报错 |

### 最小复现与对照

在新建的演示库运行服务，依次执行下列请求即可独立复现 R2。最后一次请求只应在全额模式下交割 100。用 90 观察当前行为。重复实验使用全新库或重置测试夹具，避免同键重试干扰。

```bash
curl -sS localhost:8082/bookings -H 'Content-Type: application/json' \
  -d '{"refId":"D","bizType":"DEPOSIT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A","amounts":{"PRINCIPAL":100}}'
curl -sS localhost:8082/bookings -H 'Content-Type: application/json' \
  -d '{"refId":"W","bizType":"WIRE_OUT","eventStatus":"TEMP_BOOKED","clientAccountId":"ACC_CLIENT_A","amounts":{"PRINCIPAL":100}}'
curl -sS localhost:8082/bookings -H 'Content-Type: application/json' \
  -d '{"refId":"W","bizType":"WIRE_OUT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A","amounts":{"PRINCIPAL":90}}'
curl -sS 'localhost:8082/positions?pko=IFRS_PKO'
curl -sS localhost:8083/gl/IFRS_BS_PNL
```

按借正贷负计算，合同口径先贷记过渡户 100，交割只借记 90，残留 −10。银行现金还有 10，所以资产和负债仍相等。由于同一 PKO 的 `BOOKED` 已被认领，再发剩余 10 也会被跳过。最后一点由唯一键和代码推导。必须按订单逐笔核销，正负差异可能在汇总时相互抵消。

## 3. 源码定位及处理建议

### 建议保留

- [BookEngine 第 66–80、177–216 行](../accounting-service/src/main/java/dev/replica/accounting/BookEngine.java#L66)在同一事务内处理多个 PKO、写流水并更新头寸。按资产分别校验合同和实际净额，避免用金额抵证券数量。保留订单串行和按头寸排序更新。
- [Accounting V1](../accounting-service/src/main/resources/db/accounting/V1__schema.sql)用复合外键限制跨 PKO 误挂，触发器保护流水，唯一索引防止同一行重复冲正。后续调整也走追加分录。
- [BalanceEngine 第 69–161 行](../gl-service/src/main/java/dev/replica/gl/BalanceEngine.java#L69)支持正负重分类、树形汇总和贡献明细。保留科目与记账规则分离、GL 只读消费头寸的边界。

### 需改进

| 优先级与来源 | 根因或限制 | 行动 |
|---|---|---|
| P0 · R1–R3、R6 | [BookEngine 第 83–143、170–175、281–293 行](../accounting-service/src/main/java/dev/replica/accounting/BookEngine.java#L83)先按状态认领，冲突直接跳过。已有订单只比对相同头寸类型的账户和资产。批次不保留业务类型、原事件内容及成交条款 | 持久化事件、交易和未结义务，按事件去重并按订单校验生命周期，固定原成交规则版本 |
| P0 · R4、R5 | [BookEngine 第 77、147–168 行](../accounting-service/src/main/java/dev/replica/accounting/BookEngine.java#L147)冲正仅传入单号与日期。查不到可冲行时无法区分原单未知和已冲销 | 明确撤销合同、原单状态、发起人、原因和权限，冲正与更正单关联 |
| P0 · R7 | [AccountingController 第 48–70 行](../accounting-service/src/main/java/dev/replica/accounting/AccountingController.java#L48)无账簿存在性检查。[GL 第 85 行](../gl-service/src/main/java/dev/replica/gl/BalanceEngine.java#L85)只比较根汇总与未映射列表 | 输入附带账簿、批次截止点、记录数及控制总额。分开显示算术平衡、数据完整性、对账状态与发布许可 |
| P0 · 静态检查 | [GL V1](../gl-service/src/main/resources/db/gl/V1__schema.sql)仅保证目标存在。规则允许重叠，代码取首条。指向 OWNER 的贡献不会计入叶子，循环父子关系缺少检测 | 发布前验证叶子、树无环、父子类别兼容、方向互斥与覆盖率，运行时发现异常中止出表 |
| P0 · 接入前 | [接口](../accounting-service/src/main/java/dev/replica/accounting/AccountingController.java)和[证券寻户](../accounting-service/src/main/java/dev/replica/accounting/BookEngine.java#L244)没有应用层主体授权、托管归属或证券有效期校验。外部网关不在仓库内 | 对写入、冲正、读取和导出分权，增加客户、账户、托管和证券主数据。仅使用隔离样本演示 |
| P1 · 历史 | 历史查询按记账日汇总后套当前头寸属性、科目与映射。事后倒签或改映射会改变旧报表。下钻再次取数也可能跨批次 | 分离业务生效日与系统记录时间。报表、下钻和导出共用不可变版本与数据截止点 |
| P1 · 核算 | [Accounting V3](../accounting-service/src/main/resources/db/accounting/V3__securities_custody.sql)限定 USD，金额与数量共用两位精度。[GL 种子](../gl-service/src/main/resources/db/gl/V2__seed.sql)只有资产、负债和损益，所有证券数量被跳过 | 分离现金、数量、成本及本位币估值。托管数量单独对账，自营证券另建计量和 GL 映射。补权益、期间发生额和损益结转 |
| P1 · 运行 | 报表与下钻均同步读取全部头寸，逐叶扫描贡献。单笔校验不保证累计余额不会溢出。未验证并发、故障或关账恢复 | 增加同单并发、热点户、边界金额、跨 PKO 回滚及恢复测试，实测后决定快照、索引及增量汇总策略 |

本次没有修改运行逻辑。现有测试证明了示例配置下若干路径的结果，尚无目标银行或 Avaloq 对照账可用于确认产品等价性。
