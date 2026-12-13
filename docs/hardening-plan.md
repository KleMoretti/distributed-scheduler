# Distributed-Scheduler 高并发与生产级可靠性改造计划

> **目标定位**：将当前 3-Commit 基础原型升级为**经得起一线大厂源码级拷问与容器化故障演练**的高吞吐分布式任务调度与分片执行引擎，与个人主页（`stuntklein.app`）及简历主张实现 **100% 账实相符**。

---

## 一、 现状源码审计：必须优先消灭的 7 大缺陷与穿帮点

基于对仓库现有 5 个模块源码的逐行核验，当前实现存在以下架构断层与并发漏洞（既是本次改造清单，也是面试中“V1 痛点 $\rightarrow$ V2 架构演进”的真实素材）：

| 编号 | 现有位置 | 真实缺陷描述 | 线上/面试风险 |
| :--- | :--- | :--- | :--- |
| **G1** | `scheduler-worker/.../WorkerExecutorConfig.java`<br>`JobConsumer.java` | 定义了 `workerTaskExecutor`（4/16/200），但 `JobConsumer` 与 `JobExecutor` **完全未注入使用**，所有任务在 MQ Listener 线程同步串行执行。 | 分片并行与线程池排空形同虚设，长任务直接堵死 MQ 消费通道。 |
| **G2** | `scheduler-core/.../NettyResultServer.java#L58`<br>`scheduler-worker/.../NettyResultClient.java#L56` | ① 服务端 Pipeline 裸读 `ByteBuf`，**无任何粘包/拆包解码器**；<br>② 客户端**每次回传都 `new Bootstrap()` 建连后立刻 `close()`**（短连接风暴）；<br>③ 报文用逗号裸拼字符串，异常信息含逗号/换行即解析错位，且无高低水位背压。 | 高频分片回传必现 TCP 粘包乱码、端口耗尽（`TIME_WAIT` 暴增）及缓冲区 OOM 风险。 |
| **G3** | `scheduler-admin/.../JobManageService.java#L52,L150`<br>`QuartzScheduleService.java` | ① 用 `SELECT LAST_INSERT_ID()` 取主键存在连接池并发串连接隐患；<br>② 修改任务靠 `RestTemplate` 调单台 Core 刷新内存 Quartz，异常仅打 `warn` 吞掉。 | 多 `scheduler-core` 实例部署时内存状态严重割裂；Core 重启窗口期变更永久丢失。 |
| **G4** | `scheduler-core/.../DispatchService.java#L33-L49`<br>`JobProducer.java` | ① `tryLock` 写死 5s TTL 无续期，全表 `SELECT ... WHERE status = 1` 无游标分页；<br>② 改库与 `rabbitTemplate.convertAndSend` 无本地事务 Outbox 与 Publisher Confirm。 | 任务上千或 MQ 抖动 >5s 即锁过期重复下发；发 MQ 失败或进程崩溃导致任务静默丢失。 |
| **G5** | `scheduler-worker/.../JobConsumer.java#L58-L66`<br>`RabbitMqConfig.java` | 所有不同重试次数的延迟消息共用**同一个** `schedulerRetryQueue` 并设置单消息 `expiration`（5s / 10s / 15s）。 | RabbitMQ Per-Message TTL 仅检查队头，前序 15s 消息会阻塞后续 5s 消息（**经典队头阻塞 Bug**）。 |
| **G6** | `scheduler-worker/.../JobExecutor.java#L71-L85`<br>`sql/schema.sql` | ① 执行完才 `INSERT INTO job_log`，调度期无唯一 `logId` 状态机，**消费端零幂等拦截**；<br>② `job_info.timeout` 字段从未生效，`handler.execute()` 无超时中断保护。 | MQ 至少一次投递（At-least-once）下业务被重复执行；死循环任务永久占死工作线程。 |
| **G7** | `scheduler-worker/.../WorkerRegistry.java#L28-L60` | 每台 Worker 每 10s 全量 `SMEMBERS` 遍历所有节点逐个 `hasKey` 清理，复杂度 $O(N^2)$ 且非原子；停机无 `SmartLifecycle` 钩子切流量与主动注销心跳。 | 节点扩容后 Redis 巡检风暴；滚动发版重启时在途任务被暴力腰斩，且 30s 内仍被误判存活。 |

---

## 二、 目标态架构与核心契约设计（Single Source of Truth）

