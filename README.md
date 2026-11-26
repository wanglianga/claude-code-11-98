# 晶圆批次派工与开炉执行服务（fab-dispatch）

面向生产调度员、机台操作端、质量人员的派工 / 合炉 / 开炉执行后端。覆盖
**试排 → 确认 → 设备领取 → 开工回执 → 完工回执推进路由** 的完整办理边界，
并处理维护窗、质量冻结 / 炉内暂停 / 处置、人工改排、并发争抢、回执重传、
跨日等候窗口与异常待办。

技术栈：**Java 21 字节码 / JDK 25 实测运行、Spring Boot 3.5、Spring JDBC、PostgreSQL 14+（开发实测 18.1）、springdoc-openapi 2.8**。
纯后端 API + 一个零构建的设备模拟单页；OpenAPI 3 文档与 Swagger UI 齐备。

---

## 1. 一分钟启动

### 方式 A：Docker Compose（一键，推荐验收环境）

```bash
docker compose up --build
```

- PostgreSQL 18：容器 `fab-dispatch-db`，宿主机端口 **5433** → 容器 5432
- 应用：<http://localhost:8080>
- 首次启动自动建表（`schema.sql`，幂等）并写入虚构订单 / 路线 / 批次 / 炉管 / 设备 / 账号

> 当前开发容器内没有 docker 守护进程，因此 Compose 文件未在本容器实际构建；
> 已用下方“方式 B”对应用与 PostgreSQL 做了完整真实验证。Dockerfile 为标准
> `maven:3.9-eclipse-temurin-21` 构建 + `eclipse-temurin:21-jre` 运行的多阶段镜像。

### 方式 B：本地直接运行（本工作区的实际验证方式）

工作区已预装 JDK 25、Maven 3.9、PostgreSQL 18。默认配置连接：

```
jdbc:postgresql://127.0.0.1:5432/dispatch98   用户/密码 ccdev/ccdev
```

如库不存在，先建库（当前工作区已建好）：

```bash
PGPASSWORD=ccdev /opt/postgresql-18/bin/psql -h 127.0.0.1 -U ccdev -d ccdev \
  -c 'CREATE DATABASE dispatch98;'
```

启动（二选一）：

```bash
# 1) Maven 开发运行
/opt/maven/bin/mvn spring-boot:run

# 2) 打包后用 JDK 25 运行（已实测）
/opt/maven/bin/mvn -DskipTests package
/opt/jdk-25/bin/java -jar target/fab-dispatch-1.0.0.jar
```

也可用环境变量覆盖数据源：`FAB_DB_URL` / `FAB_DB_USER` / `FAB_DB_PASSWORD`。

启动后：

| 入口 | 地址 |
| --- | --- |
| 设备模拟控制台（同时含调度 / 质量 / 查询页签） | <http://localhost:8080/> |
| Swagger UI | <http://localhost:8080/swagger-ui/index.html> |
| OpenAPI 3 JSON | <http://localhost:8080/v3/api-docs> |

---

## 2. 测试账号

| 角色 | 账号 | 密码 | 权限边界 |
| --- | --- | --- | --- |
| 调度员甲 | `scheduler` | `scheduler123` | 试排、确认、改排、取消、维护窗 |
| 调度员乙（争抢同一炉时段用） | `scheduler2` | `scheduler123` | 同上 |
| 机台操作端 | `operator` | `operator123` | 领取、开工 / 完工回执、维护状态 |
| 质量人员 | `quality` | `quality123` | 冻结、炉内暂停、处置、待办处理 |
| 管理员 | `admin` | `admin123` | 全部接口 + 建炉管等主数据 |

