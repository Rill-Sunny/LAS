# 限量活动预约与订单系统（LAS）

LAS 是一个面向讲座、演唱会和赛事的 Java 后端项目。发布者可以管理活动、场次、门票和周边商品，用户可以预约、购票、退款和申请售后。支付、退款与商品履约均为模拟流程。

项目采用模块化单体架构，重点解决双实例并发下的库存超卖、同座竞争、账号超购和重复退款问题。业务数据与消息事件在同一事务内提交，后台任务支持失败重试和中断恢复。

**截至 2026-12-19，已完成阶段 0～8 的单机双实例验收。** 全仓测试 1,857 项通过，0 失败、0 错误、1 项历史用例跳过。20 项业务验收、8 项高风险场景和 8 项双实例竞争测试全部通过。热点支付和商品支付的成功请求延迟下降，50 个虚拟用户（VU）下核心交易的整体 P95 仍高于 1 秒。

[功能范围](#功能范围) · [优化成果](#优化成果) · [架构与技术栈](#架构与技术栈) · [核心设计](#核心设计) · [快速开始](#快速开始) · [演示与测试](#演示与测试) · [已知限制](#已知限制)

## 功能范围

| 模块 | 能力 |
| --- | --- |
| 身份与权限 | JWT 身份认证、基于角色的发布者权限控制 |
| 活动与资格 | 草稿发布、场次管理、白名单、发布后配置约束 |
| 免费预约 | 按场次预约与取消、容量控制、历史记录 |
| 付费票务 | 15 分钟待支付订单、自主选座或自动配座、按账号与场次限购 |
| 赠票 | 独立赠票库存，每份赠票对应一个实际座位，并保存分配历史 |
| 周边商品 | 多 SKU 订单、库存校验、持票资格联动、模拟发货与售后 |
| 活动生命周期 | 场次改期、活动或场次取消、异步取消批次与退款处理 |
| 运行观测 | 指标、结构化日志、Trace、Prometheus、Grafana 与 Tempo |

## 优化成果

以下结果来自单机 Docker 隔离环境。两个应用实例各限 1.5 核 CPU、1 GiB 内存和 10 个数据库连接，共享 MySQL 8.4.11。各阶段使用各自的对照版本，百分比不能跨阶段累加。仓库提供[压测场景](tests/load/scenarios/)和[业务断言](tests/load/assert-round.ps1)，测试报告与原始数据仅在本地保留。

| 优化阶段 | 主要变化与实测结果 |
| --- | --- |
| 0～1 · 测量与商品可见性 | 分开统计成交、业务拒绝、容量拒绝和技术错误。整场活动取消后，两个实例都停止展示和销售关联商品 |
| 2～3 · 购票与预约 | 缩短支付持锁时间，改为发布时预建预约名额。100 VU 并发限购复测中，连续五轮均有 100 笔成交、100 次限购拒绝，技术错误和对账差异均为零 |
| 4 · 交易准入 | 支付写事务开始前限制并发。混合压测过载时，双实例每秒成交约 30 笔，容量拒绝的 P95 为 13～17 ms |
| 5 · 商品与缓存 | 商品支付成功请求的 P95 降低 15.77%。持续读取热缓存时，匿名和 JWT 请求的 P95 分别降低 30.64% 和 5.50% |
| 6 · 异步任务与退款 | 百票取消从受理到批次、退款、发布和消费全部完成的耗时缩短 78.64%，千票取消至最后退款的耗时缩短 80.33% |
| 7 · 故障降级与停机 | 分离核心交易就绪检查与缓存、消息依赖检查。125 项专项测试通过，验证只读摘流、正常停机和强制退出后的接管，8 条告警均送达实验接收端并恢复 |
| 8 · 支付优化与发布验收 | 预热 Redis 连接，精简商品支付的 Redis 与数据库访问，限制热点场次排队。原始 23 轮负载与 7 轮座位变体验证通过，完成新旧版本混跑、回退交易和 44 张表的快照恢复核验 |

### 阶段 8 支付复验

针对阶段 8 首次验收中出现的性能回退，分别与修复前版本、阶段 6 版本做五组同机配对。每对固定流量、数据规模、资源和追踪采样率，先计算本对的变化率，再取五对中位数。成功 P95 只统计成交请求，有效 TPS 只计算每秒实际成交笔数。

| 场景 | 对照版本 | 成功 P95 变化 | 有效 TPS 变化 |
| --- | --- | ---: | ---: |
| [S04 热点场次同人双单](tests/load/scenarios/purchase-limit.js) · 100 VU | 阶段 8 修复前 | −22.39% | +15.78% |
| S04 · 100 VU | 阶段 6 | −8.95% | +4.58% |
| [S06 商品共用限购额度](tests/load/scenarios/product-limit.js) · 50 VU | 阶段 8 修复前 | −57.64% | +83.27% |
| S06 · 50 VU | 阶段 6 | −38.06% | +30.07% |

S04 每轮由 100 个账号各发起两笔支付，恰好 100 笔成交、100 次限购拒绝，每人获得 3 张票。S06 每轮 50 笔成交、50 次限购拒绝。两项在与修复前版本的五组对照中均逐组改善，但对照版本本身存在波动。

### 过载隔离与延迟恢复

五组混合压测共发出 117,300 次请求，103,837 次成功，13,463 次热点容量拒绝，技术错误和普通业务拒绝均为零。每组热点稳态持续 5 分钟，成交均为 30 TPS。热点流量升至每秒 45、60 次时，仍维持约 30 TPS，容量拒绝 P95 为 16～25 ms。

| 观察窗口与对照 | 普通支付 | 免费预约 | 退款 |
| --- | ---: | ---: | ---: |
| 热点每秒 60 次，成功 P95 相对独立普通流量基线 | 0.87 倍 | 0.97 倍 | 0.94 倍 |
| 热点降至每秒 15 次后第 31～60 秒，成功 P95 相对同组每秒 30 次稳定档 | 0.92 倍 | 0.76 倍 | 0.82 倍 |

表中为五组比值的中位数，满足过载不超过 1.5 倍、恢复不超过 1.1 倍的实验目标。**五组中三组逐项达标**，一组普通支付和预约恢复偏慢，另一组在每秒 45 次时预约和退款延迟超限。

### 50 VU 核心交易延迟

下表取自阶段 8 最终版本的[原始 23 轮负载](tests/load/run-phase.ps1)，每个场景列出其中一次 50 VU 实测。整体 P95 包含业务拒绝，和上面的成功请求配对指标口径不同。

| 场景 | 整体 P95 | 业务结果 |
| --- | ---: | --- |
| S01 免费预约 | 1,464 ms | 100 次预约成功，50 次业务拒绝 |
| S02 票务支付 | 2,345 ms | 售出 100 张票 |
| S03 同座竞争 | 1,662 ms | 仅 1 人成功购得目标座位 |
| S04 同人双单 | 2,155 ms | 50 个账号各成交 1 单，共售出 150 张票 |
| S05 商品缺货 | 1,752 ms | 150 次缺货拒绝，无成交 |
| S06 商品限购 | 1,298 ms | 50 笔成交，50 次业务拒绝 |
| S07 重复支付与退款 | 1,229 ms | 仅新增 1 次支付和 1 次退款 |

### 故障处理与发布验证

- **依赖故障与停机。** MySQL 只读时，两实例停止接收新交易。Redis 不可用时限制回源并发，RabbitMQ 不可用时保留待发事件，积压超限时暂停新票单支付。阶段 7 摘流后，实例在 6.797 秒内退出，在途支付和退款均完成。强制退出后，另一实例先查原单，再按原订单 ID 接管。
- **批量取消。** 阶段 8 万票取消单轮实测中，最后一笔退款用时 697.031 秒，全部相关消费生效用时 744.675 秒。同期另有 5 票小活动取消，两场共核实 20,012 项消费结果。验证覆盖发布确认后退出、消费提交后未确认即退出、死信修复重放和任务租约接管。
- **版本回退与恢复。** 阶段 6 和本次版本互相消费付款通知，完全回退后仍能交易，三笔支付各产生一条通知。恢复到独立数据库后，44 张表与备份时点摘要一致，备份后的标记订单未被恢复。快照到故障间隔 16.880 秒，模拟中断到首笔成功交易 64.994 秒，至最终对账 65.635 秒。

## 架构与技术栈

Compose 默认运行两个 Spring Boot 实例，共享 MySQL、Redis 和 RabbitMQ。Flyway 作为独立迁移任务执行。业务数据与 Outbox 事件在同一个 MySQL 事务中提交。

```mermaid
flowchart TB
  Client[客户端] --> App[Spring Boot 双实例]
  App --> MySQL[(MySQL 业务表与 Outbox)]
  App --> Redis[(Redis)]
  MySQL -->|领取事件| Relay[Outbox 发布任务]
  Relay --> RabbitMQ[RabbitMQ]
  RabbitMQ --> Consumer[幂等消费者]
  Consumer -->|提交业务效果与消费记录| MySQL
  Prometheus[Prometheus] --> App
  Grafana[Grafana] --> Prometheus
  App --> Tempo[Tempo]
  Grafana --> Tempo
```

| 领域 | 技术 |
| --- | --- |
| 运行时与 Web | Java 23、Spring Boot 3.5.16 |
| 安全 | Spring Security Resource Server、JWT |
| 数据访问与迁移 | MyBatis Spring Boot Starter 3.0.5、MySQL 8.4.11、Flyway |
| 缓存与消息 | Redis 8.10.3、RabbitMQ 4.4.0 |
| 构建与部署 | Maven 3.9、Docker、Docker Compose |
| 可观测性 | Micrometer、Prometheus、Grafana、Tempo |

Docker 镜像版本和 digest 集中记录在 [deploy/images.lock.json](deploy/images.lock.json)。

## 核心设计

- **预约与购票的扣减时点不同。** 免费预约成功即占名额。票单创建不预占库存，支付时由 MySQL 在同一事务内校验限购、扣库存、分配座位、出票并更新订单。可对照[免费预约](src/main/java/com/limitactivitysystem/reservation/service/FreeReservationService.java)和[支付事务](src/main/java/com/limitactivitysystem/ticketorder/service/TicketPaymentTransactionService.java)的实现。
- **热点场次给其他场次保留交易能力。** 每实例允许 4 个票务支付写事务，同一场次最多占 3 个。[场次保护](src/main/java/com/limitactivitysystem/ticketorder/service/PaymentScopeGuard.java)允许同场次最多 1 人短暂等待下一次准入，计划等待不超过 125 ms，醒后复查额度。[排队](src/main/java/com/limitactivitysystem/ticketorder/service/PaymentAdmission.java)计入总预算，等待期间不持有数据库连接。收到 `429 RATE_LIMITED` 或 `503 CAPACITY_REJECTED` 时，客户端按 `Retry-After` 退避并查询原订单。
- **减少首批支付的额外等待。** [支付预热](src/main/java/com/limitactivitysystem/ticketorder/service/PaymentPreloader.java)启动时尝试一次 Redis PING，失败仍可提供交易服务。[商品支付](src/main/java/com/limitactivitysystem/product/service/ProductPaymentTransactionService.java)通过订单行锁和已支付状态处理重试，省去无效的 Redis 租约，并在一次查询中读取支付时间和数据库当前时间，跨过支付期限则回滚。
- **存活与交易就绪分开判断。** [交易就绪检查](src/main/java/com/limitactivitysystem/deployment/TransactionStore.java)核对数据库可写性和停机状态，Redis、RabbitMQ 单独报告健康状态。监控抓取使用独立管理端口和凭据。
- **公开读取保留数据库校验。** 活动和商品支持游标分页，商品按页核对缓存版本，座位布局按场次批量查询。商品详情命中缓存也要核验活动归属和可见性。Redis 故障时，[缓存服务](src/main/java/com/limitactivitysystem/cache/CacheAsideService.java)限制回源并发，恢复后重试持久化的失效任务。
- **消息允许重复投递。** 发布、过期扫描、缓存补偿与取消退款分开调度。[发布任务](src/main/java/com/limitactivitysystem/outbox/OutboxRelayService.java)按空闲槽位领取事件，写回前核对租约和令牌。消费者按事件 ID 和消费者名称去重。
- **取消退款逐项提交。** [取消任务](src/main/java/com/limitactivitysystem/cancellation/CancellationWorker.java)交替处理多个批次，按批次汇总进度并补偿中断任务。重复查询已成功的退款时仍核对买家和账号状态，直接返回原结果。
- **数据完整性由业务校验和巡检共同保障。** 数据库不声明物理外键，服务层校验资源归属与父子关系，[SQL 巡检](tests/sql/)核对业务不变量和孤儿记录。

## 快速开始

### 环境要求

- Windows 下的 PowerShell 7（`pwsh`）
- JDK 23，设置 `JAVA_HOME`
- Maven 3.9
- Python 3（发布审计、路由和告警实验使用）
- Docker Desktop，Linux containers 模式
- Docker 可用内存建议至少 10 GB，验收环境使用 16 GB

验收环境按镜像锁文件固定依赖。运行实验环境前，需要准备 [deploy/images.lock.json](deploy/images.lock.json) 中列出的镜像。启动脚本使用本地镜像，不会自动拉取。`build-image.ps1` 默认使用 Maven 离线模式，依赖未缓存且允许联网时可加 `-Online`。

### 构建镜像并启动隔离环境

在仓库根目录运行。脚本会生成独立的 Compose 项目、随机凭据、数据库和持久化卷，并在本地验证双实例及观测服务。下例创建 Day 30 演示环境。构建脚本读取当前工作区，若有未提交的改动，`HEAD` 无法完整标识实际构建内容。

```powershell
$sourceCommit = (git rev-parse HEAD).Trim()

pwsh -NoProfile -File deploy/scripts/build-image.ps1 -Image las-backend:1.0.0 -SourceCommit $sourceCommit

pwsh -NoProfile -File tests/system/start-lab.ps1 -Day 30 -Image las-backend:1.0.0 -SourceCommit $sourceCommit
```

启动命令会输出 `LAB_DIRECTORY`。将该目录赋给 `$run`，再打开实验环境并检查服务状态。

```powershell
$run = '填入 LAB_DIRECTORY 输出的绝对路径'
. ./tests/system/common.ps1
$lab = Open-Lab $run
Lab-Compose $lab @('ps', '--all')
```

本轮 `.env` 和随机凭据保存在实验目录中，不要提交或分享。服务、端口与资源限制见 [Compose 配置](deploy/compose.yaml)和[环境变量示例](deploy/.env.example)。

## 演示与测试

### 运行业务演示

```powershell
pwsh -NoProfile -File tests/release/run-demo.ps1 -RunDirectory $run
```

演示通过 HTTP 创建本轮账号和业务数据，覆盖预约、票务、赠票、周边商品、部分售后、改期及取消等流程，并运行 SQL 不变量检查。可通过 [Apifox/Postman 接口集合](tests/acceptance/apifox-collection.json)查看请求示例。

### 校验接口契约

仓库已包含覆盖 69 个操作的 [OpenAPI 契约基线](tests/release/openapi.contract.json)。[接口契约测试](src/test/java/com/limitactivitysystem/support/ReleaseApiContractTest.java)根据控制器和 DTO 约束核对基线，首次克隆后可以直接运行。

```powershell
mvn -B '-Dtest=ReleaseApiContractTest' test
```

需要审阅接口变化时，在命令中加入 `'-Drelease.api.export=true'`，候选规范将写入 `target/openapi.proposed.json`。测试仍对照仓库中的基线，不会自动覆盖它。

### 运行全仓与真实故障测试

下面的全仓测试使用 Maven 离线模式，先校验接口契约并生成测试类路径，再执行测试。运行前需缓存依赖，并确认 `$run` 指向本次创建的实验目录。测试会暂停隔离环境中的应用实例，并对 Redis、RabbitMQ 执行真实停启。

```powershell
. ./tests/system/common.ps1
$lab = Open-Lab $run
Lab-Compose $lab @('stop', 'app-a', 'app-b')

try {
  pwsh -NoProfile -File tests/system/run-native.ps1 -RunDirectory $run -SourceCommit $sourceCommit -RealOutages -MavenCommand 'mvn' -JavaHome $env:JAVA_HOME
  if ($LASTEXITCODE -ne 0) { throw '全仓测试未通过，请检查实验目录中的日志' }
} finally {
  Lab-Compose $lab @('start', 'app-a', 'app-b')
}
```

### 验证入口

| 验证内容 | 仓库入口 |
| --- | --- |
| 负载与业务结果 | [整轮压测](tests/load/run-phase.ps1) · [单轮执行](tests/load/run-round.ps1) · [业务断言](tests/load/assert-round.ps1) |
| 消息与调度 | [RabbitMQ 可靠性测试](src/test/java/com/limitactivitysystem/messaging/integration/RabbitMqOutboxReliabilityMySqlIntegrationTest.java) · [调度隔离测试](src/test/java/com/limitactivitysystem/observability/SchedulerIsolationTest.java) |
| 取消与退款 | [取消集成测试](src/test/java/com/limitactivitysystem/activity/integration/CancellationMySqlIntegrationTest.java) · [故障实验](tests/system/run-faults.ps1) |
| 故障降级与告警 | [就绪路由与停机](tests/system/stage7.ps1) · [告警规则](deploy/observability/alerts/las-backend.yml) · [告警送达与恢复](tests/system/alert-delivery.py) |
| 发布与巡检 | [干净检出与构建](tests/release/candidate.ps1) · [制品审计](tests/release/audit.py) · [角色权限](tests/release/check-roles.ps1) · [增量与全量巡检](tests/release/reconcile.ps1) |
| 回退与恢复 | [双版本混跑和回退](tests/release/mixed.ps1) · [备份恢复演练](tests/release/restore-exercise.ps1) |

**压测和故障实验会重置测试数据。** 使用 [start-lab.ps1](tests/system/start-lab.ps1) 分别创建 Day 27 压测环境、Day 28 故障环境和 Day 29 恢复环境，避免复用 Day 30 演示目录或开发库。恢复演练要求 Day 28 和 Day 29 使用相同源码和镜像。进程退出实验需按本机环境调整[故障探针](tests/system/run-crash-probe.ps1)中的 JDK 路径，并在同一检出目录生成测试类路径。

## 目录结构

```text
src/main/java/       业务模块与基础设施实现
src/main/resources/  应用配置与 Flyway 数据库迁移
src/test/java/       单元测试与集成测试
tests/               验收、并发、负载、故障和系统测试工具
deploy/              Dockerfile、Compose、镜像锁与部署脚本
database/            数据库结构快照
```

## 已知限制

- 支付、退款、物流和退货验收为模拟流程，不接入真实支付、仓储、快递、短信或入场核销。
- 当前 Compose 以单机部署为目标。备份与恢复演练使用同一物理磁盘的不同分区，未验证独立介质、跨主机切换或生产恢复目标。告警送达仅验证到实验接收端。
- 50 VU 核心交易整体 P95 尚未低于 1 秒。过载时会主动拒绝部分请求，恢复期仍有延迟波动。万票取消为单轮容量验证，仍有数据库锁等待和消息积压。
- 唯一跳过的 Day 21 对账用例依赖历史演示数据。新库、双实例、负载、故障和恢复演练均执行 14 份 SQL 检查，分别核对 13 项业务不变量和消息诊断结果。
- 已执行旧版 V2 迁移的数据库可能存在 checksum 不匹配。升级前应备份并审核迁移状态，不要自动执行 Flyway `repair` 或清空旧库。
