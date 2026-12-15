# Avaloq Core Platform：Accounting & GL 知识整理

为本复刻项目整理的领域参考：汇总 Gemini、ChatGPT 两段对话里的说法，并逐条对照公开资料，标明可信度。
整理日期：2026-12-14。

> 2026-12-15 复核更新见[实现评审第 1 节](avaloq-accounting-gl-review.md)。下文保留初次调研记录。现已核对产品手册、Academy 课程目录和部分学习卡。多 PKO 支持多准则已有第三方佐证，固定一一对应关系仍未证实。日终处理已见于官方课程目录，具体任务链仍待核对。实施计划见[路线图](avaloq-accounting-gl-roadmap.md)。

## 可信度标签

| 标签 | 含义 |
|---|---|
| 已证实（一手来源） | Avaloq 官方页面或资料直接支持 |
| 有佐证（第三方） | 招聘广告、咨询公司页面、学习卡片支持；学习卡片是第三方备考笔记，可信度中等 |
| 未证实（仅 LLM 转述） | 只有 Gemini / ChatGPT 这么说，没找到可打开的公开出处 |
| 存在冲突 | 来源之间说法矛盾 |
| † | 依据只是搜索结果摘要（页面抓取失败或 PDF 无法解析），需人工打开原页复核 |

教材核对采用项目方提供的 ACPC Student Book 2022-02 版，以下标为 S13。页码指该版教材。未随文分发教材、截图或原厂脚本。目标版本的数据字典、表结构与运行行为仍需实例验证。

## 教材核对与设计影响

| S13 页码 | 教材支持的结论 | 项目安排 |
|---|---|---|
| 4–9、15–16、21 | Cost Engine 在订单确认前按笔计算费用。Fee Engine 负责周期收费和递延收费 | M2 先试算、确认和锁定费种。M5 再实现周期与递延收费 |
| 16、23–28 | 主分录由系统定义，对手分录可按费种配置。净额头寸汇集明细。教材讨论差额分录，也给出缺目标账户导致报错的例子 | 主分录由产品模板控制。客户对账单列合计、交易通知列明细。首期继续拒绝不平账及配置缺失 |
| 29–38 | 账务写入头寸。总账容器与叶子科目有独立映射，可为同一业务单元设置多套科目结构。已使用的科目需要停用。第 37 页演示重新记账 | M2 建模容器，M3 归集并预览重记，M4 审批执行。重记的底层实现仍待验证 |
| 76–81、117–119 | 消息适配、解析、业务处理和格式化分工明确。权限可覆盖对象、单据及操作 | M1 保留报文到凭证的关联，分别控制查询、冲正、发布与重开权限 |

下文保留早期公开来源的核对历史。遇到资料等级变化时，以本节和术语表中的教材核对结果为准。

---

## 1. 总体架构

原假设的链路是 Order/DOC → Cost Engine → Book Engine → Positions (Multi-PKO) → Balance Engine → GL。下面逐段标注能找到的依据。

```
业务订单 / 工作流（DOC 层；数据修改走 mem_doc 层）                    [有佐证 S6,S7]
   │  workflow status 对应 event status，event status 变化触发 Book Engine   [有佐证† S9]
   ▼
Cost Engine：加载费用规则 → 评估 COST_RULE → 校验，然后才记账            [有佐证 S6]
   ▼
Book Engine：记账只落到 Position，不直接记到 balance account               [有佐证 S7]
   │  订单在 closing 之前以临时交易（temporary）形式记账                     [已证实† S2]
   ▼
Positions：一个 position 属于一个 container，代表一种 asset 的数量           [有佐证† S9]
   │  PKO（Position keeping occurrence）是头寸维护的一个维度                   [已证实† S1]
   │  "每个 PKO 对应一套会计准则"的用法                                       [未证实]
   ▼
Position Pillar（必要时加 Collateral Pillar）                               [有佐证 S6]
   ▼
Balance Engine：BALSTRU_RULE_LD 把 ledger container 连到叶子 BALACC；
   │  balancing 按需执行                                                    [有佐证 S7, S9†]
   ▼
Balance Pillar：显示余额要靠它 → 资产负债表（Task 214 Balance Sheet）        [有佐证 S6, S9†]
```

要点：

- 官方产品资料（Avaloq 发布在 Oracle Marketplace 上的 ACP 宣传册）提到 "integrated and real-time booking and balance engine"。所以 Book Engine、Balance Engine 是官方用语。[S2†/S3†]
- 在 Balance Engine 之外还有一个独立 GL 组件，这一点没有依据。学习卡片说 chart of accounts 就是 balance structure 这个对象 [S7]。所以 Avaloq 的"总账"更接近 BALSTRU + BALACC 这棵科目树，而不是一个独立引擎。
- 卡片对 booking 和 balancing 的区分 [S9†]：
  - booking 实时执行，改变 position，落在 money account 和 interim account 上；
  - balancing 按需执行，只是"显示" position，落在 balance account 上。
  - 这在思路上支持"读写分离"。但 Pillar 是预先计算的（见 3.6），所以"全部在读取时动态计算"这个说法过强。

