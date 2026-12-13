# distributed-scheduler

基于 `Java 17 + Spring Boot 3.3 + MySQL 8 + Flyway + Redis + RabbitMQ + Netty + WebSocket + Prometheus` 的无状态分布式任务调度与分片执行平台。

采用 **MySQL 8 `FOR UPDATE SKIP LOCKED` + Netty `HashedWheelTimer` 时间轮** 驱动多调度节点并行无阻塞调度，配合 **Transactional Outbox 本地事务发件箱、三级固定 TTL 死信重试队列、消费端 CAS 幂等抢占、执行租约心跳续期、Netty 长度头帧协议与多 Core 故障切换、Redis Pub/Sub 跨节点 WebSocket 广播**，实现高可靠、可观测、可水平扩展的分布式任务调度闭环。

---

## 核心架构与生产特性

- **无状态双活调度引擎 (`scheduler-core`)**
  - 使用 Spring `CronExpression` 预计算 `next_trigger_time`，MySQL 8 `FOR UPDATE SKIP LOCKED` 分批无阻塞预读，多 Core 实例真正并行分摊吞吐；
  - 同一本地事务内推进 `job_info.next_trigger_time`、批量落库分片 `job_log(WAITING)` 与 `job_outbox(INIT)`，提交后由 `HashedWheelTimer` 准点触发，消除窗口期丢单。
- **可靠投递与零丢失重试**
  - 开启 RabbitMQ `publisher-confirm-type=correlated` + `mandatory=true` + `ReturnsCallback`：仅在 Broker `ACK` 且未被退回时才标记 Outbox `SENT`，彻底防止不可路由消息静默丢失；
  - `OutboxRelayService` 基于 `FOR UPDATE SKIP LOCKED` 批量补偿未确认消息（指数退避，超限转 `DEAD` 告警）；
  - 失败重试采用 **三级固定 Queue TTL 死信队列（`5s / 15s / 60s`）** 根治 Per-Message TTL 队头阻塞，且 Worker 重试同样通过本地事务写 `job_log + job_outbox`，即使 MQ 抖动或 Worker 宕机也能由 Core 自动补偿接管。
- **业务分组路由与消费端可靠性 (`scheduler-worker`)**
  - 支持按 `app_name`（默认 `default`）隔离路由队列与重试队列，异构业务 Worker 互不串台；
  - 消费端基于 `WHERE id = ? AND status = WAITING AND attempt = ?` 的 CAS 抢占，防重复消费与陈旧重试 ABA 竞态；
  - 独立业务线程池隔离超时中断（`TIMEOUT_KILLED`）；执行期定期批量续约 `job_log.heartbeat_time_ms`，确保 `timeout = 0`（不限超时）长任务不被误杀，同时在 Worker `kill -9` 后快速回收；
  - `SmartLifecycle(Integer.MAX_VALUE)` 优雅停机：停拉 MQ → Redis ZSET 主动摘除心跳 → 等待在途任务排空 → 超时标记 `ABORTED`。
- **Netty 长连接回执与多 Core 监控广播**
  - 双端 `LengthFieldBasedFrameDecoder` / `LengthFieldPrepender` 4 字节长度头 + UTF-8 JSON 帧，消除粘包半包；
  - 客户端支持逗号分隔的多 Core 地址列表故障切换（`scheduler.callback.endpoints`）、指数退避重连、高低水位线背压与分级降级（优先保 `FINAL` 帧）；
  - 服务端通过 Redis Pub/Sub（`scheduler:ws:broadcast`）将回执广播至全部 Core 节点，再推送至 `/topic/job-result`。
- **运维治理与可观测性 (`scheduler-admin` + Actuator)**
  - Flyway 版本化数据库迁移（`V1__init_schema.sql`、`V2__production_hardening.sql`）；
  - `DataRetentionCleaner` 分批清理过期终态 `job_log` / `job_outbox`，防止表无限膨胀；
  - 统一 `ApiResponse<T>` 契约、`GlobalExceptionHandler` 与恒定时间比较的 `X-API-Key` / `Bearer` 鉴权；
  - 手动触发（`POST /api/jobs/{id}/trigger`）直接写入独立分片日志与 Outbox，支持停用态试跑且不破坏原有 Cron 周期；
  - 实时在线执行器视图（`GET /api/workers`）直接聚合 Redis ZSET 心跳注册表；
  - 三端统一暴露 `/actuator/health`（含 liveness/readiness 探针）与 `/actuator/prometheus` 业务指标。

