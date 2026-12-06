# PulseFlow Testing

本地 Agent → Java → MySQL Trace 可视化：从仓库根目录执行 `./testing/observability/run.ps1 start`，再执行 `./testing/observability/run.ps1 verify`，打开 [Jaeger](http://localhost:16686)。关闭及安全清理见 [Windows 本地追踪指南](../docs/agent/jaeger-local-tracing.md)。原有测试命令不启用 Jaeger。

`testing/` 是开发者主动执行的专项验收工具集，不重复 GitHub Actions 的快速回归。它保留完整业务 Replay、最终状态 Validator、受控并发、Campaign/Attribution 验证和 k6 性能测试。

## 职责边界

### GitHub CI 自动负责

- Backend：在 `pulseflow/` 执行 `mvn clean verify`，覆盖 Unit、Integration、Testcontainers 和 Flyway Migration。
- Frontend：在 `pulseflow-web/` 执行 `npm ci`、`npm run typecheck`、`npm run lint`、`npm run test` 和 `npm run build`。


### `testing/` 手工专项负责

- Functional Replay 与最终业务状态 Validator；
- Deterministic Dataset Generator、重放证据和受控并发正确性；
- Campaign、Frequency Control、Delivery、Attribution、Compensation 验证；
- k6 Smoke、Load、Stress 性能测试。

Maven/JUnit 测试继续留在 `pulseflow/**/src/test`。本地需要 Maven 验证时直接执行：

```powershell
cd pulseflow
mvn clean verify
```

## 目录

```text
testing/
├── README.md
├── .env.test.example
├── .gitignore
├── common.ps1
├── docker-compose.test.yml
├── run-all.ps1
├── functional/
│   ├── generate.py
│   ├── replay.py
│   ├── validate.py
│   ├── ownership.json       # Functional 测试所有权目录
│   ├── state.py             # MySQL/Redis pre-clean、post-clean、核对
│   ├── campaign-fixture.sql
│   └── run.ps1
├── performance/
│   ├── event.js
│   ├── performance.js
│   └── run.ps1
├── data/
│   ├── ai/
│   ├── fixtures/
│   └── generated/          # 运行时生成，已忽略
└── reports/                # 运行时报告，已忽略
```

架构边界决策见 [`docs/adr/ADR-004-functional-replay-and-performance-boundaries.md`](../docs/adr/ADR-004-functional-replay-and-performance-boundaries.md)。

## 前置条件

Functional 需要运行中的 PulseFlow、Kafka、MySQL 和 Redis。可以先启动隔离依赖：

```powershell
docker compose -f .\testing\docker-compose.test.yml -p pulseflow-test up -d
```

应用默认连接测试数据库 `pulseflow_test`、MySQL `13306`、Redis `16379` 和 Kafka `19092`；完整环境变量见 [`.env.test.example`](.env.test.example)。脚本默认只允许 loopback URL 和测试数据库。

营销 CLICK 验收需要后端与 Replay 进程配置相同的 `PULSEFLOW_EVENTS_TRUSTED_SOURCE_TOKEN`（至少 32 字符，仅测试用服务端令牌）。未配置时事件仍会接收，但不会成为可信营销点击。`campaign-fixture.sql` 只准备任务发送结果的旧 CLI 合同 fixture，不再预插入 `click_event`。不预置发送成功与点击事实的完整端到端验收见 `MarketingClickPipelineIT.decisionSendClickPurchaseSummaryAndAgentCompleteTheEntireRealPipeline`，迁移、补偿与历史数据说明见 [营销点击链路](../docs/marketing-click-pipeline.md)。

## Functional Replay

```powershell
.\testing\functional\run.ps1 `
  -Scale small `
  -BaseUrl http://localhost:18080 `
  -RebaseEventTime
```

默认覆盖 fixture、normal、duplicate、out-of-order、late、invalid、hot-user、concurrency 和 campaign。单独运行时可使用 `-Scenario normal`、`-Scenario edge`、`-Scenario concurrency` 或 `-Scenario campaign`。

`generate.py` 使用固定 seed 生成测试事件。`replay.py` 负责 HTTP 回放、到达顺序、受控并发、事件时间调整和记录。`validate.py` 校验 MySQL 事实和指标、Redis 窗口值、Campaign、频控、触达、归因和补偿。

Functional runner 会在每个场景开始前按 `ownership.json` 清理测试数据，并在场景和整个运行结束时再次清理。清理范围为 `pf-*` 事件、测试用户、`PF_TEST_*` Campaign 及其派生记录，以及相应的 Redis 窗口、频控和延迟状态。reset 先等待测试 Kafka consumer group 排空旧 backlog，再做有界的清理和复核。使用 `-KeepTestData` 可保留本轮数据，下次运行前仍会清理。`testing/functional/state.py --mode verify` 可独立核对测试数据。

Replay 默认串行以保留到达顺序。`concurrency` 和 `hot-user` 通过 `-Concurrency 8`（或更大值）验证事件幂等与小时指标原子累加。

没有运行中的应用时可以使用 dry run：

```powershell
.\testing\functional\run.ps1 `
  -Scenario normal `
  -Scale small `
  -BaseUrl http://localhost:18080 `
  -DryRun
```

Dry run 的 `NOT_RUN` 表示仅检查数据生成、场景编排和报告结构。Campaign 场景继续使用 [`campaign-fixture.sql`](functional/campaign-fixture.sql)。核对窗口和缓存时，在隔离测试库为样本建立 `user_profile` 账号，回放后依次执行日任务和窗口任务，再用 `validate.py --jobs-triggered` 核验。默认回放在报告里标明未触发的定时任务。

需要在失败后保留 MySQL/Redis 运行态数据时：

```powershell
.\testing\functional\run.ps1 -Scenario campaign -KeepTestData
```

`-KeepTestData` 只跳过本轮 post-clean 和 final-clean；pre-clean 仍然执行，避免上一轮中断污染本轮。

## Performance k6

三个场景由同一个 `performance.js` 实现，通过 `SCENARIO=smoke|load|stress` 选择配置；`event.js` 保留事件 payload 生成逻辑。接口保持不变：

```powershell
.\testing\performance\run.ps1 `
  -Scenario smoke `
  -BaseUrl http://localhost:18080

.\testing\performance\run.ps1 `
  -Scenario load `
  -BaseUrl http://localhost:18080

.\testing\performance\run.ps1 `
  -Scenario stress `
  -BaseUrl http://localhost:18080 `
  -AllowStress
```

Smoke 使用少量 VU 和短时长，阈值为错误率 `<5%`、P95 `<1000 ms`、P99 `<2000 ms`；Load 保留 `10 → 50 → 100 → 200 → 0`；Stress 保留 `50 → 100 → 250 → 500 → 0`，阈值为错误率 `<20%`、P95 `<3000 ms`、P99 `<5000 ms`。Stress 没有 `-AllowStress` 时会拒绝执行并返回 `NOT_RUN`，防止误压目标环境。

k6 只判断 HTTP/API 接入、错误率、吞吐和延迟，不调用 Functional Validator，也不判断 MySQL、Redis 或 Campaign 最终业务状态。报告包含 `performance-report.md`、`performance-report.json` 和 `k6-summary.json`。


AI 数据集静态完整性检查由 CI 自动执行；本地也可以从仓库根目录运行：

```powershell
```

该检查验证 JSONL 格式、manifest 与 SHA-256、case 数量、case ID 唯一、required categories、required fields 以及 overlong case 合法性，不启动应用或调用 Provider。


```powershell
$env:PULSEFLOW_TOKEN = '<test-token>'
  --base-url http://localhost:18080 `
  --pii-enabled
```

它保留 loopback 安全限制、token/auth、PII enabled、HTTP status expectation、DSL/parser response shape、failure report、duration、case ID 和 category。API Evaluation 不提供离线模式；没有 token 或应用不可达时不会把数据集检查伪装成通过。

## 报告与状态

报告写入 `testing/reports/<run-id>/`，由 `testing/.gitignore` 忽略。单独运行时优先阅读 `functional/functional-report.md` 或 `performance/performance-report.md`；需要 Debug 时再查看场景目录中的 `summary.json`、`failures.json`、`replay-results.jsonl` 和 `k6-summary.json`。

- `PASS`：适用断言全部通过；
- `FAIL`：已执行但至少一项断言失败，或请求/依赖发生错误；
- `NOT_RUN`：依赖、调度任务、显式安全门或当前能力不满足，不能当作 PASS。

需要同时运行两条手工主线时：

```powershell
.\testing\run-all.ps1 `
  -Scale small `
  -BaseUrl http://localhost:18080 `
  -Performance smoke
```

`run-all.ps1` 只负责创建 RunId、编排 Functional/Performance、读取两边最终状态并生成简洁的 `run-all-report.json` 与 `run-all-report.md`。详细场景、失败原因和业务校验仍由各自报告负责。

V9 移除 delivery_record；validator/cleanup 使用 delivery_task，升级与部署前提见 [合并设计](../docs/delivery-task-consolidation.md)。