### 2.1 数据模型演进（`sql/schema.sql`）

1. **`job_info`（无状态时间轮调度主表）**：
   - 新增 `next_trigger_time BIGINT NOT NULL DEFAULT 0 COMMENT '下次触发时间戳(ms)'`
   - 新增 `misfire_strategy VARCHAR(16) NOT NULL DEFAULT 'FIRE_ONCE' COMMENT '过期策略: IGNORE / FIRE_ONCE'`
   - 新增联合索引 `INDEX idx_status_next_trigger (status, next_trigger_time)`，支撑毫秒级到期扫描。
2. **`job_log`（前置创建 + CAS 乐观锁状态机）**：
   - 调度中心生成触发批次时**先行落库**，主键 `id` 作为全局幂等凭证 `logId` 随消息下发。
   - 新增字段：`shard_index INT`、`shard_total INT`、`attempt INT DEFAULT 0`、`trigger_time BIGINT`、`version INT DEFAULT 0`。
   - 明确定义确定性状态流转：
     - `0 (WAITING)` $\xrightarrow{\text{Worker CAS 抢占}}$ `1 (RUNNING)`
     - `1 (RUNNING)` $\xrightarrow{\text{执行成功}}$ `2 (SUCCESS)`
     - `1 (RUNNING)` $\xrightarrow{\text{异常且 attempt < maxRetry}}$ 重置回 `0 (WAITING)`（递增 `attempt` 进重试链）或归档 `3 (FAILED)`
     - `1 (RUNNING)` $\xrightarrow{\text{超过 timeout}}$ `4 (TIMEOUT_KILLED)`
     - `1 (RUNNING)` $\xrightarrow{\text{停机排空超时 / 僵尸回收}}$ `5 (ABORTED)`
3. **`job_outbox`（本地事务可靠投递表）**：
   - 字段：`id BIGINT PK`、`log_id BIGINT UNIQUE`、`exchange VARCHAR(128)`、`routing_key VARCHAR(128)`、`payload TEXT`、`status TINYINT COMMENT '0:INIT 1:SENT 2:DEAD'`、`retry_count INT DEFAULT 0`、`next_retry_time BIGINT`、`create_time DATETIME`、`update_time DATETIME`。
   - 索引：`INDEX idx_status_next_retry (status, next_retry_time)`。

### 2.2 跨模块传输契约（`scheduler-common`）

- **`JobMessage`**：扩展为 `{ logId, jobId, handlerName, param, timeoutSeconds, maxRetry, attempt, shardIndex, shardTotal, triggerTimeMillis }`。
- **`CallbackFrame`（Netty 回执 JSON 契约）**：`{ logId, jobId, workerId, status, attempt, shardIndex, shardTotal, startTimeMillis, endTimeMillis, message }`。
- **Netty 帧协议**：`4 Bytes 大端长度头（LengthFieldPrepender(4) / LengthFieldBasedFrameDecoder(65536, 0, 4, 0, 4)） + UTF-8 JSON Bytes`，彻底根绝粘包半包与逗号注入。

### 2.3 空值、并发、取消与故障边界

- **多 Core 并发预读互斥**：调度中心无内存任务状态，所有 Core 节点平等拉取 `status = 1 AND next_trigger_time <= now + preReadMs` 的到期记录并原子推进 `next_trigger_time`，确保同一周期绝不生成两份相同触发任务。
- **改库与发 MQ 一致性**：推进 `job_info.next_trigger_time`、批量插入分片 `job_log(WAITING)` 与 `job_outbox(INIT)` 在**同一本地数据库事务**中提交；提交后异步投递 RabbitMQ，凭 `CorrelationData(outboxId)` 在 `ConfirmCallback(ack=true)` 中将 `job_outbox` 标记为 `SENT`；未确认消息由后台补偿线程按指数退避重投。
- **消费端严格幂等**：Worker 收到 `JobMessage` 后，先执行 `UPDATE job_log SET status = 1, worker = ?, start_time = NOW() WHERE id = ? AND status = 0`；返回影响行数 `0` 直接幂等丢弃并 ACK MQ。
- **僵尸任务兜底**：Worker 被 `kill -9` 断电导致 `job_log` 永久卡在 `1 (RUNNING)` 时，由 Core 后台巡检线程扫描 `status = 1 AND start_time < NOW() - (timeout + gracePeriod)` 的记录置为 `5 (ABORTED)` 并按重试策略补发。