---

## 2. 术语表

| 术语 | 中文 | 含义（尽量转述） | 可信度 | 来源 |
|---|---|---|---|---|
| Book Engine | 记账引擎 | 处理所有涉及资金变动的订单（booking order），按规则为每笔订单生成分录和对手分录；记账对象是 position，不是 balance account | 已证实 | S13, S2†, S7 |
| Booking rule / BE_BOOK_RULE | 记账规则 | 银行实施时需要参数化的对象 | 有佐证 | S4 |
| Position rule / BE_POS_RULE | 头寸规则 | 招聘广告列出的参数化对象；具体语义（寻户、开户还是校验）公开资料没说 | 名称有佐证，语义未证实 | S4 |
| Event Status | 事件状态 | workflow status 对应的 event status，它的变化触发 Book Engine | 有佐证† | S9† |
| Event Status 取值（TEMP_BOOKED / BOOKED / Reversed） | — | Gemini 给出的取值 | 未证实 | — |
| Temporary booking | 临时记账 | 订单在 closing 前作为临时交易记账，便于审计 | 已证实† | S2† |
| Transaction-based / Value-date-based booking | 交易制 / 起息日制记账 | 两种记账方式；起息日制下可以做重估 | 有佐证† | S9† |
| Book Kind / CODE_BOOK_KIND | 记账类别 | 区分成交金额、税、佣金等金额成分；Cost Engine 按 book kind 算费用，派生分录的规则也按 book kind 匹配。CODE_BOOK_KIND 是一张码表，不是业务对象 | 已证实 | S13 |
| Account Determination | 寻户 | 按抽象角色解析目标 position | 未证实 | — |
| Counter booking | 对手方分录 | 派生分录的别称之一，见下一行 | 已证实 | S13 |
| Primary / Secondary booking | 主分录 / 派生分录 | 主分录由 Avaloq 按订单类型预先定义，银行不能定制；派生分录（也叫 rule-based、derived、counter booking）从主分录派生，例如把客户承担的各项费用转入银行的收入户或过渡户，由银行在 BE_BOOK_RULE_LD 里按 book kind 配置 | 已证实 | S13 |
| Posting difference | 过账差额 | 同一事件下的全部分录（event packets）必须借贷相等；不平时 Book Engine 会生成一笔差额分录，通常转入专门的差额账户待查，而不是拒绝订单 | 已证实 | S13 |
| Net position | 净额头寸 | 主分录先记到一个合计为零的净额头寸，再把总额记到客户资金户；客户对账单只显示总额，费用明细另发通知单 | 已证实 | S13 |
| Nostro / Vostro | 往账 / 来账 | 从银行视角看，nostro 是银行自己的账户（在本行或他行），vostro 是客户或他行在本行开的账户 | 已证实 | S13 |
| Position | 头寸 | 属于一个 container，代表一种 asset 的数量 | 有佐证† | S9† |
| Container | 容器 | position 的归属对象（例如账户） | 有佐证† | S9† |
| Money account / Interim account | 资金户 / 过渡户 | booking 落在这两类账户上 | 有佐证† | S9† |
| Ledger Container | 总账容器 | 叶子科目和其他 balance account 上都不能直接记账，只能记到 position，所以每个叶子科目挂一个 ledger container（通常与科目同名），作为派生分录的目标账户。它和科目一起用 BALACC_LD 创建，再用 BALSTRU_RULE_LD 映射到科目 | 已证实 | S13, S7, S9† |
| Rebook | 重新记账 | 目标规则变化后可重新处理原单 | 教材已核对 | S13 第 37 页 |
| PKO | Position keeping occurrence | Academy 课程大纲把它列在 Book keeping 主题下；ACP 模拟题把 PKO 称为 booking dimensions | 全称已证实†，另有第三方佐证（已打开）；Gemini 说的 "Object" 错误，Gemini 复核时已认错 | S1†, S10 |
| Multi-PKO | 多 PKO | 不同 PKO 可用于多准则。固定一一对应关系及 Tax PKO 未经证实 | 第三方佐证 | [评审第 1 节](avaloq-accounting-gl-review.md) |
| Position keeping（PKP） | 头寸管理 | 官方课程名为 "Position- and Bookkeeping (PKP)"，头寸管理和记账在同一门课里 | 已证实† | S1† |
| Position Engine | 头寸引擎 | 没有任何出处用这个名字；ChatGPT 说没找到，Gemini 复核时也判为"找不到出处"。名字最早出现在用户原型代码 `accounting_core_v3.py` 的类名里，Gemini 沿用并写进了术语表 | 未证实（本项目的抽象，代码和文档已改称 Position keeping） | — |
| Pillar | 预计算数据层 | Academy 课程提到 pillar、pillar 的计算，以及 offline / online 状态 | 存在已证实† | S1† |
| Position Pillar | 头寸 pillar | 计算 Balance Pillar 需要它 | 有佐证 | S6 |
| Collateral Pillar | 抵押品 pillar | 某些情况下计算 Balance Pillar 也需要它 | 有佐证 | S6, S9† |
| Balance Pillar | 余额 pillar | 显示余额需要它；由 Position Pillar（必要时加 Collateral Pillar）算出 | 有佐证 | S6 |
| Balance Engine | 余额引擎 | 按 balancing 规则决定哪些 position 以什么方式汇总、呈现在资产负债表上；用 BALACC_LD 建科目和 ledger container，用 BALSTRU_RULE_LD 建映射 | 已证实 | S13, S2†, S6 |
| Balancing | 平衡 / 归集 | 按需执行，借助 balance account 对 position 做汇总和估值 | 有佐证† | S9† |
| Balance Structure（BALSTRU） | 余额结构 / 科目表 | chart of accounts 就是这个对象；可以同时包含表内项目、表外项目和损益表 | 已证实（对象类型号 12 仍是有佐证†） | S13, S7；类型号见 S9† |
| Balance Account（BALACC） | 余额科目 | balance structure 里的一个节点；最底层叫 leaf，没有子节点，其余叫 owner。装载时用借 / 贷标志表示余额方向：资产和费用为借，负债和收入为贷 | 已证实（对象类型号 13 仍是有佐证†） | S13, S9† |
| Business Unit | 业务单元 | 一个 BU 可以有多个 balance structure | 已证实 | S13, S7 |
| General Ledger | 总账 | 即 balance structure 科目树，不是独立组件 | 部分有佐证 | S7 |
| Storno | 冲正 | ACP 模拟题里有工作流状态 "Reversed/Storno"；"禁止改删、只追加镜像分录"的机制没有出处 | 名称有佐证（已打开）；机制未证实 | S10 |
| Reclassification（按余额正负） | 重分类 | 例如存款透支后转到资产侧 | 未证实 | — |
| Cost Engine | 费用引擎 | 按 book kind 计算订单产生的各项费用，规则装载在 COST_RULE_LD；在 Book Engine 之前执行 | 已证实 | S13, S6 |
| Fee Engine | 周期收费 | 处理按周期收取的费用和按交易计算的递延费用 | 教材已核对 | S13 第 4 页 |
| Lot accounting | 批次核算 | FIFO、加权平均等。Avaloq 官网一则美国税务岗位招聘要求 "tax-lot accounting" 知识；Gemini 另引 card2brain 卡片（未能打开） | 弱佐证：只说明业务上需要，不说明产品如何实现 | S12 |
| Contractual vs Actual position | 合同头寸 / 实际头寸 | 交易日口径和交割日口径 | 未证实（有佐证的是另一组相关概念：交易制 / 起息日制记账） | — |
| Closing / EOD / EOP / Job Net | 结账 / 日终 / 期末 / 作业网 | ChatGPT 说出自 Academy 的 Technical Operations 课程，未核实 | 未证实（closing 一词本身见 S2†） | S2† |
| OBJ / DOC / mem_doc | 对象层 / 单据层 / 内存单据层 | 对象在 obj（kernel）层；修改数据走 mem_doc 层，例如修改 BP 用 mem_doc_bp | 有佐证 | S6, S7 |
| DDIC | 数据字典 | 卡片举例：mem_doc_bp、doc_bp、obj_bp、dtm_doc_stex | 有佐证 | S6 |
| ATRX | — | Academy 大纲在 Book keeping 下列出 "ATRX generation"、"ATRX subscriber"，含义不明 | 存在已证实†，含义未证实 | S1† |
| Task / Task Engine | 任务 / 任务引擎 | 报表和批处理按任务 ID 在 Task Engine 中启动 | 有佐证 | S6 |

