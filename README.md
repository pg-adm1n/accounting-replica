# Avaloq Accounting & GL Replica

基于 Python 3 标准库 + SQLite 的 Avaloq 核心账务双引擎原型。

## 文件说明

- `accounting_schema_v3.sql`：头寸表（双口径余额 + 乐观锁）、PKO 路由表、记账规则表、不可变分录流水表 DDL
- `accounting_core_v3.py`：独立 `PositionEngine` + `BookEngine`（支持 Multi-PKO 平行记账与跨 PKO 原子 Storno 冲正）
- `gl_schema_v3.sql`：总账结构（`BALSTRU`）、会计科目树（`BALACC`）、动态归集规则（`BALSTRU_RULE`）DDL
- `run_avaloq_replica.py`：只读 `BalanceEngine` 与完整双准则（IFRS + Local GAAP）端到端验证入口

## 快速运行

```bash
# 运行纯 Accounting (Multi-PKO + Storno) 验证
python3 accounting_core_v3.py

# 运行完整 Accounting + GL 双引擎闭环验证
python3 run_avaloq_replica.py
```

## 推送到 GitHub Private Repo

```bash
git init -b main
git add .
git commit -m "init: Avaloq Multi-PKO accounting and GL replica"
gh repo create avaloq-accounting-replica --private --source=. --remote=origin --push
```
