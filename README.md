# 限量活动预约与订单系统（LAS）

LAS 是一个面向讲座、演唱会和赛事的 Java 后端项目。发布者可以管理活动、场次、门票和周边商品，用户可以预约、购票、退款和申请售后。支付、退款与商品履约均为模拟流程。

项目采用模块化单体架构，重点解决双实例并发下的库存超卖、同座竞争、账号超购和重复退款问题。业务数据与消息事件在同一事务内提交，后台任务支持失败重试和中断恢复。

**截至 2026-12-18，已完成阶段 0～6。** 阶段 6 的 474 项专项回归测试全部通过，无跳过。50 个虚拟用户并发时，核心交易的整体 P95 仍高于 1 秒。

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

以下结果来自单机隔离环境。两个应用实例各分配 1.5 核 CPU、1 GiB 内存和 10 个数据库连接，使用 MySQL 8.4.11。各项降幅取五对新旧版本的逐对变化中位数。测试报告和原始数据仅在本地保留。

| 优化阶段 | 主要变化与实测结果 |
| --- | --- |
| 0～1 · 测量与商品可见性 | 分开统计成交、业务拒绝、容量拒绝和技术错误。整场活动取消后，两个实例都停止展示和销售关联商品 |
| 2～3 · 购票与预约 | 缩短支付持锁时间，改为发布时预建预约名额。100 个虚拟用户（VU）并发限购复测中，连续五轮均有 100 笔成交、100 次限购拒绝，技术错误和对账差异均为零 |
| 4 · 交易准入 | 支付写事务开始前限制并发。混合压测过载时，双实例每秒成交约 30 笔，容量拒绝的 P95 为 13～17 ms |
| 5 · 商品与缓存 | 商品支付成功请求的 P95 降低 15.77%。持续读取热缓存时，匿名和 JWT 请求的 P95 分别降低 30.64% 和 5.50% |
| 6 · 异步任务与退款 | 百票取消从受理到批次、退款、发布和消费全部完成的耗时缩短 78.64%，千票取消至最后退款的耗时缩短 80.33% |

### 核心交易延迟

下表统计 50 VU 下五轮整体请求 P95 的中位数，包含业务拒绝。S01～S04 取自阶段 6 前台复测，S07 取自优化已成功退款重放后的复测。

| 场景 | 整体 P95 | 业务结果 |
| --- | ---: | --- |
| S01 免费预约 | 1,225 ms | 100 次预约成功，50 次业务拒绝 |
| S02 票务支付 | 1,974 ms | 售出 100 张票 |
| S03 同座竞争 | 1,750 ms | 仅 1 人成功购得目标座位 |
| S04 限购（100 个账号） | 2,159 ms | 每个账号恰好 1 单成交，共售出 300 张票 |
| S07 重复支付与退款 | 1,292 ms | 仅新增 1 次支付和 1 次退款，行锁等待从每轮 74～75 次降至 9 次 |

### 批量取消与故障恢复

最终构建的万票取消实验预先写入已支付订单，再通过 HTTP 发起取消。单轮实测中，最后一笔退款用时 496.902 秒，全部相关消费生效用时 523.246 秒，另耗 22.705 秒完成对账。同期提交的 5 票小活动用时 2.234 秒。两场合计退款 10,005 次，20,012 条消息均一次发布成功，数据库新增死锁为零。