---

## 3. 各组件详述

### 3.1 Book Engine

- **能确认的**：
  - Book Engine 是官方用语，和 balance engine 集成、实时运行 [S2†, S13]。
  - 每笔涉及资金变动的订单都由 Book Engine 处理，它为订单生成分录和对手分录 [S13]。
  - 记账只落到 position，不直接落到 balance account [S7, S13]。
  - 同一事件的全部分录必须借贷相等；不平时生成过账差额分录，转入差额账户待查，不拒绝订单 [S13]。
  - 主分录由 Avaloq 预定义、不可定制；派生分录在 BE_BOOK_RULE_LD 里按 book kind 配置，主要的匹配条件是 book kind，主要的结果是目标账户 [S13]。
  - book kind 的取值来自码表 CODE_BOOK_KIND；Cost Engine 先按 book kind 算出费用，Book Engine 再为这些费用生成派生分录 [S13]。
  - 主分录先记到合计为零的净额头寸，再把总额记到客户资金户 [S13]。
  - 规则改了以后，已执行的订单可以重新记账（rebook），按新规则重新生成分录 [S13]。
  - event status 变化会触发 Book Engine [S9†]。
  - BE_BOOK_RULE、BE_POS_RULE 是实施时需要参数化的对象 [S4]。
  - 有交易制和起息日制两种记账方式 [S9†]。
