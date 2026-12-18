# 限量活动预约与订单系统（LAS）

面向讲座、演唱会、赛事等限量活动的 Java 后端项目。系统覆盖免费预约、付费票务、赠票、周边商品、订单售后、活动改期与取消，重点演练并发下的库存一致性、幂等处理和异步任务恢复。

本项目采用模块化单体架构，支付、退款与商品履约均为模拟流程，不连接真实资金或物流平台。

**截至 2026-12-18，已完成阶段 0～6，阶段 7 尚未开始。** 阶段 6 最终测试快照 `5dd40c0` 通过 474 项专项回归测试，无跳过。核心交易在 50 个虚拟用户并发下的整体 P95 仍高于 1 秒。详见[优化进度与实测](#优化进度与实测)。

## 导航

- [项目简介](#项目简介)
- [功能范围](#功能范围)
- [优化进度与实测](#优化进度与实测)
- [架构与技术栈](#架构与技术栈)
- [核心设计](#核心设计)
- [快速开始](#快速开始)
- [演示与测试](#演示与测试)
- [复核优化结果](#复核优化结果)
- [文档索引](#文档索引)
- [目录结构](#目录结构)
- [已知限制](#已知限制)

## 项目简介

活动发布者可以管理活动、场次、票务和商品。普通用户可以免费预约、购票、退款、购买商品和申请售后。

系统通过数据库事务和约束防止库存超卖、座位重复售出和账号超购。重复支付或退款只能产生一次业务效果，订单、票据、库存与退款记录可通过 SQL 交叉核对。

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

## 优化进度与实测

| 阶段与验收记录 | 已验证的变化 |
| --- | --- |
| [0 · 测量基线](qa/reports/stage0-acceptance.md) | 分开统计实际成交、业务拒绝、容量拒绝和技术错误，逐轮对账 |
| [1 · 商品可见性](qa/reports/stage1-acceptance.md) | 整场活动取消后，两个实例均停止展示和销售关联商品。取消单个场次不会下架整个活动的商品 |
| [2 · 票务支付](qa/reports/stage2-retest.md) / [3 · 免费预约](qa/reports/stage3-acceptance.md) | 缩短支付持锁时间，发布时预建预约名额，减少热点写入。见[联合复验](qa/reports/stage23-retest.md) |
| [4 · 交易准入](qa/reports/stage4-retest.md) | 在支付写事务前限制并发。双实例混合压测中过载成交约 30 TPS，容量拒绝 P95 为 13～17 ms，部分轮次仍有波动 |
| [5 · 商品与缓存](qa/reports/stage5-acceptance.md) | 商品支付成功 P95 降低 15.77%，匿名和 JWT 持续热读 P95 分别降低 30.64% 和 5.50% |
| [6 · 后台任务与退款](qa/reports/stage6-acceptance.md) | 百票取消从受理到全部消费生效的耗时缩短 78.64%，千票取消至最后退款的耗时缩短 80.33%。四项故障恢复实验通过 |

上述压测在单机隔离环境运行，两个应用实例各分配 1.5 CPU、1 GiB 内存和 10 个数据库连接。阶段 5、6 的百分比按各自报告中的五对新旧版本逐对计算，再取中位数。

### 前台交易

[阶段 6 前台复测](qa/reports/stage6-foreground.json)中，S04 限购场景在 100 个虚拟用户（VU）下连续五轮均有 100 笔成交和 100 次限购拒绝，技术错误、容量拒绝和对账差异均为零。[Day 27 报告](qa/reports/day27-load-report.md)中的 19% 技术错误率属于早期版本。

下表为 50 VU 下五轮**整体请求 P95 的中位数**，包含业务拒绝。S01～S04 使用阶段 6 快照 `1d7a9c1`，S07 使用优化退款重放后的[最终复测](qa/reports/stage6-replay.json)。

| S01 免费预约 | S02 票务支付 | S03 同座竞争 | S04 限购（100 账号） | S07 重复支付与退款 |
| ---: | ---: | ---: | ---: | ---: |
| 1,225 ms | 1,974 ms | 1,750 ms | 2,159 ms | 1,292 ms |

### 批量取消与故障恢复

[最终构建单轮实测](qa/reports/stage6-seal.json)中，预置已支付订单后取消万票活动，最后一笔退款用时 496.902 秒，全部相关消费生效用时 523.246 秒，另耗 22.705 秒完成对账。同期提交的 5 票小活动用时 2.234 秒。两场合计退款 10,005 次，20,012 条消息均一次发布成功，数据库新增死锁为零。

故障实验覆盖发布确认后退出、消费提交后未确认即退出、死信修复重放和取消任务租约接管。验收同时核对退款、通知和消费记录，避免仅凭 Outbox 的 `SENT` 状态判断业务已完成。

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

- **预约与购票的扣减时点不同。** 免费预约成功即占名额。票单创建不预占库存，支付时由 MySQL 在同一事务内校验限购、扣库存、分配座位、出票并更新订单。各路径遵循[统一锁顺序](docs/locking.md)。
- **支付排队不占用写事务连接。** 按账号限频、按场次和实例限制并发。收到 `429 RATE_LIMITED` 或 `503 CAPACITY_REJECTED` 时，客户端按 `Retry-After` 退避并查询原订单，详见[支付接口](docs/api/ticket-payments.md)。
- **公开读取保留数据库校验。** 活动和商品支持游标分页，商品按页核对缓存版本，座位布局按场次批量查询。商品详情命中缓存也要核验活动归属和可见性。Redis 故障时限制回源并发，恢复后重试持久化的失效任务。
- **消息允许重复投递。** 发布、过期扫描、缓存补偿与取消退款分开调度。发布任务按空闲槽位领取事件，写回前核对租约和令牌。消费者按事件 ID 和消费者名称去重。
- **取消退款逐项提交。** 后台交替处理多个批次，按批次汇总进度并补偿中断任务。重复查询已成功的退款时仍核对买家和账号状态，直接返回原结果。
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

本轮 `.env` 和随机凭据保存在实验目录中，不要提交或分享。常规部署配置与旧数据库升级注意事项见[部署手册](docs/deployment.md)。

## 演示与测试

### 运行业务演示

```powershell
pwsh -NoProfile -File tests/release/run-demo.ps1 -RunDirectory $run
```

演示通过 HTTP 创建本轮账号和业务数据，覆盖预约、票务、赠票、周边商品、部分售后、改期及取消等流程，并运行 SQL 不变量检查。详细步骤见[演示手册](docs/demo.md)。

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

### 复核优化结果

阶段 6 的 474 项是指定范围的回归测试。可从[最终测试记录](qa/reports/stage6-seal.json)查看测试类、故障恢复结果和三档取消时序。历史全仓验收另见 [Day 30 验收报告](qa/reports/day30-final-acceptance.md)与[验收矩阵](qa/reports/day30-at-matrix.md)。

**压测和故障实验会重置测试数据。** 请按[隔离环境指南](qa/guides/day27-day28-validation.md)分别创建 Day 27 压测环境和 Day 28 故障环境，避免复用上面的 Day 30 演示目录或开发库。原始证据保存在 Git 忽略的 `qa/verification/` 中，仓库内的报告与汇总数据可直接阅读。

| 验证内容 | 入口 |
| --- | --- |
| 压测口径、成交与错误分类 | [测量指南](qa/guides/stage0-measurement.md) · [场景脚本](tests/load/scenarios/) · [业务断言](tests/load/assert-round.ps1) |
| 新旧版本配对比较 | [负载执行](qa/tools/stage2-load.ps1) · [配对汇总](qa/tools/paired-burst.py) |
| 千票与万票取消 | [扩容实验](qa/tools/cancel-scale.ps1) · [时序核对](qa/tools/cancel-timeline.sql) · [结果汇总](qa/tools/cancel-review.py) |
| Redis、RabbitMQ 和进程故障 | [故障实验脚本](tests/system/run-faults.ps1) · [阶段 6 验收](qa/reports/stage6-acceptance.md) |

## 文档索引

- **优化与验收**　[问题分析](docs/optimization-review.md) · [分阶段计划](docs/optimization-plan.md) · [最新验收](qa/reports/stage6-acceptance.md) · [QA 归档说明](qa/README.md)
- **业务与设计**　[需求基线](docs/requirements.md) · [架构说明](docs/architecture.md) · [数据库 Schema](docs/schema.md) · [锁顺序](docs/locking.md) · [状态机](docs/state-machines.md)
- **接口**　[OpenAPI 规范](docs/api/openapi.yaml) · [API 索引](docs/api/README.md) · [Apifox/Postman 集合](tests/acceptance/apifox-collection.json)
- **部署与运维**　[部署手册](docs/deployment.md) · [运行手册](docs/runbook.md) · [备份与恢复](docs/operations.md) · [可观测性](docs/observability.md)
- **历史验收**　[压力测试](qa/reports/day27-load-report.md) · [可靠性测试](qa/reports/day28-reliability-report.md) · [缺陷闭环](qa/reports/day29-defect-closure.md) · [Day 30 验收](qa/reports/day30-final-acceptance.md)

## 目录结构

```text
src/main/java/       业务模块与基础设施实现
src/main/resources/  配置、Flyway 数据库迁移
src/test/java/       单元测试与集成测试
tests/               验收、并发、负载、故障和系统测试工具
deploy/              Dockerfile、Compose、镜像锁与部署脚本
docs/                需求、架构、API、部署和运维文档
qa/reports/          分阶段验收报告、配对数据及历史测试记录
qa/tools/            负载执行、数据核对和结果汇总工具
qa/guides/           测试执行与验证指南
qa/verification/     本地运行生成的测试证据（Git 忽略）
```

## 已知限制

- 支付、退款、物流和退货验收为模拟流程，不接入真实支付、仓储、快递、短信或入场核销。
- 当前 Compose 以单机部署为目标，不提供跨机器高可用或零 RPO，也不能据此推导生产 SLA。
- 50 VU 核心交易整体 P95 尚未低于 1 秒。过载时会主动拒绝部分请求，恢复期仍有延迟波动。万票取消为单轮容量验证，仍有数据库锁等待和消息积压。
- [后续计划](docs/optimization-plan.md)包括阶段 7 的故障降级、就绪路由与停机验证，以及阶段 8 的发布、回退和恢复验收。
- 已执行旧版 V2 迁移的数据库可能存在 checksum 不匹配。升级前应备份并审核迁移状态，不要自动执行 Flyway `repair` 或清空旧库。