---

## 模块结构

| 模块 | 职责 |
| :--- | :--- |
| `scheduler-common` | 公共常量（状态机、路由规范 `SchedulerRouting`、Redis Key）、DTO（`JobMessage`、`CallbackFrame`、`ApiResponse`、`WorkerNodeInfo`）、Flyway 迁移脚本 |
| `scheduler-api` | `JobHandler`、`JobContext`、`JobContextHolder`（支持任务执行中实时 `reportProgress`） |
| `scheduler-core` | 时间轮调度引擎、Transactional Outbox & `SKIP LOCKED` 补偿、`ZombieJobReaper`、数据归档清理、Netty 服务端与 Redis Pub/Sub WebSocket 广播 |
| `scheduler-worker` | 分组队列消费、CAS 幂等与超时隔离、执行期心跳续约、Outbox 级联重试、Redis ZSET 注册、优雅停机与多 Core 容灾 Netty 客户端 |
| `scheduler-admin` | 任务 CRUD、独立手动触发、执行日志分页查询、在线 Worker 观测、统一异常处理与 API Key 鉴权 |

---

## 快速开始

### 1. 仅启动中间件（本地开发推荐）

```bash
docker compose up -d mysql redis rabbitmq
```

随后按需启动本地模块（所有配置均支持通过环境变量覆盖，见 `.env.example`）：
- `scheduler-core`（默认端口 `8081`，Netty 回调端口 `19090`，启动时自动运行 Flyway 迁移）
- `scheduler-worker`（默认端口 `8082`，可通过 `SCHEDULER_WORKER_APP_NAME` / `SCHEDULER_WORKER_ID` 多开）
- `scheduler-admin`（默认端口 `8080`）

### 2. 一键拉起全套容器集群（双 Core + Worker + Admin + 中间件）

```bash
docker compose --profile app up -d --build
```

### 3. 运行构建与测试

```bash
mvn clean test
```

> 注：`RealMiddlewareIntegrationIT` 使用 Testcontainers 启动真实 MySQL 8.4 与 RabbitMQ 3.13 容器验证 `FOR UPDATE SKIP LOCKED` 与三级重试无队头阻塞；无 Docker 环境时自动跳过，其余模块单元测试基于 H2 与本地 Netty 回路完整执行。

---

## Admin REST API 速览

所有 `/api/**` 接口默认校验请求头 `X-API-Key: <key>`（或 `Authorization: Bearer <key>`，可通过 `SCHEDULER_ADMIN_AUTH_ENABLED=false` 在本地关闭），统一返回 `ApiResponse<T>`：

- `POST /api/jobs` — 创建任务（支持 `appName`、`shardTotal`、`misfireStrategy`、`retryCount`、`timeout`）
- `GET /api/jobs?appName=default` — 查询任务列表
- `PUT /api/jobs/{id}/status?status=0|1` — 启停任务
- `PUT /api/jobs/{id}/cron?cron=...` — 更新 6 位 Spring Cron 表达式
- `PUT /api/jobs/{id}/basic` — 更新任务基础配置与分组
- `POST /api/jobs/{id}/trigger` — 独立手动触发一次（不改写原 Cron 周期）
- `DELETE /api/jobs/{id}` — 删除任务
- `GET /api/job-logs?jobId=&appName=&status=&page=1&size=20` — 分页查询执行日志
- `GET /api/workers?appName=` — 查询 Redis ZSET 中的在线 Worker 节点

---

## 监控与可观测性

- **WebSocket 实时监控**：端点 `/ws/scheduler`，订阅 `/topic/job-result`（多 Core 集群经 Redis Pub/Sub 自动同步）
- **健康检查**：`GET /actuator/health`、`GET /actuator/health/liveness`、`GET /actuator/health/readiness`
- **Prometheus 指标**：`GET /actuator/prometheus`
  - Core：`scheduler.dispatch.total`、`scheduler.dispatch.trigger_lag_ms`、`scheduler.producer.acked.total`、`scheduler.producer.unroutable.total`、`scheduler.outbox.relayed.total`、`scheduler.outbox.dead.total`、`scheduler.zombie.reaped.running.total`、`scheduler.retention.deleted.logs.total`
  - Worker：`scheduler.worker.inflight`、`scheduler.worker.exec.total`、`scheduler.worker.exec.duration`、`scheduler.netty.buffered`、`scheduler.netty.dropped.non_final.total`