- **未证实**：
  - 寻户（Account Determination）的机制；
  - 幂等校验；
  - BE_POS_RULE 的语义和 BE_POS_RULE_LD 这个名称。
- **复刻含义**：
  - "Book Engine 只认 position、不认科目号"和 S7、S13 一致，可以保留。
  - 本项目的 book_kind（PRINCIPAL / FEE / QUANTITY）对应 Avaloq 的 book kind 概念，但取值是自行设计。
  - 本项目借贷不平时直接拒绝（422），Avaloq 是生成过账差额；这是有意的简化，见第 8 节。

### 3.2 Position keeping

- **能确认的**：
  - 官方把头寸管理和记账放在同一门课 "Position- and Bookkeeping (PKP)" 里 [S1†]。
  - position = container 与 asset 组合下的数量 [S9†]。
  - booking 改变 position，balancing 只是"显示" position [S9†]。
- **未证实**：
  - 存在独立的 "Position Engine"，并且它是写入 position 的唯一入口；
  - Contractual / Actual 双口径；
  - Lot 批次核算；
  - 乐观锁版本号；
  - Task 128 / 130 / 838（ChatGPT 说出自 Coggle，未打开）。
- **复刻含义**：PositionEngine 可以作为复刻项目自己的模块边界，但文档里不要说它是 Avaloq 的组件。

### 3.3 PKO / Multi-PKO

- **全称**：Avaloq Academy 的 PKP 课程大纲写的是 "Position keeping occurrence (PKO)"，位于 Book keeping 主题下 [S1†]。
  - ChatGPT 说的 "Position Keeping Occurrence(s)" 与此一致。
  - Gemini 说的 "Position Keeping Object" 没有出处，应当废弃。
- **含义仍有冲突**：
  - 两个 LLM 都把 PKO 解释为平行账本维度。
  - Google 搜索的 AI 概览（同样是 LLM 生成）给出另一种解释：一笔 booking 按交易日、起息日、记账日等日期维度拆成多个 occurrence。
  - 这两种解释公开资料都无法证实。
- **未证实**：
  - PKO 与 IFRS、Local GAAP、Tax 一一对应；
  - "PKO 1 = Avaloq Standard"、"至少启用一个 PKO"（ChatGPT 说出自 card2brain，但调研 agent 打开的卡片页里没有）；
  - 字段名 "Book Value Pos PKO1"；
  - PKO 的物理存储和事件扇出方式。
- **复刻含义**：PKO 作为 position 的一个维度有官方依据。"每个 PKO 代表一套会计准则"是本项目的假设，要写明。

### 3.4 Balance Engine 与 GL

- **能确认的**：
  - 科目表 = 一个 BALSTRU 对象（类型 12）加上其下所有 BALACC（类型 13），最底层叫 leaf，其余叫 owner [S7, S9†]。
  - 搭建顺序：先用 API（`balstru#.put`）建 balance structure，再用 BALACC_LD 装载科目，再用 BALSTRU_RULE_LD 装载 balancing 规则，就构成一个 Balance Engine [S6, S9†]。
  - BALSTRU_RULE_LD 把 ledger container 链接到叶子科目，而且不应从这张表删除行 [S7]。
  - Task 612 可以自动为 ledger container 插入 balancing 规则 [S9†]。
  - 任务顺序：615 Balance Account Loading → 599 Balance Structure Rule Loading → 612 → 214 Balance Sheet [S9†]。
  - 一个 BU 可以有多个 balance structure [S7, S13]。
  - 叶子科目上不能直接记账；每个叶子挂一个 ledger container，作为派生分录的目标账户。科目和 ledger container 一起用 BALACC_LD 创建，BALSTRU_RULE_LD 里的规则把 ledger container 映射到科目，可以用 API 按科目自动生成 [S13]。
  - 已经用过的科目不能删除，只能关闭 [S13]。
  - balance structure 可以同时包含表内项目、表外项目和损益表 [S13]。
  - 资产负债表报表是 Task 214 [S13]。
