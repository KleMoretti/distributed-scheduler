# Distributed-Scheduler 高并发基准压测与容灾演练报告

> 本文档记录 `distributed-scheduler` 在真实 Docker 中间件（MySQL 8.4 + Redis 7.4 + RabbitMQ 3.13）与双活多节点集群（2 Core + 2 Worker）下的端到端实测基准数据、瓶颈定位与故障演练结果，所有数据均来自实测数据库事实表（`job_log` / `job_outbox`）与 `/actuator/prometheus` 指标快照。

---

## 一、 测试环境与集群拓扑

| 维度 | 配置详情 |
| :--- | :--- |
| **宿主机 CPU / 内存** | Intel Core i7-13700H（14C/20T），15.6 GB RAM，Windows 11（Build 26300） |
| **Docker 环境** | Docker Engine `29.9.3`（Docker Desktop / WSL2，20 vCPU / 7.57 GiB RAM） |
| **Java / Spring Boot** | JDK 21.0.4 运行（编译目标 Java 17），Spring Boot `3.3.5` |
| **中间件容器** | `mysql:8.4`（默认配置，`innodb_flush_log_at_trx_commit=1`，Flyway 自动迁移 `V1 + V2`）<br>`redis:7.4-alpine`、`rabbitmq:3.13-management` |
| **应用集群拓扑** | `2 × scheduler-core`（`-Xms256m -Xmx512m`，HTTP `18081/18091`，Netty `19090/19091`）<br>`2 × scheduler-worker`（`-Xms256m -Xmx512m`，HTTP `18082/18083`，多 Core Netty 容灾端点互为主备） |
| **压测口径说明** | 业务执行器使用内置 `emailJob`（日志级别调为 `WARN` 以排除控制台磁盘 I/O 干扰），任务 Cron 设为单周期不重复触发，确保 `missed == 0` 与 `duplicates == 0` 的统计严格可核验；正式压测前执行 300 任务预热 JIT 与连接池。 |

---

## 二、 核心压测结果汇总

| 压测场景 | 规模与配置 | 成功率 | 重复执行 | 漏调 | 端到端吞吐 | 端到端触发延迟 (`start_time_ms - trigger_time`) | 双 Core 分摊 (`core-1 / core-2`) | 双 Worker 分摊 (`w1 / w2`) | Netty 回执丢帧 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **场景 1：万级任务 60s 密集稳态** | 10,000 任务（9,000×1 + 1,000×2 = **11,000 分片**），默认配置 | **11,000 / 11,000<br>(100.00%)** | **0** | **0** | `180.58 shards/s`<br>（匹配 60s 均匀到期速率） | Min: `2 ms`<br>**P50: `67.0 ms`**<br>Mean: `137.8 ms`<br>**P95: `735.1 ms`**<br>**P99: `988.1 ms`**<br>Max: `1,255 ms` | `4,156 / 6,844`<br>（Broker ACK 100%，Outbox Relay `0`） | `5,506 / 5,494`<br>（均值执行 `7.60 ms`） | **0**<br>（实收 `11,000` 帧） |
| **场景 2A：万级瞬时洪峰（默认参数）** | 10,000 任务同时刻到期<br>`batch=500, interval=1000ms, concurrency=4..16, prefetch=2` | **10,000 / 10,000<br>(100.00%)** | **0** | **0** | **`332.71 shards/s`**<br>（执行跨度 `30.06s`） | P50: `1,272 ms`<br>P95: `3,538 ms`<br>P99: `4,396 ms`<br>Max: `4,660 ms` | **`5,000 / 5,000`**<br>（精确 50/50 无锁分摊，Relay `0`） | `5,022 / 4,978`<br>（均值执行 `8.71 ms`） | **0**<br>（实收 `10,000` 帧） |
| **场景 2B：万级瞬时洪峰（高吞吐调优）** | 10,000 任务同时刻到期<br>`interval=200ms, concurrency=16..32, prefetch=16, dbPool=32` | **10,000 / 10,000<br>(100.00%)** | **0** | **0** | **`426.58 shards/s`**<br>（执行跨度 `23.44s`，较默认 `+28.2%`） | P50: `1,569 ms`<br>P95: `8,369 ms`<br>P99: `9,467 ms`<br>Max: `9,805 ms` | `5,000 / 5,000`<br>（触发 `435` 次 Outbox Relay，CAS 全部幂等拦截） | `4,991 / 5,009`<br>（均值执行 `8.29 ms`） | **0**<br>（实收 `10,000` 帧） |
| **场景 3A：中途 Worker 强杀 (`kill -9`)** | 5,000 任务洪峰，完成 `1,543` 时强杀 `worker-2` | `4,993` SUCCESS<br>`7` ABORTED | **0** | **0 僵尸残留** | `447.00 shards/s` | — | `2,500 / 2,500` | `4,210 / 790` | 0 异常 |
| **场景 3B：中途 Worker 优雅停机容灾** | 5,000 任务洪峰，完成 `1,635` 时 `POST /actuator/shutdown` 停 `worker-2` | **5,000 / 5,000<br>(100.00%)** | **0** | **0** | **`414.66 shards/s`**<br>（执行跨度 `12.06s`） | — | `2,500 / 2,500` | `4,041 / 959` | **0**<br>（实收 `5,000` 帧） |