四项故障实验覆盖发布确认后退出、消费提交后未确认即退出、死信修复重放和取消任务租约接管。验收分别核对退款、通知和消费记录，避免仅凭 Outbox 的 `SENT` 状态判断业务已完成。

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
- **支付排队不占用写事务连接。** [支付准入](src/main/java/com/limitactivitysystem/ticketorder/service/PaymentAdmission.java)按账号限频、按场次和实例限制并发。收到 `429 RATE_LIMITED` 或 `503 CAPACITY_REJECTED` 时，客户端按 `Retry-After` 退避并查询原订单。
- **公开读取保留数据库校验。** 活动和商品支持游标分页，商品按页核对缓存版本，座位布局按场次批量查询。商品详情命中缓存也要核验活动归属和可见性。Redis 故障时，[缓存服务](src/main/java/com/limitactivitysystem/cache/CacheAsideService.java)限制回源并发，恢复后重试持久化的失效任务。
- **消息允许重复投递。** 发布、过期扫描、缓存补偿与取消退款分开调度。[发布任务](src/main/java/com/limitactivitysystem/outbox/OutboxRelayService.java)按空闲槽位领取事件，写回前核对租约和令牌。消费者按事件 ID 和消费者名称去重。
- **取消退款逐项提交。** [取消任务](src/main/java/com/limitactivitysystem/cancellation/CancellationWorker.java)交替处理多个批次，按批次汇总进度并补偿中断任务。重复查询已成功的退款时仍核对买家和账号状态，直接返回原结果。
- **数据完整性由业务校验和巡检共同保障。** 数据库不声明物理外键，服务层校验资源归属与父子关系，[SQL 巡检](tests/sql/)核对业务不变量和孤儿记录。

## 快速开始

### 环境要求

- Windows 下的 PowerShell 7（`pwsh`）
- JDK 23
- Maven 3.9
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

### 生成接口规范

首次克隆后，运行全仓测试前先执行以下命令。[接口契约测试](src/test/java/com/limitactivitysystem/support/ReleaseApiContractTest.java)会根据控制器和 DTO 约束在本地生成 OpenAPI 规范。该文件由 Git 忽略，后续测试会用它检查接口变化。

```powershell
mvn -B '-Dtest=ReleaseApiContractTest' '-Drelease.api.export=true' test
```

### 运行全仓与真实故障测试

下面的全仓测试会暂停隔离环境中的应用实例，并对 Redis、RabbitMQ 执行真实停启。请先确认 `$run` 指向本次创建的实验目录。

```powershell
. ./tests/system/common.ps1
$lab = Open-Lab $run
Lab-Compose $lab @('stop', 'app-a', 'app-b')

try {
  pwsh -NoProfile -File tests/system/run-native.ps1 -RunDirectory $run -SourceCommit $sourceCommit -RealOutages -MavenCommand 'mvn' -JavaHome $env:JAVA_HOME
} finally {
  Lab-Compose $lab @('start', 'app-a', 'app-b')
}
```

### 验证入口

| 验证内容 | 仓库入口 |
| --- | --- |
| 负载与业务结果 | [压测场景](tests/load/scenarios/) · [单轮执行](tests/load/run-round.ps1) · [业务断言](tests/load/assert-round.ps1) |
| 消息与调度 | [RabbitMQ 可靠性测试](src/test/java/com/limitactivitysystem/messaging/integration/RabbitMqOutboxReliabilityMySqlIntegrationTest.java) · [调度隔离测试](src/test/java/com/limitactivitysystem/observability/SchedulerIsolationTest.java) |
| 取消与退款 | [取消集成测试](src/test/java/com/limitactivitysystem/activity/integration/CancellationMySqlIntegrationTest.java) · [故障实验](tests/system/run-faults.ps1) |

**压测和故障实验会重置测试数据。** 使用 [start-lab.ps1](tests/system/start-lab.ps1) 分别创建 Day 27 压测环境和 Day 28 故障环境，避免复用 Day 30 演示目录或开发库。进程退出实验还需按本机环境配置[故障探针](tests/system/run-crash-probe.ps1)使用的 JDK 路径和测试类路径。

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
- 当前 Compose 以单机部署为目标，不提供跨机器高可用或零 RPO，也不能据此推导生产 SLA。
- 50 VU 核心交易整体 P95 尚未低于 1 秒。过载时会主动拒绝部分请求，恢复期仍有延迟波动。万票取消为单轮容量验证，仍有数据库锁等待和消息积压。
- 阶段 7 的故障降级、就绪路由与停机验证，以及阶段 8 的发布、回退和恢复验收尚未开展。
- 已执行旧版 V2 迁移的数据库可能存在 checksum 不匹配。升级前应备份并审核迁移状态，不要自动执行 Flyway `repair` 或清空旧库。