- 第三方咨询公司页面还列出 `balstru_map_rule_ld`、`balstru_trx_rule_ld` 两个装载表，含义不明 [S5†]。
- **未证实**：
  - 按余额正负重分类；
  - BALSTRU 绑定某个 PKO 和某种余额口径；
  - 不同准则用各自独立的科目编码体系。
- **项目安排**。S13 第 31–38 页确认总账容器与叶子科目之间的映射。M2 建立容器，M3 引入按科目结构分版本的归集规则。

### 3.5 Storno / 冲正

本次检索没有找到任何 Avaloq 资料提到 Storno 或冲正机制。"只追加反向镜像分录、不改不删"是通用的会计系统做法，是否就是 Avaloq 的实现，未证实。

### 3.6 Pillars（Position / Collateral / Balance）

- **能确认的**：
  - Academy 课程提到 pillar、pillar 的计算，以及 offline / online 状态 [S1†]。
  - 课程目标之一是根据监控结果评估 Book Engine 和 position keeping 的"actuality"（是否最新）以及性能 [S1†]。
  - Balance Pillar 由 Position Pillar 算出，某些情况下还要用 Collateral Pillar；显示余额必须用 Balance Pillar [S6]。
- **推断（非事实）**：pillar 是预先计算的派生数据，可能滞后于实时 booking。这与"balancing 按需执行"有张力。
- **未证实**：
  - "用冗余换速度的时点快照"这一定义（ChatGPT 说出自 Docsity，未打开）；
  - Position Pillar 的字段列表（ChatGPT 自己注明是概念示例）；
  - Task 576 = Position Pillar Calculation；
  - POS_SERPIL 表"每天更新两次"（见第 4 节）。

### 3.7 Cost Engine

S13 第 4–9、15、21 页确认按笔计费规则通过 `COST_RULE_LD` 装载。示例计算依次处理基数舍入、比例、上下限、固定调整和结果舍入。订单确认前允许重算，每个费种都需要明确的目标户。第 4 页将周期费及递延收费交给 Fee Engine。

- VAT_SET_RULE 这个名称有佐证 [S4]，语义未证实。

### 3.8 Closing（EOD / EOP / Job Net）

- **能确认的**：只有"订单在 closing 前作为临时交易记账"这一句 [S2†]。
- **未证实**：
  - Academy 的 Technical Operations 课程讲 EOD、EOP 和 Job Net；
  - EOM / EOQ / EOY 分类和结账流程图（通用银行做法，ChatGPT 自己说不是官方 Job Net 顺序）。
- 有一个设计观点值得采纳：Closing 是编排与控制层，调整分录也要经 Book Engine 记账，不另造一个 "Closing Engine"。
- 当前代码未实现关账。M4 计划验证期间控制、重开与报表冻结。

### 3.9 OBJ / DOC 对象模型

- **能确认的**：
  - 对象存放在 obj（kernel）层 [S6]。
  - 修改数据走 mem_doc 层，不走 doc 层；例如修改 BP 用 mem_doc_bp [S7]。
  - 出站消息处理会把 mem_doc 格式转换为 mem_msg [S7]。
  - 官方资料说所有数据变更都经过同一个代码库，数据库使用行级安全 [S2†/S3†]。
- **未证实**："OBJ 是所有静态对象的物理基表、DOC 是所有订单的物理基表"。卡片只证明这些层和 DDIC 存在，没有证明表结构。

---

## 4. 表名与参数化对象