---

## 三、 架构可靠性机制实测验证

### 1. 无状态双活与 `FOR UPDATE SKIP LOCKED`
- 在 10,000 任务同时刻到期的洪峰争抢下（场景 2A / 2B），`core-1` 与 `core-2` 通过 MySQL 8 原生 `SELECT ... LIMIT 500 FOR UPDATE SKIP LOCKED` 无阻塞分批认领，均实现 **`5,000 / 5,000` 均衡分摊**，无行锁等待死锁、无重复派发。

### 2. Transactional Outbox 补偿 + 消费端 CAS 幂等协同
- 场景 2B 极限写入竞争下，有 `435` 条记录（`core-1: 200`、`core-2: 235`）因异步 `markSent()` 回写超过 5s 宽限期，被 `OutboxRelayService` 自动补偿重投（总 Broker ACK `10,435` 次）。
- Worker 消费端凭借 `UPDATE job_log SET status = 1 ... WHERE id = ? AND status = 0 AND attempt = ?` CAS 抢占，**精准拦截全部 `435` 条重复消息**（日志打印 `Skip duplicate or already-claimed job`），最终实现严格 **Exactly-Once（10,000 / 10,000，0 重复、0 死信）**。

### 3. 优雅停机 vs 强杀崩溃双路径故障演练
- **优雅停机（场景 3B）**：
  - 停机前 Redis ZSET（`scheduler:workers:zset`）在线节点：`[default|worker-1|127.0.0.1:18082, default|worker-2|127.0.0.1:18083]`；
  - 向 `worker-2` 触发关闭后，`WorkerGracefulShutdownLifecycle`（最高优先级 Phase `Integer.MAX_VALUE`）按序执行：标记 draining 并将新到达消息 `NACK(requeue=true)` → 停止 RabbitMQ 监听容器 → 立即从 Redis ZSET `ZREM` 摘除自身（停机后 ZSET 仅剩 `worker-1`） → 排空全部在途任务后以 `exit_code=0` 退出（总耗时 `3.08s`）；
  - 剩余队列由 `worker-1` 无缝接管，最终 **`5,000 / 5,000`（100.00%）成功、`0 ABORTED`、`0` 重复**。
- **硬宕机强杀（场景 3A）**：
  - 进程被直接终止时，正在执行的 `7` 个在途任务停留在 `RUNNING`；`ZombieJobReaper` 在租约窗口过期后自动识别并收敛为 `ABORTED`（若配置 `retry_count > 0` 则自动重派），无永久僵尸任务残留，其余 `4,210` 个任务由存活节点完整承接。

### 4. Netty 长连接与零丢帧回执
- 全场景累计回传 `36,000+` 条 `FINAL` 回调帧，双 Core 累计接收数与数据库终态日志严格 1:1 对应，高低水位线背压与 `LengthFieldBasedFrameDecoder` 帧编解码全程 **0 粘包错误、0 丢帧**。

---

## 四、 性能瓶颈分析与演进方向

在当前单机 Docker（WSL2 虚拟磁盘）+ MySQL 8.4 默认刷盘策略（`innodb_flush_log_at_trx_commit=1`）下，实测端到端峰值吞吐收敛在 **`427–447 shards/s`**，核心瓶颈位于 **单机 MySQL 同步事务 fsync IOPS**：

1. **每分片 3 次独立单行事务提交**：除 `OutboxService` 预读阶段的 `batchInsert` 外，单次任务执行仍触发 `JobProducer.markSent`（1 次 UPDATE）+ `JobExecutor` CAS 抢占（1 次 UPDATE）+ `JobExecutor` 终态落库（1 次 UPDATE），按 ~1,300–1,500 fsync trx/s 计算恰好对应 ~430–450 shards/s。
2. **可扩展优化方向**：
   - Core 端对 Broker Confirm ACK 做微批聚合（如 50ms / 100 条 `batchUpdate` 一次 `markSent`），将 Outbox 回写事务数压缩 1–2 个数量级；
   - 生产部署独立 SSD MySQL 实例 + 按 `app_name` 水平拆分队列与 Worker 池，吞吐可随节点线性扩展。