---

## 三、 已确认的架构决策与评审修正（V2 锁定版）

在评审原计划与源码后，已确认以下 **3 项架构决策** 与 **7 项关键修正**：

- **决策 1（选 A）**：彻底移除 Quartz 与单节点 HTTP 同步接口，统一使用 Spring `CronExpression` + Netty `HashedWheelTimer`。
- **决策 2（选 A）**：采用 MySQL 8 原生 `SELECT ... FOR UPDATE SKIP LOCKED` 实现多 Core 并行无阻塞预读。
- **决策 3（选 A）**：采用 RabbitMQ 三级固定 TTL 死信队列（`5s / 15s / 60s`）彻底根治队头阻塞。
- **评审修正落实**：
  1. **RabbitMQ Channel 线程安全**：改用 Spring AMQP 并发消费容器（`concurrency` + `prefetch` + `MANUAL` ACK，每线程独立 `Channel`），`workerTaskExecutor` 负责超时隔离执行并在原 Listener 线程安全 ACK。
  2. **时间轮零丢单**：预读推进 `next_trigger_time` 与批量写入 `job_log(WAITING)` + `job_outbox(INIT)` 在同一本地事务提交，再挂入 `HashedWheelTimer` 准点投递；Core 窗口期宕机由 `OutboxRelayService` 接管补发。
  3. **CAS 防 ABA 与重试孤儿态兜底**：消费抢占改为 `WHERE id = ? AND status = 0 AND attempt = ?`；Worker 重试投递采用同步 Publisher Confirm，`ZombieJobReaper` 同时兜底超时 `RUNNING` 与孤儿 `WAITING`。
  4. **Phase 0 一次性冻结 Schema 与公共契约**：同步适配 `scheduler-admin` 的 `JobInfo` / `JobLog` / `JobLogService`。
  5. **统一 Epoch Millis 消除时区漂移**：`start_time_ms` / `trigger_time` / `next_trigger_time` 全用 `BIGINT` 毫秒时间戳，统一 JDBC 时区与 `CronUtils`。
  6. **Netty 分级降级与多实例测试隔离**：`CallbackFrame` 区分 `HEARTBEAT / PROGRESS / FINAL` 并通过 `JobContext.reportProgress()` 真实驱动；`NettyResultServer` 支持动态端口；DB 写入采用 `batchUpdate` + `rewriteBatchedStatements=true`。
  7. **Phase 5 压测门禁**：Phase 0–4 代码与自动化测试全部交付验收；**Phase 5 万级压测需经用户再次明确同意后执行**。

---

## 四、 分阶段实施路线（5 个原子阶段，每阶段必过自动化验证）

### Phase 0：测试基座与容器化基础设施（最小验证闭环）
- **改动文件**：根 `pom.xml`、各子模块 `pom.xml`、新增根 `docker-compose.yml`。
- **具体任务**：
  1. 引入 `spring-boot-starter-test`、`testcontainers`（`mysql`、`junit-jupiter`、`rabbitmq`）及 `awaitility`。
  2. 提供一键启动本地依赖的 `docker-compose.yml`（MySQL 8.4 自动挂载 `sql/schema.sql`、Redis 7、RabbitMQ 3.13-management）。
  3. 修复 `JobManageService` 中 `LAST_INSERT_ID()` 为 `GeneratedKeyHolder` 并在创建/修改 Cron 时自动计算初始 `next_trigger_time`。
- **阶段验收**：`mvn clean test-compile` 零警告通过；Docker 基础环境一键拉起健康检查全绿。

### Phase 1：Worker 并发执行池接线、任务超时熔断与优雅停机（解决 G1、G6-超时、G7）
- **改动文件**：`WorkerExecutorConfig.java`、`JobConsumer.java`、`JobExecutor.java`、`WorkerRegistry.java`、新增 `WorkerGracefulShutdownLifecycle.java`。
- **具体任务**：
  1. 将 `JobConsumer` 改为手动 ACK（`AcknowledgeMode.MANUAL`）+ 合理 `prefetch`，任务提交至 `workerTaskExecutor` 异步并行执行分片；线程池满时阻塞消费拉取实现自然反压。
  2. 在 `JobExecutor` 中通过 `CompletableFuture` / `Future.get(timeout, SECONDS)` 包裹 `handler.execute()`，超时执行 `future.cancel(true)` 中断工作线程并落库 `4 (TIMEOUT_KILLED)`。
  3. 重构 `WorkerRegistry`：改用 Redis `ZSET`（Key: `scheduler:workers:zset`, Score: `expireEpochMs`, Member: `workerId:address`），心跳只需单条 `ZADD`，清理过期节点只需一条原子 `ZREMRANGEBYSCORE`，彻底消灭 $O(N^2)$ 风暴。
  4. 实现 `SmartLifecycle`（高优先级 Phase）：收到 `SIGTERM` 停机信号时，① `RabbitListenerEndpointRegistry.stop()` 停止拉新消息 $\rightarrow$ ② 从 Redis `ZSET` 立即 `ZREM` 摘除自身心跳 $\rightarrow$ ③ `workerTaskExecutor` 等待在途任务排空（上限 30s），超时未完结任务回写 `5 (ABORTED)`。