| 名称 | 作用 | 可信度 | 来源 |
|---|---|---|---|
| BALSTRU | Balance structure，即科目表对象（类型 12） | 有佐证 | S4, S7, S9† |
| BALACC | Balance account（类型 13，分 leaf 和 owner） | 有佐证 | S4, S9† |
| BALACC_LD | 科目装载表，同时可以创建对应的 ledger container；支持新增、修改、删除（仅限未使用）和关闭 | 已证实 | S13, S6, S5† |
| BALSTRU_RULE_LD | balancing 规则装载表，把 ledger container 链接到 leaf；不应删除行 | 已证实 | S13, S6, S7 |
| balstru_map_rule_ld / balstru_trx_rule_ld | 规则装载表，含义不明 | 有佐证†（仅咨询公司页面摘要） | S5† |
| balstru#.put | 创建 balance structure 的 API（Gemini 写的 "k." 前缀未证实） | 有佐证† | S9† |
| BE_BOOK_RULE | 记账规则对象 | 有佐证 | S4 |
| BE_POS_RULE | 头寸相关规则对象（语义未证实） | 有佐证 | S4 |
| VAT_SET_RULE | 增值税相关规则对象 | 有佐证 | S4 |
| BE_BOOK_RULE_LD | 派生分录规则装载表，按 book kind 匹配，指定目标账户 | 已证实 | S13 |
| BE_POS_RULE_LD / BE_ASSET_MAP_RULE_LD | 规则装载表 | 未证实 | — |
| COST_RULE | 由 Cost Engine 评估的费用规则 | 有佐证 | S6 |
| COST_RULE_LD | 费用规则装载表（字段细节本文不展开） | 已证实 | S13 |
| CODE_BOOK_KIND | 记账类别码表 | 已证实 | S13 |
| obj_bp / doc_bp / mem_doc_bp / dtm_doc_stex | 不同层的 DDIC 示例 | 有佐证 | S6, S7 |
| OBJ_POS | 访问 position 的 DDIC | 未证实（与 obj_xx 命名规律一致） | — |
| POS_SERPIL | 据称是 position value 历史表 | 未证实（两次搜索都没找到 ChatGPT 说的 2016 年 Stack Overflow 问答） | — |
| Task 615 / 599 / 612 / 214 | Balance Account Loading / Balance Structure Rule Loading / 按 Balance Account 生成 Structure Rule / Balance Sheet | 214 已证实；其余有佐证† | S13（214）, S9† |
| Task 598 "Booking Rule Loading" | Gemini 的说法 | 未证实 | — |
| Task 128 / 130 / 576 / 838 | Bookings / Position Turnover List / Position Pillar Calculation / Position List | 未证实（Coggle 未打开） | — |
| *_LD 装载表到运行时规则的两层结构 | 规则先写装载表，再由装载任务生效 | 有佐证 | S6, S9† |
| 按 RULE_SET 编译装载 | Gemini 的细节 | 未证实 | — |

---

## 5. Gemini、ChatGPT 与其他说法的冲突

| # | 主题 | Gemini | ChatGPT | 结论 |
|---|---|---|---|---|
| 1 | PKO 全称 | Position Keeping Object | Position Keeping Occurrence(s) | 以 Academy 为准，是 "Position keeping occurrence" [S1†]；Gemini 的说法错误 |
| 2 | 是否有 Position Engine | 有，并且是写入头寸的唯一入口 | 没找到官方叫法；头寸管理由 Book Engine、position rules 和 Position Pillar 共同实现 | 公开资料支持 ChatGPT 的说法 [S1†, S9†]；Position Engine 是复刻项目的抽象 |
| 3 | Multi-PKO = Multi-GAAP 平行账本 | 是 | 是，并说 card2brain 有佐证 | 都是 LLM 的说法，已打开的卡片里没找到，未证实。Google AI 概览另有"按日期维度拆分 occurrence"的解释，同样未证实 |
| 4 | Balance Engine 只读、读取时动态计算 | 是 | 说 Balance Pillar 是余额数据层 | "按需 balancing"有佐证 [S9†]，但存在预先计算的 Balance Pillar [S6]；部分冲突 |
| 5 | Accounting 层不出现科目号 | 是 | 没有直接说 | 与"不得直接记账到 balance account，要经过 ledger container"一致 [S7, S9†]；有佐证 |
| 6 | 总账科目映射 | pos_type 直接映射到 BALACC | 经过 Balance Rules | 有佐证的链路是 ledger container → BALSTRU_RULE_LD → leaf [S7]；Gemini 原型少了 ledger container 这一层 |
| 7 | Event Status 取值 | TEMP_BOOKED / BOOKED / Reversed | 没给取值 | 机制有佐证 [S9†]，具体取值未证实 |
| 8 | 装载任务编号 | 598 = Booking Rule Loading | 128 / 130 / 576 / 838 | 两组都未证实；学习卡片里有佐证的是 615 / 599 / 612 / 214 |
| 9 | POS_SERPIL、OBJ_POS | — | 来自 2016 年 Stack Overflow 回答 | 找不到那条问答；未证实 |
| 10 | Closing 流程 | EOD 切日、倒签单 | EOD / EOM / EOQ / EOY / EOP 和 Job Net | 都是通用银行概念；Academy 课程内容未核实 |
| 11 | 认证名称 | ACCP = Avaloq Certified Customization Professional | — | 有名为 "Avaloq ACCP" 的卡片集，但这个全称未证实 |
| 12 | ACPC Student Book | 早期引用公开上传件 | — | 本次依据项目方提供的 2022-02 版核对，见 S13 |

### 5.1 Gemini ground check（2026-12-14）

