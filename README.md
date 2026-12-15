# Avaloq Accounting & GL Replica

参照 Avaloq 记账内核思路的复刻：Java 21 + Spring Boot 4.2 微服务，服务间同步 REST 调用，每个服务一个 Postgres 库。
最初的 Python + SQLite 单文件原型保留在 `prototype/`。

## 服务

| 服务 | 端口 | 职责 | 数据 |
|---|---|---|---|
| `order-service` | 8081 | 订单（DOC）生命周期；按订单类型的状态机，每次状态变更同步调用 accounting 记账 | `orders` |
| `accounting-service` | 8082 | Book Engine + Position Engine：PKO 路由扇出、规则展开、寻户、不可变分录、头寸、跨 PKO Storno。**头寸的唯一写入方** | `accounting` |
| `gl-service` | 8083 | Balance Engine：按 BALSTRU 只读拉取某个 PKO 的头寸，正负重分类、科目树汇总、试算平衡 | `gl` |

```
order-service ──POST /bookings──▶ accounting-service ◀──GET /positions?pko=── gl-service
```

## 关键约束

- **借贷平衡在写入时强制**：分录 delta 一律借正贷负（DR = +，CR = −），每个 (订单, PKO, 事件状态) 批次在 Contractual 和 Actual 两个口径上都必须合计为 0，否则拒绝（422）。
- **记账与头寸在同一事务**：多 PKO 扇出和 Storno 要么全部落账，要么全部回滚；所以 Book Engine 和 Position Engine 不拆成两个服务。
- **幂等**：`booking_batch (ref_id, pko_code, event_status)` 主键作为记账认领；重放同一请求不再记账，返回空结果。order-service 先记账再改状态，提交失败后重试同一状态变更是安全的。
- **分录不可变**：`booking_tx` 的 UPDATE / DELETE / TRUNCATE 由数据库触发器拒绝；冲正只能追加镜像分录，`storno_of` 唯一约束保证每条分录最多被冲正一次。
- **GL 只读**：gl-service 不存头寸，每次请求通过 accounting 的只读接口取数；科目编码在两套 BALSTRU 之间完全独立。

## 构建与测试

需要 JDK 21+ 和 Maven。端到端测试用内嵌 Postgres 同时启动三个服务，跑完存款 → 汇出（交易日）→ 交割 → Storno 全流程，并在每一步核对 IFRS 和 Local GAAP 两套总账：

```bash
mvn verify
```

## 本地运行

```bash
docker compose up -d
mvn -q install -DskipTests
mvn -pl accounting-service spring-boot:run
mvn -pl order-service spring-boot:run
mvn -pl gl-service spring-boot:run
```

```bash
curl -s -X POST localhost:8081/orders -H 'Content-Type: application/json' \
  -d '{"bizType":"WIRE_OUT","clientAccountId":"ACC_CLIENT_B","amounts":{"PRINCIPAL":2000.00,"FEE":15.00}}'
curl -s -X POST localhost:8081/orders/ORD-1/status -H 'Content-Type: application/json' -d '{"status":"TEMP_BOOKED"}'
curl -s localhost:8083/gl/IFRS_BS_PNL
```

## 尚未覆盖

已知限制：accounting 的幂等只按 (订单, PKO, 事件状态) 判断，不比对请求内容——同一键换了金额的请求会被当作重放（order-service 的订单金额不可变，所以只有直接调 accounting 才会遇到）；e2e 的内嵌 Postgres 只带了 darwin-arm64 和 linux-amd64 二进制。


规则配置服务（规则目前由 Flyway 种子数据提供）、多币种与 FX 重估、证券批次核算、日终切日与倒签、Cost/Fee 引擎、前端工作台。