- **阶段验收**：编写单元测试验证超时任务被准时中断、线程池并发执行分片，以及触发 Spring Context 关闭时正在运行 3s 的任务完整执行完毕后才退出。

### Phase 2：Netty 长连接复用、帧编解码与高低水位线背压（解决 G2）
- **改动文件**：`NettyResultServer.java`、`NettyResultClient.java`、新增 `CallbackFrame.java` 与编解码 Pipeline 测试。
- **具体任务**：
  1. 双端 Pipeline 统一装配 `LengthFieldBasedFrameDecoder(65536, 0, 4, 0, 4)` + `LengthFieldPrepender(4)` + UTF-8 JSON 编解码；加入 `IdleStateHandler` 空闲心跳探活。
  2. 重构 `NettyResultClient` 为**单实例共享长连接 + 断线指数退避自动重连**，彻底消灭每任务新建 `Bootstrap` 短连接风暴。
  3. 配置客户端 `ChannelOption.WRITE_BUFFER_WATER_MARK`（低水位 8MB / 高水位 32MB）与本地有界缓冲队列（如 `ArrayBlockingQueue(4096)`）：当 `!channel.isWritable()` 或断连时入本地队列；本地队列满时实施**分级降级**（丢弃非终态日志，终态已由 DB `job_log` 兜底绝不丢状态）；监听 `ChannelWritabilityChanged` 自动恢复冲刷。
- **阶段验收**：编写 `NettyFrameAndBackpressureTest`，单连接突发灌入 10,000 条含换行/特殊字符的 `CallbackFrame`，断言服务端接收条数 = 10,000、零粘包解析错误、堆内存平稳无泄漏。

### Phase 3：Transactional Outbox、Publisher Confirm、阶梯重试与消费端 CAS 幂等（解决 G4-一致性、G5、G6-幂等）
- **改动文件**：`sql/schema.sql`、`RabbitMqConfig.java`、`JobProducer.java`、`DispatchService.java`、`JobConsumer.java`、新增 `OutboxRelayService.java`。
- **具体任务**：
  1. 落地本地事务同写 `job_log(WAITING)` + `job_outbox(INIT)`；事务提交后由 `TransactionSynchronization` 立即触发异步发送，开启 `publisher-confirm-type: correlated` 回写 `job_outbox.status = SENT`。
  2. `OutboxRelayService` 每 5s 扫描超时未确认的 `INIT` 记录重投，超过最大重试转 `DEAD` 告警。
  3. 解决重试队头阻塞：将单一重试队列拆分为 **三级固定延迟阶梯死信队列（`5s` / `15s` / `60s` Queue 级 `x-message-ttl`）**，按 `attempt` 路由对应阶梯队列，彻底消除 Per-Message TTL 队头阻塞。
  4. Worker 消费端落地 `WHERE id = :logId AND status = 0` CAS 抢占更新，保证重复投递下 `JobHandler` 严格只执行一次。
- **阶段验收**：Testcontainers 集成测试模拟 ① MQ 短暂不可用后恢复（Outbox 自动补发零丢失）；② 同一 `JobMessage` 恶意重复投递 5 次（Handler 执行计数严格为 `1`）；③ 15s 重试消息与 5s 重试消息并发入队，5s 消息准时在 ~5s 后先被重调（无队头阻塞）。