在原 Gemini 对话里让它用 Google 搜索逐条核对自己先前的 12 条说法，给出处 URL 和原文引用。它的分级：A = 官方资料直接支持，B = 只有第三方资料，C = 找不到出处，D = 有资料矛盾。随后由主会话逐个打开它给的链接核对。

| # | Gemini 先前的说法 | Gemini 自评 | 主会话核对 | 本文结论 |
|---|---|---|---|---|
| 1 | Position Engine 是 Avaloq 组件、头寸唯一写入口 | C | 无出处可查。它说名字是自己拼造的，与对话记录不符：它第一条回答写的是"直接复用 accounting_core_v3.py 中的 PositionEngine"，类名早于该回答 | 未证实；本项目抽象 |
| 2 | PKO = Position Keeping Object | D | ProProfs 模拟题原文为 "Position Keeping Occurrence"，已打开核对 [S10] | 错误，以 occurrence 为准 |
| 3 | Book Engine、Balance Engine 是官方用语 | B | 官方宣传册的措辞是 "booking and balance engine"（仍是搜索摘要 [S2†]）；S13 两章即以此为题 | 已证实 [S13] |
| 4 | Contractual / Actual 双口径 | C | — | 未证实 |
| 5 | Storno 只追加镜像分录 | C | ProProfs 只有 "Reversed/Storno" 状态名 [S10] | 名称有佐证，机制未证实 |
| 6 | Book Kind 对应 CODE_BOOK_KIND | B | 早期公开来源未核对 | S13 第 9 页已确认 |
| 7 | BALACC_LD、BALSTRU_RULE_LD | B | 它引的 freelancermap 招聘页里没有这两个名字，只有 BALACC、BALSTRU、BE_BOOK_RULE、BE_POS_RULE [S11]；另引的 card2brain 未能打开 | 维持原判（有佐证，依据仍是 S6、S7） |
| 8 | Availability Engine 预占 | C | — | 未证实 |
| 9 | 支持 Lot accounting | B | Avaloq 官网招聘页确有 "tax-lot accounting" [S12]；card2brain 未能打开 | 弱佐证 |
| 10 | Multi-PKO 用于 Multi-GAAP 和 Tax PKO | B（Tax PKO 为 C） | card2brain 未能打开 | 未证实 |
| 11 | Closing 前以 Temporary booking 记账 | A | 与 S2† 摘要一致，原文是 "temporary transactions" | 维持原判 |
| 12 | Primary / Rule-based booking | B | card2brain 未能打开 | 已证实；Avaloq 的对称说法是 primary / secondary，rule-based 是 secondary 的别称 [S13] |

本表记录初次调研的证据情况。S13 补充了费用、分录与科目装载的直接依据。

---

## 6. 公开资料回答不了的问题

1. Booking 和 position 的物理表结构：表名、主键，以及 PKO 存成列还是独立行。
2. PKO 的数量、编号含义，以及它和会计准则、税务口径、日期维度的关系。
3. Event status 的完整取值，以及它和 workflow status 的映射规则。
4. BE_POS_RULE 的确切语义以及全部产品的寻户规则。
5. Storno 的实现：反向分录、状态回退，还是两者都有。
6. 交易制 / 起息日制记账与合同头寸 / 实际头寸的关系；是否有 Lot 批次核算。
7. Pillar 的存储方式、刷新频率，以及 offline / online 的确切含义；Collateral Pillar 的内容。
8. balstru_map_rule_ld、balstru_trx_rule_ld 的作用；是否支持按余额正负重分类。
9. EOD / EOP Job Net 的实际任务链，以及临时记账转为正式记账的时点。
10. 目标版本实际生效的费种、规则优先级及周期收费策略。
11. ATRX 的含义。

---

## 7. 来源