登录：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"scheduler","password":"scheduler123"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')
echo "$TOKEN"
```

之后请求带 `-H "Authorization: Bearer $TOKEN"`。为方便脚本 / curl，
也支持 `-H "X-Actor-No: ACT-SCHED"` 联调头；无任何登录态访问 `/api/**` 返回 401，
角色不符返回 403。

---

## 3. 题目小样例（已内置为种子数据，可直接复算）

炉管 `F-OX-25`：容量 25 片，配方 `OX20`，每炉 20 分钟。
`LOT-A`、`LOT-B` 各 10 片：

- A：就绪（前序实际结束）`2026-11-27 09:00 +08:00`，允许等候 8 分钟 → 最晚开工 **09:08**
- B：就绪 `09:06`，允许等候 14 分钟 → 最晚开工 **09:20**

### 策略一：IMMEDIATE（立即开不足满载炉）

```bash
curl -s -X POST localhost:8080/api/scheduling/trials \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"furnaceNo":"F-OX-25","lotNos":["LOT-A","LOT-B"],"mode":"IMMEDIATE",
       "asOf":"2026-11-26T08:00:00+08:00"}'
```

结果：炉 1 = A，`09:00→09:20`（剩余余量 8m）；炉 2 = B，`09:20→09:40`（余量 0m）。

### 策略二：WAIT_COMPATIBLE（最早截止内等兼容批合炉）

把 `mode` 换成 `WAIT_COMPATIBLE`：

结果：**一炉 A+B，`09:06→09:26`**，A 剩余余量 2m、B 剩余余量 14m。两种都合规。

若通过 `POST /api/master/lots` 再造一个 **09:09 才就绪** 的 B′（截止仍为 09:20），
候选合炉时刻 09:09 已超过 A 的 09:08 截止，算法不会为凑满载牺牲 A：
A 仍在 09:00 单独开，B′ 排在 09:20 第二炉。端到端脚本含该断言。

---

## 4. 调度与合炉策略（可解释，不追求唯一最优）

试排接口 `POST /api/scheduling/trials` 只计算并留痕（`schedule_trial`），不产生确认炉次。

**入炉资格（全部满足才会排入）**

1. 批次 `dispatch_status=READY`：已确认 / 在炉 / `PAUSED_HELD` / 完成 / 报废均不可再派工；
2. 无未关闭质量单、`quality_state≠FROZEN`；
3. 当前工序有配方，且炉管支持该配方（同配方才能合炉）；
4. 前序已实际完工（首工序豁免；其余必须存在 `COMPLETED` 履历）；
5. 候选开工时刻已就绪：`start ≥ prevActualEndAt`；
6. 不突破最晚实际开工：`start ≤ prevActualEndAt + waitLimitMinutes`；
7. 单批不超炉容、合炉总片数不超容量；
8. 与炉管已确认 / 已领取 / 运行中炉次及 `SCHEDULED/IN_PROGRESS` 维护窗不重叠。

**算法**：每轮取截止最早的批次为锚（EDF），在兼容炉管上求可行开炉点：

- `IMMEDIATE`：炉管 + 锚批次最早可行时刻即开，按截止升序贪心装炉、小批填充余容；
- `WAIT_COMPATIBLE`：把每个兼容批次的就绪时刻作为候选开炉点（超过锚截止的等待点丢弃），
  选择装载晶圆数最多（并列比批数、再比最早时刻）的方案。

每个建议炉次输出：炉管 / 配方 / 计划起止 / 利用率 / 每批就绪、截止、
**已消耗等待分钟数与开工后剩余等待余量 `waitMarginMinutes`**，以及中文 `rationale`
解释锚定、候选比较与余量。排不进的批次进入 `unscheduled`，原因码包括
`QUALITY_FROZEN`、`LOT_PAUSED_IN_FURNACE`、`LOT_ALREADY_CONFIRMED`、
`PREDECESSOR_NOT_DONE`、`RECIPE_UNSUPPORTED`、`LOT_EXCEEDS_CAPACITY`、
`MAINTENANCE_CONFLICT`、`MISSED_DEADLINE`、`OUTSIDE_HORIZON` 等。

---

## 5. 状态机与关键一致性设计

### 批次两条独立状态轴

- 派工状态 `dispatch_status`：
  `READY → CONFIRMED → IN_RUN →（完工推进后 READY 进入下一工序）/ COMPLETED`；
  运行中质量暂停：`IN_RUN → PAUSED_HELD`，处置放行后回 `IN_RUN`，
  返工 / 报废在完工回执时落 `READY(同工序返工)` / `SCRAPPED`。
- 质量状态 `quality_state` + `quality_hold` 单：`OK ↔ FROZEN`，
  与派工状态互不覆盖。

### 炉次状态

`CONFIRMED → CLAIMED → RUNNING → COMPLETED`；
异常 / 人工分支：`RESCHEDULED`（旧炉，指向新炉）、`CANCELLED`、`INVALIDATED`
（资格变化后旧指令被开工复核拒绝）。

### 并发安全（已用真并发验证）

- 确认时统一 **先按 id 排序锁全部批次行，再按 id 排序锁全部炉管行**，避免死锁；
  后到事务在锁释放后读到新状态：批次已是 `CONFIRMED` → `LOT_DOUBLE_BOOKED`，
  同时段炉次已存在 → `FURNACE_SLOT_CONFLICT`；
- 数据库再加底层兜底：`furnace_run_lot` 上的**部分唯一索引**
  `WHERE binding_active`，从存储层杜绝一个批次同时有两个有效炉次绑定；
- 炉管时段重叠在炉管行锁内做区间校验（当前 PG 发行版无 `btree_gist`，
  故未使用排他约束；行锁 + 校验已足够并经过双线程 Barrier 并发实测）；
- 冲突时异常待办通过 `REQUIRES_NEW` 独立事务提交，外层确认回滚不影响留痕。

### “确认 ≠ 开工”“无完工回执不释放设备”

- 确认只生成 `CONFIRMED` 炉次，不写实际开工时间；
- 领取时若该炉管存在其它 `CLAIMED/RUNNING` 炉次，直接 `FURNACE_STILL_OCCUPIED`
  （即使计划结束时间已过，也不会按时间自动腾设备）；
- 占用接口以 `occupiedNow` + `currentRunNo` 表达真实占用；
  只有完工回执成功才把绑定 `binding_active=false` 并释放。

### 回执幂等

`furnace_run.start_receipt_no` / `complete_receipt_no` 为唯一列。
相同回执号重传返回 `200 {duplicate:true,...}` 与首次结果，不重复推进履历 / 路由；
同号用于它炉返回 `RECEIPT_NO_CONFLICT`；异号重复开工 / 完工返回 `409`。

### 确认到开工之间的资格漂移

确认时对“炉管 `qual_version` + 各批 `qual_version/open_hold_count/quality_state`”
计算 SHA-256 `qual_token`。新增 / 变更维护窗、质量冻结 / 暂停 / 处置都会提升对应版本。
开工时先做显式资格校验（给出 `QUALITY_CHANGED` / `MAINTENANCE_CHANGED` 精确原因），
再比对指纹：即使异常已恢复，只要确认后资格发生过变化，也返回 `STALE_INSTRUCTION`，
旧炉次置 `INVALIDATED`、批次释放为 `READY`、写异常待办，必须重新试排确认。

### 履历与返工

批次每次进入工序都新插一行 `lot_history` 并取得独立 `historyNo`。
正常完工推进到下一工序并产生下一行 `ENTERED`；质量结论为 `REWORK` 时不推进 seq，
而是为**同一工序**新建 `attempt_no+1、rework=true` 的履历行——
因此工艺路线中 seq10 与 seq30 即使都叫“氧化”，或同名返工再次进入，
都是不同 `historyNo`，不会被当成原工序的重复回执。

---

## 6. 主要接口速览

| 域 | 方法与路径 | 角色 |
| --- | --- | --- |
| 认证 | `POST /api/auth/login`、`POST /api/auth/logout` | 公开 / 登录 |
| 主数据 | `GET /api/master/furnaces`、`/recipes`、`/equipments` | 登录 |
| | `POST /api/master/orders`、`POST /api/master/lots` | SCHEDULER/ADMIN |
| | `POST /api/master/furnaces` | ADMIN |
| 调度 | `POST /api/scheduling/trials` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/trials/{trialNo}` | 登录 |
| | `POST /api/scheduling/confirmations` | SCHEDULER/ADMIN |
| | `POST /api/scheduling/runs/{runNo}/reschedule`、`/cancel` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/runs`、`/runs/{runNo}` | 登录 |
| 设备 | `POST /api/equipment/runs/{runNo}/claim` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/start` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/complete` | EQUIPMENT/ADMIN |
| 质量 | `POST /api/quality/lots/{lotNo}/freeze`、`.../pause` | QUALITY/ADMIN |
| | `POST /api/quality/holds/{holdNo}/disposition`、`GET /api/quality/holds` | QUALITY/ADMIN / 登录 |
| 维护 | `GET/POST /api/maintenances`、`POST /api/maintenances/{maintNo}/status` | 登录 / 调度 |
| 查询 | `GET /api/lots`、`/api/lots/{lotNo}`、`/api/lots/{lotNo}/history` | 登录 |
| | `GET /api/orders`、`/api/orders/{orderNo}/progress` | 登录 |
| | `GET /api/furnaces/occupancy`、`/api/furnaces/{furnaceNo}/occupancy` | 登录 |
| | `GET /api/todos?status=OPEN|RESOLVED|ALL`、`POST /api/todos/{todoNo}/resolve` | 登录 |
| | `GET /api/dashboard` | 登录 |

请求 / 响应均为 JSON，时间字段使用 ISO-8601 带偏移格式（如 `2026-11-27T23:50:00+08:00`），
跨日窗口按真实时刻计算。

---

## 7. 本地验证方式与真实验证结论

### 一键端到端脚本（64 个断言）

先按“方式 B”启动服务，然后：

```bash
python3 e2e-verify.py                 # 默认 http://127.0.0.1:8080
# FAB_BASE=http://其它主机:8080 python3 e2e-verify.py
```

脚本仅用 Python 标准库，可重复执行（每次用时间戳后缀创建独占的新炉管 / 批次）。
它用双线程 Barrier 制造真并发，并核对 HTTP 状态、错误码、数据库状态与各查询接口。

最近一次实际执行（对 `target/fab-dispatch-1.0.0.jar`，JDK 25.0.1，PostgreSQL 18.1）：

```
断言通过 64，失败 0
ALL E2E CHECKS PASSED        # 进程退出码 0
```

实际观察到的关键证据（单号每次运行变化）：

- `IMMEDIATE => A 09:00~09:20(margin8), B 09:20~09:40(margin0)，两炉`
- `WAIT_COMPATIBLE => A+B 09:06~09:26 同炉，margin A=2 B=14，一炉`
- `迟到 B(09:09) 场景：A 仍 09:00 单独开，未突破 09:08 截止`
- `争抢结果：炉次 RUN… 确认成功，另一调度收到 409 FURNACE_SLOT_CONFLICT，待办已生成`
- `批次 L-DBL-… 仅绑定一台炉；并发与串行二次装炉均被 LOT_DOUBLE_BOOKED 拒绝`
- `开工回执重传幂等；无完工回执时即使过了计划结束时刻仍 occupiedNow，下一炉 claim 被拒`
- `暂停批 L-L5-… 保留炉内、不可再派工；REWORK 后生成新履历 HIS…`
- `订单 MO-E2E-… 全工序完成，进度 100%；履历 3 行，每步独立 historyNo`
- `试排后维护 -> 确认 MAINTENANCE_CONFLICT；确认后维护 -> 开工拒绝、RUN… INVALIDATED`
- `跨日窗口计算/确认/回读正确；等不到的兼容批不会突破最早截止`

脚本覆盖的核对面：

1. 未登录 401、跨角色 403、五个测试账号登录；
2. A/B 小样例两种策略的起止、组成、等待余量，以及 B 迟到反例；
3. 两位调度 Barrier 并发确认同一炉时段：恰一成一 409 + 占用只有一炉 + 待办；
4. 同一批次 Barrier 并发装两炉：恰一成一 `LOT_DOUBLE_BOOKED`，再串行试仍 409；
5. 开工回执首传 / 重传 `duplicate=true` / 异号 409，履历回执仅一行；
6. 上一炉 RUNNING 且无完工回执时，下一炉 claim 409、`occupiedNow=true`；完工后释放、重传完工幂等；
7. 炉内暂停 → `PAUSED_HELD` 且不在 READY 列表 → 未处置完工 409 → REWORK 处置 → 完工产生同 seq 新返工履历；
8. 三工序订单（seq10/30 同名“氧化”）三次炉次流转，订单 `COMPLETED`、`progressPct=100`、独立 historyNo；
9. 维护在试排后新增：确认 `MAINTENANCE_CONFLICT`；确认后再新增：开工 `MAINTENANCE_CHANGED/STALE_INSTRUCTION`、炉次 `INVALIDATED`、批次回 READY、待办；
10. 跨日 23:50 / 23:58 就绪场景：23:58 合炉、次日 00:18 结束、余量 22/40，可凭 `trialNo` 整份确认并正确回读；另一组反例验证不会为等 00:09 的批突破 00:08 截止；
11. `/v3/api-docs` 返回 3.x、Swagger UI 200；五类关键异常待办均有留痕。

此外还手工实测了脚本未展开的路径：人工改排（旧炉 `RESCHEDULED` → 新炉 `CONFIRMED` + `reschedule_record`）、
取消释放批次、冻结批次确认被 `QUALITY_FROZEN_BLOCK` 拒绝、处置 `RELEASE` 后可重新确认、
维护单状态流转，均符合预期。

### 手工验证建议顺序（Swagger 或模拟页）

1. 用 `scheduler/scheduler123` 登录 → `POST /api/scheduling/trials` 试排 LOT-A/LOT-B；
2. `POST /api/scheduling/confirmations` 传 `{"trialNo":"TRL…"}` 确认；
3. 用 `operator/operator123` 登录 → 页面“设备模拟端”依次 **领取 → 开工 → 重传开工 → 完工 → 重传完工**；
4. 加工中可换 `quality/quality123` 对批次 **暂停 → REWORK 处置**，再回设备端完工；
5. 调度页可试 **改排 / 取消**；质量页可冻结；调度 / 管理员可建维护窗后再试开工旧指令；
6. “占用/履历/进度/待办”页签核对 `occupiedNow`、`lot_history.historyNo`、订单进度与异常待办。

---

## 8. 目录结构

```
.
├── pom.xml
├── Dockerfile / docker-compose.yml / settings-docker.xml
├── e2e-verify.py                 # 64 断言端到端验证（零三方依赖）
└── src/main/
    ├── resources/
    │   ├── application.yml
    │   ├── schema.sql            # 全部表/序列/部分唯一索引（幂等）
    │   └── static/index.html     # 零构建设备模拟控制台
    └── java/com/example/fabdispatch/
        ├── FabDispatchApplication.java
        ├── common/               # 异常、全局处理、Actor、鉴权注解、Ids、Times
        ├── auth/                 # 登录/Token/拦截器
        ├── data/                 # DAO、行锁、炉次视图、Views
        ├── domain/               # Lot/Furnace/Recipe/RouteStep
        ├── masterdata/           # 订单/路线/批次/炉管/配方/设备接口
        ├── seed/DataSeeder.java  # 虚构数据
        ├── scheduling/           # 合炉规划器、试排/确认/改排/取消
        ├── execution/            # 领取/开工/完工回执与路由推进
        ├── quality/              # 冻结/暂停/处置
        ├── maintenance/          # 维护窗
        ├── todo/                 # 异常待办
        └── query/                # 履历/订单进度/占用/看板
```