### Phase 4：DB 预加载 + `HashedWheelTimer` 时间轮无状态调度引擎（解决 G3、G4-锁瓶颈）
- **改动文件**：新增 `TimeWheelScheduleEngine.java`、重构 `JobManageService.java`、清理过时的单节点 HTTP 同步耦合（`ScheduleManageController` / `QuartzScheduleService`）。
- **具体任务**：
  1. 引入 Netty `HashedWheelTimer`（tickDuration = `100ms`, ticksPerWheel = `60`）。
  2. 后台 `PreReadLoop` 线程每秒启动本地事务，使用 `SELECT ... FROM job_info WHERE status = 1 AND next_trigger_time <= ? ORDER BY next_trigger_time ASC LIMIT 500 FOR UPDATE SKIP LOCKED`（支持多 Core 实例并行无阻塞分摊预读！）：
     - 若 `now > next_trigger_time + misfireThreshold`：按 `misfire_strategy` 忽略或立即触发一次；
     - 若任务已到期（`<= now`）：立即在同一事务或衔接事务生成 Outbox 分发；
     - 若任务在未来 `5s` 窗口内（`now < triggerTime <= now + 5000ms`）：计算下一轮 `next_trigger_time` 写回 DB，并将本次触发任务挂入 `HashedWheelTimer` 到点精准投递。
  3. 新增 `ZombieJobReaper` 定期扫描卡死超时的 `RUNNING` 日志并回收重试。
  4. `scheduler-admin` 增删改停任务只需更新 MySQL `job_info`（重算 `next_trigger_time`），多实例 `scheduler-core` 自动感知，彻底废除脆弱的跨节点 HTTP 内存同步。
- **阶段验收**：启动 2 个 `scheduler-core` 实例竞争同一批 500 个秒级任务，验证所有任务均被触发且**零重复生成 `job_log`**；Admin 动态停用任务后下一周期双节点立即停止触发。

### Phase 5：万级任务高并发基准压测与 CI 证据归档
- **改动文件**：新增 `scheduler-core/src/test/.../ScheduleBenchmarkIT.java`、`.github/workflows/ci.yml`、`docs/benchmark-report.md`。
- **具体任务**：
  1. 编写可复跑基准压测：预置 **10,000 个同一分钟内密集到期的定时任务**（含多分片任务），双 Core + 双 Worker 并发运行，统计：
     - 调度触发时间漂移（`actualTriggerMs - scheduledMs`）的 **P50 / P95 / P99**；
     - 端到端分发吞吐（Jobs/sec）；
     - 重复执行次数（断言 `== 0`）与漏调次数（断言 `== 0`）；
     - 压测中途向其中一个 Worker 发送停机信号，断言在途任务正常收尾、总成功率 `100%`。
  2. 配置 GitHub Actions 自动执行编译 + 单测 + Testcontainers 集成测试。
  3. 将实测硬件环境、命令与压测结果归档至 `docs/benchmark-report.md`，回填至个人简历与 `stuntklein.app` 主页配置。

---

## 五、 已确认的 3 个架构决策点（均已拍板选 A）

在正式开始写 Phase 0–1 代码前，请确认以下 3 个涉及外部依赖与持久层语义的取舍（默认推荐均已标出）：

1. **Quartz 依赖去留**：
   - **选项 A（推荐）**：彻底移除 `spring-boot-starter-quartz` 与单节点 HTTP 同步接口，统一使用 Spring `CronExpression` 计算 `next_trigger_time` + `HashedWheelTimer` 时间轮（架构最纯粹、彻底无状态双活，对标 XXL-Job 核心演进）。
   - **选项 B**：保留 Quartz 作为可配置切换的 `legacy` 模式用于本地压测对比。
2. **多 Core 预读并发控制方式**：
   - **选项 A（推荐）**：使用 MySQL 8 原生 `SELECT ... FOR UPDATE SKIP LOCKED` 分批领任务（多台 Core 可真正**并行**预读不同批次任务，无全局单锁瓶颈）。
   - **选项 B**：保留 `RedisLockService` 全局排他锁（同一时刻仅一台 Core 预读，其他 Core 热备待命，类似 XXL-Job 默认 DB 锁表语义）。
3. **失败延迟重试通道**：
   - **选项 A（推荐）**：采用 **RabbitMQ 固定阶梯 TTL 死信队列（`5s / 15s / 60s` 三队列）**，既保留你简历上的 RabbitMQ DLQ 技术栈亮点，又彻底根治现有代码的 Per-Message TTL 队头阻塞 Bug。
   - **选项 B**：重试不走 MQ 死信，直接回写数据库交由时间轮按 `next_retry_time` 统一二次调度。