| 编号 | 名称 / URL | 类型 | 访问情况 |
|---|---|---|---|
| S1 | Avaloq Academy, Position- and Bookkeeping (PKP)：https://avaloq.academy/en/position-and-bookkeeping-pkp/k!110496/ | 官方 | 子 agent 两次抓取失败，主会话也连接失败；依据是搜索结果摘要 |
| S2 | Avaloq Core Platform 宣传册 PDF（托管于 Oracle Marketplace）：https://marketplace.oracle.com/media/154670772/other/avaloq-core-brochure-ACP.pdf | 官方 | 已下载，但文本无法解析；依据是搜索结果摘要 |
| S3 | Oracle Marketplace 上的 Avaloq Core Platform 页面：https://marketplace.oracle.com/listings/avaloq-core-platform/154670772 | 官方 | 只抓到标题（页面由 JS 渲染） |
| S4 | Hays 招聘广告 "Accounting Specialist Avaloq (m/f/d)"，编号 881701/1，苏黎世，2026-06-19：https://www.hays.de/jobsuche/stellenangebote-jobs/s/Finance/3/r/Business-Analyst/15C0C060-F0DA-4546-A603-ABBBF00962A9/j/Contracting/3 | 第三方（招聘） | 子 agent 已打开 |
| S5 | vitosoft 服务介绍：http://www.vitosoft.ch/services.htm | 第三方（咨询公司） | 只看到搜索摘要 |
| S6 | card2brain "Avaloq ACP"：https://card2brain.ch/box/avaloq_acp_ | 学习卡片 | 子 agent 已打开；主会话遇到 Cloudflare 验证，未复核 |
| S7 | card2brain "Avaloq ACCP (Complete Questions 2020)"：https://card2brain.ch/box/20201126_avaloq_qa | 学习卡片 | 子 agent 已打开；主会话遇到 Cloudflare 验证，未复核 |
| S8 | card2brain "AVQ SWISSC"：https://card2brain.ch/box/avq_swissc2 | 学习卡片 | 只看到搜索摘要 |
| S9 | card2brain "Avaloq ACP" 与 "Avaloq ACCP" 的分页结果（offset 32 / 188 / 220 等） | 学习卡片 | 只看到搜索摘要 |
| S10 | ProProfs "ACP Mock Exams by Al Quintos"：https://www.proprofs.com/quiz-school/story.php?title=acp-mock-exams-by-al-quintos | 第三方（模拟题） | 主会话 2026-12-14 已打开，原文核对 |
| S11 | freelancermap 招聘 "Accounting Specialist Avaloq (m/f/d)"：https://www.freelancermap.com/project/accounting-specialist-avaloq-m-f-d-3054377 | 第三方（招聘） | 主会话 2026-12-14 已打开 |
| S12 | Avaloq 官网招聘 "Senior Business Analyst US Tax"：https://www.avaloq.com/careers/job-openings/senior-business-analyst-us-tax-fort-lauderdale-744000156522639 | 官方（招聘，非产品文档） | 主会话 2026-12-14 已打开 |
| S13 | ACPC Student Book 2022-02 | 项目方提供的培训教材 | 核对第 4–9、15–16、21–38、76–81、117–119 页 |

搜索结果里出现过、但没有使用的：Coggle、Docsity、Cram.com 的 Avaloq 卡片（未打开），以及 Scribd 上的 ACPC Student Book（未授权上传，不链接；同一套教材的本地副本见 S13）。

---

## 8. 对本仓库的影响

| 本仓库现状 | 与上面资料的关系 | 建议 |
|---|---|---|
| `accounting-service` 是唯一的头寸写入方，记账只落到 position | 与 S7 一致 | 保持 |
| `IFRS_PKO` / `LOCAL_GAAP_PKO`，一个 PKO 代表一套准则 | PKO 作为维度有依据；"一个 PKO 对应一套准则"是本项目假设 | README 已把它当作设计选择，保持；不要说这是 Avaloq 的实现 |
| `pos_type` 经 `balstru_rule` 直接映射到叶子科目 | Avaloq 的链路多一层 ledger container：叶子科目不能直接记账，规则把 ledger container 映射到科目 [S13] | M2 引入总账容器，M3 实现多科目表归集 |
| 借贷不平时拒绝整笔记账（422） | Avaloq 生成过账差额分录，转入差额账户待查，不拒绝订单 [S13] | 有意的简化：复刻项目没有人工处理差额的流程，拒绝更安全；README 应标明是自行设计 |
| GL 跳过证券头寸（托管资产不进资产负债表） | Avaloq 的 balance structure 可以包含表外项目 [S13] | 以后可以在 BALSTRU 里加表外科目来呈现托管证券（未排期） |
| 费用直接按规则记到 FEE_INCOME 头寸 | Avaloq 先由 Cost Engine 按 book kind 算费用，再由派生分录规则记到收入户的 ledger container [S13] | 当前由上游传入，M2 计划按费种确定计费方并支持按笔计费 |
| 按余额正负重分类（存款 ↔ 透支） | 未证实，属于通用会计做法 | 保持，并标明是自行设计 |
| Storno 用镜像分录 | 未证实，属于通用做法 | 保持 |
| GL 历史余额通过回放分录流水按日期重算（`asOf`） | Avaloq 用预先计算的 Pillar 快照（有佐证，细节不明） | 在逻辑上等价；数据量变大后可以引入快照，作为 Position / Balance Pillar 的对应物 |
| GL 的科目下钻 | 资料没提到 | 自行设计的功能 |
| Contractual / Actual 双余额 | 未证实；有佐证的是交易制 / 起息日制记账 | 保持，并标明是自行设计 |
