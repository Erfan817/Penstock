# Penstock 部署与运维手册

> 状态：Draft · 版本：v0.2 · 更新：2026-12-26
> 本文档定义本地开发编排、生产部署拓扑、配置参考、默认值、优雅停机、SLO 与运维 Runbook。配置默认值以本文档 §3 为单一来源。

---

## 1. 运行环境与本地编排

### 1.1 依赖

| 组件 | 版本 | 说明 |
| :--- | :--- | :--- |
| JDK | 21（LTS） | 后端运行时 |
| Maven | 3.9+ | 使用 Maven Wrapper |
| Node.js / npm | 20+ / npm 10+ | 管理控制台 |
| PostgreSQL | 16 + `pgvector` 扩展 | 配置、账单、审计、语义缓存 |
| Redis | 7.x | Lua、Pub/Sub、Stream；开启 AOF |
| Docker | 24+（可选） | 本地依赖服务与镜像构建 |

### 1.2 本地 `docker-compose`

M0 已提供 `deploy/docker-compose.yml`，用于后续开发 PostgreSQL 和 Redis 集成。M0 应用尚未装配存储访问，不依赖这两个服务启动。

先在当前终端设置 `POSTGRES_PASSWORD`，再运行 `docker compose -f deploy/docker-compose.yml up -d`。PowerShell 使用 `$env:POSTGRES_PASSWORD = '<本地开发密码>'`，Bash 使用 `export POSTGRES_PASSWORD='<本地开发密码>'`。不要提交真实密码。

以下示例与编排文件保持一致，端口仅绑定本机回环地址。Redis 未启用认证，仅用于可信本机开发环境，容器网络中的其他工作负载仍可能访问它。

```yaml
services:
  postgres:
    image: pgvector/pgvector:pg16
    environment:
      POSTGRES_DB: penstock
      POSTGRES_USER: penstock
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?Set POSTGRES_PASSWORD in your environment}
    ports: ["127.0.0.1:5432:5432"]
    volumes:
      - pgdata:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U penstock -d penstock"]
      interval: 5s
      timeout: 3s
      retries: 10

  redis:
    image: redis:7-alpine
    command: ["redis-server", "--appendonly", "yes", "--appendfsync", "everysec"]
    ports: ["127.0.0.1:6379:6379"]
    volumes:
      - redisdata:/data
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 5s
      timeout: 3s
      retries: 10

volumes:
  pgdata:
  redisdata:
```

> M0 仅提供 `application.yml` 的运行与监控配置。PostgreSQL、Redis、Flyway 与业务密钥校验将在对应 MVP 功能加入时装配，届时补充连接配置。

---

## 2. 部署拓扑

### 2.1 单 Region 高可用拓扑

```mermaid
flowchart TB
    LB["负载均衡 / Ingress (TLS 终止)"]
    subgraph GW["网关节点 × N（无状态）"]
        N1["penstock node-1"]
        N2["penstock node-2"]
        N3["penstock node-3"]
    end
    subgraph DATA["数据层"]
        REDIS[("Redis 主从 + Sentinel<br/>AOF everysec")]
        PG[("PostgreSQL 16 主从<br/>+ pgvector")]
    end
    subgraph OBS["可观测"]
        PROM["Prometheus / Grafana"]
        OTEL["OTel Collector"]
    end

    LB --> N1
    LB --> N2
    LB --> N3
    N1 --> REDIS
    N2 --> REDIS
    N3 --> REDIS
    N1 --> PG
    N2 --> PG
    N3 --> PG
    PROM --> N1
    PROM --> N2
    PROM --> N3
    N1 --> OTEL
    N2 --> OTEL
    N3 --> OTEL
```

- 网关节点完全无状态：配置走 Caffeine L1 + 周期对账，MCP 会话在 Redis。持久账务以 PostgreSQL 为权威，Redis 不承载账务缓冲。
- 控制面与数据面同进程（模块化单体），控制面数据库访问使用独立线程池。多节点管理 API 是目标；当前 §3.11 的本地会话仅限单实例，不满足无状态扩缩容。
- Redis 采用 Sentinel/主从，开启 AOF；PostgreSQL 采用主从 + 每日全量备份 + WAL 归档。
- 数据面限流设计使用 Redis（fail-closed，仅收费入口装配限流）；PostgreSQL 是权威账务，不可用时收费调用必须 fail-closed（拒绝且不调用上游），不得放行后补账。收费入口须按 §3.12 显式启用，未收费开发入口不受影响。

### 2.2 Kubernetes 要点（后续补充清单）

- Deployment 副本数 ≥ 3，配置 `readinessProbe` 指向 `/actuator/health/readiness`，`livenessProbe` 指向 `/actuator/health/liveness`。
- `terminationGracePeriodSeconds` 大于最大排空时间（见 §4）。
- 资源限制需覆盖 10k 并发 SSE 连接的堆外内存与文件描述符（`ulimit -n` ≥ 65535）。
- 密钥通过 Secret 注入，不写入镜像。

---

## 3. 配置参考（默认值单一来源）

### 3.1 数据面超时与限额

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `penstock.limits.max-body-bytes` | `10485760`（10MB） | 单请求体上限 |
| `penstock.limits.max-sse-line-bytes` | `1048576`（1MB） | 单条 SSE 行上限 |
| `penstock.upstream.connect-timeout-ms` | `3000` | 上游建连超时 |
| `penstock.upstream.ttft-timeout-ms` | `5000` | 默认 TTFT 超时（渠道可覆盖） |
| `penstock.upstream.idle-timeout-ms` | `15000` | 默认 Chunk Idle 超时（渠道可覆盖） |
| `penstock.limits.max-request-duration-ms` | `300000` | 单请求总时长上限 |
| `penstock.fallback.max-attempts` | `3` | 单请求最多尝试渠道数 |
| `penstock.fallback.latency-ema-alpha` | `0.2` | 延迟 EMA 平滑系数 |
| `penstock.fallback.cost-window-minutes` | `15` | 成本估算滚动窗口 |
| `penstock.breaker.sliding-window-size` | `20` | 熔断滑动窗口调用数 |
| `penstock.breaker.minimum-calls` | `10` | 熔断最小调用数 |
| `penstock.breaker.failure-rate-threshold` | `50` | 失败率阈值（%） |
| `penstock.breaker.open-wait-seconds` | `30` | OPEN 持续时间 |
| `penstock.breaker.half-open-calls` | `3` | HALF_OPEN 允许探测数 |
| `penstock.stream.keepalive-seconds` | `15` | SSE 心跳间隔 |

### 3.2 治理与计费（ADR-0012 前旧草案，见 §3.7）

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `penstock.ratelimit.window-seconds` | `60` | 限流窗口 |
| `penstock.ratelimit.bucket-seconds` | `1` | 时间桶粒度 |
| `penstock.quota.reserve-ttl-seconds` | `600` | 预扣键 TTL（必须大于总时长上限） |
| `penstock.quota.redis-failure-mode` | `FAIL_CLOSED` | Redis 不可用时策略：`FAIL_CLOSED` / `FAIL_OPEN` |
| `penstock.quota.default-max-tokens` | `1024` | 未指定 `max_tokens` 时的预扣输出上限 |
| `penstock.quota.balance-snapshot-seconds` | `30` | 余额快照回写间隔 |
| `penstock.ledger.batch-size` | `500` | 账单批量写入大小 |
| `penstock.ledger.block-ms` | `200` | Stream 读取阻塞时长 |
| `penstock.ledger.stream-maxlen` | `1000000` | Stream 最大长度（近似） |
| `penstock.ledger.claim-idle-ms` | `60000` | pending 消息认领空闲阈值 |
| `penstock.tokenizer.scheduler-threads` | CPU 核数 | Tokenizer 有界调度器线程数 |

### 3.3 护栏、缓存与配置热更新

| 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `penstock.guardrail.placeholder-max-length` | `32` | 占位符最大长度（流式还原回退缓冲） |
| `penstock.cache.enabled` | `false` | 全局开关（逻辑模型级可单独开启） |
| `penstock.cache.similarity-threshold` | `0.950` | 默认相似度阈值 |
| `penstock.cache.ttl-seconds` | `86400` | 缓存 TTL |
| `penstock.cache.embedding-timeout-ms` | `800` | Embedding 调用超时 |
| `penstock.cache.replay-chunk-chars` | `20` | 流式回放切片字符数 |
| `penstock.cache.replay-interval-ms` | `10` | 流式回放间隔 |
| `penstock.config.resync-seconds` | `60` | 配置周期对账间隔 |
| `penstock.cache.l1.virtual-key-expire-seconds` | `300` | L1 兜底过期 |
| `penstock.cache.l1.max-size` | `100000` | L1 最大条目 |

### 3.4 安全与运行环境

下表中的必填要求适用于装配鉴权、渠道托管与存储后的业务运行。M0 不读取这些业务变量。

| 环境变量 | 必填 | 说明 |
| :--- | :---: | :--- |
| `PENSTOCK_MASTER_KEY` | 是 | 渠道 API Key 加密主密钥（32 字节 base64，或 KMS 引用） |
| `PENSTOCK_MASTER_KEY_ID` | 是 | 主密钥版本标识（`api_key_kid`） |
| `PENSTOCK_KEY_PEPPER` | 是 | Virtual Key 哈希 pepper |
| `SPRING_DATASOURCE_URL` / `USERNAME` / `PASSWORD` | 是 | PostgreSQL 连接 |
| `SPRING_DATA_REDIS_URL` | 是 | Redis 连接 |
| `PENSTOCK_ADMIN_ENABLED` / `PENSTOCK_ADMIN_ORIGIN` / `PENSTOCK_ADMIN_ACCOUNTS` | 可选 | 显式启用单实例管理登录，见 §3.11。无首次启动默认账号，不接受明文密码配置 |
| `PENSTOCK_NODE_ID` | 否 | 节点标识，默认自动生成 |

---

### 3.5 M0 已生效的运行配置

| 配置项或环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `PENSTOCK_BIND_ADDRESS` | `127.0.0.1` | 业务监听地址，容器中需显式覆盖 |
| `PORT` | `8080` | 业务监听端口 |
| `PENSTOCK_MANAGEMENT_ADDRESS` | `127.0.0.1` | 管理监听地址，承载探针和 Prometheus |
| `PENSTOCK_MANAGEMENT_PORT` | `9090` | 管理监听端口，必须与业务端口不同，否则当前管理地址配置会使 Spring Boot 拒绝启动 |
| `spring.lifecycle.timeout-per-shutdown-phase` | `60s` | Spring Boot 优雅关闭等待时间 |
| `spring.http.codecs.max-in-memory-size` | `10MB` | WebFlux 编解码聚合缓冲上限，完整请求体限额将在入口实现时补齐 |
| `management.endpoints.web.exposure.include` | `health,prometheus` | 仅暴露健康与指标端点 |
| `management.endpoint.health.show-details` | `never` | 不对外泄露依赖详情 |
| `logging.structured.format.console` | `logstash` | 控制台 JSON 日志 |

M0 允许匿名 GET 健康探针，独立管理监听还允许 GET Prometheus。业务与管理监听均拒绝其他请求。未显式启用 §3.6 或 §3.11 时，不开放登录或模型代理。

管理端口没有业务鉴权。部署到容器或远程主机时，覆盖管理地址前必须通过网络策略限制访问，禁止把 Prometheus 直接暴露到公网。M0 readiness 仅表示应用进程已就绪，不表示数据库、Redis、模型上游或路由配置已就绪。

---

### 3.6 显式启用未计费开发网关

本节的开发模式不启用持久 Virtual Key、租户隔离、限流和账务。默认 `PENSTOCK_DEVELOPMENT_GATEWAY_ENABLED=false`，业务路径仍拒绝访问。开发网关响应带 `x-penstock-mode: unbilled-development`，不能作为收费部署。

先由密钥管理器或运行环境注入 `PENSTOCK_DEVELOPMENT_ACCESS_KEY`、`PENSTOCK_UPSTREAM_BASE_URL`、`PENSTOCK_UPSTREAM_MODEL` 和 `PENSTOCK_UPSTREAM_KEY`，再显式加载开发配置。访问 Key 要求 24–4096 字符，只读取专用请求头，不接受 Cookie、查询参数或 Basic。渠道 URL 仅接受不带用户信息、查询、片段或路径前缀的 HTTPS origin，HTTP 仅允许 localhost、127.0.0.1 与 ::1。不得将上游 Key 放入 URL。

```bash
java -jar penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar --spring.config.additional-location=file:deploy/development-gateway.yml
```

可选 `PENSTOCK_UPSTREAM_PROTOCOL` 为 OPENAI 或 ANTHROPIC，逻辑模型名默认为 `development-model`。此配置只在启动时加载，不提供管理 API 或热更新。仅受控开发端点关闭 CSRF，采用无会话请求头鉴权，其余路径保留原有拒绝规则。

| 配置项 | 默认值 | 上限或行为 |
| --- | --- | --- |
| `penstock.gateway.default-max-tokens` | 1024 | 请求未指定 max_tokens 时使用，仍受逻辑模型输出上限约束 |
| `penstock.gateway.first-token-timeout` | 5s | 角色、心跳与 usage 不延长首字等待 |
| `penstock.gateway.idle-timeout` | 15s | 上游 SSE 事件间隔上限 |
| `penstock.gateway.max-duration` | 300s | 包含所有 Fallback 与慢客户端等待 |
| `penstock.gateway.max-attempts` | 3 | 最大 16 且不超过候选数 |
| `penstock.gateway.max-connections` | 128 | 最大 1024 |
| `penstock.gateway.pending-acquire-limit` | 256 | 最大 4096，等待队列有界 |

开发入口从订阅请求体起 30 秒内必须收到完整请求体；到期取消读取并返回 `400 INVALID_REQUEST`。该期限固定，不是配置项。

不需要真实 Key 的打包验证使用 `python -I scripts/smoke_gateway.py`，脚本只启动回环模拟上游和最终 JAR，临时生成测试 Key，覆盖两种入口与两种上游的流式和非流式八种组合。结束后关闭自行启动的进程，不访问真实厂商，也不修改用户的环境配置。

### 3.7 独立持久账务组件与恢复验证

ADR-0012 已将账务权威迁移至 PostgreSQL。§3.2 中 Redis 余额快照、预扣 TTL 和 Stream 财务持久化配置是旧草案，当前账务组件不读取这些配置，也不提供账务 FAIL_OPEN。

当前 `PostgresBillingLedger` 是独立 R2DBC 组件，默认不装配、不读取业务密钥、不自动运行迁移。可选非流式入口见 §3.12。迁移资源位于 `penstock-governance/src/main/resources/db/billing/V1__durable_billing.sql`，后续由受控迁移步骤安装。迁移目录包含 V1–V7，V7 使恢复扫描跳过其他事务占用的账户，保持账户后请求的锁序。真实测试使用 Flyway 验证历史升级、校验和及重复执行。Flyway 与 JDBC 仅用于测试，默认应用不会自动执行迁移。现有开发网关持续显示 unbilled-development。

V3 默认撤销 PUBLIC 的账务权限。部署时由迁移所有者执行 `deploy/billing-grants.sql`，通过 psql `-v runtime_role=... -v operator_role=...` 绑定已有角色的标识符。调用服务只能使用预扣、调用状态、检查点和结算函数，人工操作服务可开户、入账、恢复和处置 UNKNOWN，两者均不直接写表。事务入口固定 search_path 并用 SECURITY DEFINER 访问迁移所有者的表。生产账号不得拥有表、schema、超级用户、CREATEROLE 或迁移所有者成员关系。授权模板不清理既有额外权限，旧角色需另行审计。角色均为可信服务身份，最终用户租户授权和人工操作者审批仍由应用层负责。

V4 提供内部只读 `reconcileAccount` 与 `reconcilePage`，返回单条 SQL 快照中的账户值、事件累计值、非终态预扣总额及 UNKNOWN / 过期数量。分页使用 tenant UUID 游标，每页最多 256 条，结果包含正常账户以便推进游标。单账户历史聚合成本仍随记录量增长，现有调用超时限制等待时间，尚未做大规模账本性能验证。只授予人工操作角色执行，不执行自动修复，不自动创建周期任务或告警。未来调度每轮从头扫描，处理扫描期间新增租户和分页间快照变化。恢复扫描 `billing.recover` 与审计处置 `billing.resolve_unknown` 仅授予人工操作角色，当前均为内部方法，不自动装配、不开放管理 HTTP API，操作者认证、审批与证据管理仍待交付。

组件调用超时默认 5 秒，构造器允许 0–30 秒内的正值。预扣恢复期限要求 1–3600 秒，检查点每请求最多 4096 个，恢复批次 1–256。期限不是删除 TTL。PG 必须为权威主库，启用 fsync、full_page_writes，每个写事务强制 synchronous_commit=on。收费入口的连接池和权限见 §3.12。

```bash
# 需要可用 Docker，测试创建并销毁独立 PostgreSQL，不连接部署数据库
./mvnw -pl penstock-governance -am -Pbilling-integration clean verify
```

普通 `clean verify` 运行不依赖 Docker 的适配器单元测试。GitHub Actions 增加独立 Ubuntu 真实账务任务，Docker 缺失会使该任务失败。测试覆盖并发额度、幂等、事件写失败回滚、连接终止与 SIGKILL 后同一数据目录 WAL 恢复。随机测试凭据只用于临时容器。

新增生产依赖 Spring R2DBC 与 PostgreSQL R2DBC 驱动采用 Apache-2.0，驱动间接依赖 SCRAM 采用 BSD-2-Clause，根 POM 将 scram-client / scram-common 锁定 3.3 以修复 CVE-2026-53712。Testcontainers 为 MIT，JDBC 驱动为 BSD-2-Clause，二者仅用于真实存储测试，默认运行路径不引入 JDBC。许可证与漏洞仍以每次 SBOM 和扫描结果复核。

当前实测限定于数据库持久目录完整的单主重启，不能推导主库永久丢失、异步副本提升或全地域故障时 RPO=0。未知提交结果使用同一操作号查询；DISPATCH 不得盲目重试后再次调用上游。UNKNOWN 保留冻结额并阻止租户新预扣及既有预扣的新 DISPATCH。V2 迁移新增内部 `resolve` 操作，需要操作者、稳定操作号、固定原因及证据摘要。SETTLE 只能使用不回退且不超过预扣上限的确认用量，WAIVE 明确豁免费用并保留已有用量，不伪造最终计数。任意 UNKNOWN 尚未处置时该租户仍禁止新调用。内部方法不执行管理员身份认证，不对 HTTP 开放，控制面必须先验证操作者权限并保存摘要对应的外部证据。收费链路必须另行验证内容输出前检查点、取消及正常结束前结算，不得据独立组件通过就启用收费。

### 3.8 独立持久 Virtual Key 组件

ADR-0015 与 V5 迁移增加持久凭据组件，当前不自动装配、不开放 HTTP 管理接口，也不替换开发入口访问 Key。构造器接收数据库连接工厂和外部注入的 32–1024 字节 pepper，超时固定 5 秒，无缓存。pepper 不写业务表或配置默认值，收费入口由 §3.12 注入凭据并提供连接池，轮换与认证前限流待接入。

`deploy/billing-grants.sql` 还为运行服务授予 identity.lookup_key，为人工操作服务授予创建、禁用和暂停/恢复函数，不允许两个服务直接读取摘要表或写身份表。所有表均对 PUBLIC 关闭。操作账号需由受控管理服务持有，调用前必须完成管理员、租户和操作者权限校验。

创建每次订阅生成一个新 Key，只返回一次创建结果，之后无法找回明文。若创建响应丢失，当前无法通过重试获得同一明文，后续控制面需要列出前缀、禁用孤儿 Key 再新建。禁用或暂停在提交后对下一次数据库鉴权可见，不会自动终止已鉴权的在途请求。空模型/协议白名单默认拒绝。数据库不可用、超时或返回未知状态均拒绝放行，不输出 SQL 或驱动异常细节。

### 3.9 内部非流式收费编排

ADR-0016 的 `BilledCompletionService` 由 §3.12 的可选配置构造。调用方必须提供可信固定模型/渠道/价格版本、输入 Token 预扣上限、最大输出 Token 和无重试的单次传输。模型配置最多 128 条，输入与输出上限均不超过 1,000,000 Token。输入按配置上限预扣，可能冻结多于实际使用的额度，尚未实现通用估算。

上游等待时长必须大于零且不超过 300 秒，恢复租期为等待时长向下取整秒数加 60 秒，数据库每步等待最多 5 秒。请求指纹按 UTF-8 字段总量最多 10MB，在每实例 2 线程、每线程最多 32 个排队任务的有界调度器执行，实例关闭时释放调度器。请求号由可信调用方提供，同租户同号重放拒绝，不回放响应。

部署必须安装 V6 并重新执行审查后的授权模板，运行服务增加 prepare_invocation、dispatch_invocation 和 abort_invocation 的执行权限。取消或失败执行有界的所有者限定清理，清理失败保留持久依据并依赖过期恢复，不能将客户端取消或数据库语句取消理解为确认回滚。正常响应必须先持久化最终真实 usage 并结算。缺失或超限 usage 返回错误并保留 UNKNOWN 冻结额。周期恢复、告警和流式收费仍待装配。

### 3.10 独立 Redis RPM / TPM 组件

ADR-0017 的 `RedisRateLimiter` 不自动装配，不读取 Redis 环境变量，不改变开发网关。构造时由调用方提供 Lettuce 连接并负责关闭，连接要求 `requestQueueSize` 为 1–256、`disconnectedBehavior=REJECT_COMMANDS`、`autoReconnect=false`，防止断连缓存和在途命令重放。断连后必须由装配层建立并替换连接，当前组件不自行重连。收费装配和 Redis ACL 要求见 §3.12。

每次调用固定 2 秒超时，无自动重试，超时或取消不保证服务器回滚计数。调用方只能使用已认证的 UUID tenantId / keyId，限额由可信策略提供，范围 0–1,000,000,000,000，零限额拒绝，TPM 单次预留为 1–1,000,000,000,000。没有默认业务限额和 fail-open。每维最多 61 个秒桶、成功准入 TTL 为 120 秒，窗口保守覆盖 60 秒，最多多限制约一秒。拒绝返回 1–61 秒重试建议，收费入口映射为 HTTP Retry-After 头。

运行 Redis 7 真实测试可使用 `./mvnw -pl penstock-governance -am -Pratelimit-integration clean verify`，既有 billing-integration 会运行全部真实存储测试。新增 Lettuce 依赖为 Apache-2.0，由 Spring Boot BOM 锁定版本。Redis 只保存临时限流状态，重启丢失计数不影响权威财务事实，但会缩短限流保护。生产部署应使用专用受限命名空间与凭据，防止任意 Hash 写入，当前未完成 Redis Cluster 或 Sentinel 故障转移验收。

### 3.11 单实例管理登录

默认 `PENSTOCK_ADMIN_ENABLED=false`。仅允许单实例、同源 HTTPS，业务监听放在可信 TLS 终止代理后，仅代理可达，不对外提供明文 HTTP。使用独立可信主机，代理保留 `Origin`，不开放跨域，不缓存管理响应，不记录请求体、Cookie、令牌或 Set-Cookie；管理监听仍只用于探针和指标。

1. 离线为每个账号生成独立随机盐的 Argon2id PHC 哈希。参数与 `new Argon2PasswordEncoder(16, 32, 1, 19456, 2)` 一致：版本 19，19 MiB，2 轮，并行度 1，盐 16 字节、输出 32 字节，标准 Base64 不带填充。使用受控工具交互式读密码，禁止在命令行、仓库或日志传明文。
2. 通过 Secret 注入 `PENSTOCK_ADMIN_ACCOUNTS`，内容为 JSON 数组（1–64 项，最多 32768 个 UTF-16 单元）。每项 `username`（格式见 API §5.1）、`passwordHash`、`role`；`ADMIN` 不绑定租户，`TENANT_OWNER` 必须另设 `tenantId`（小写标准 UUID）。没有通配账号。该配置不验证租户存在性，部署方负责绑定核对。
3. 设置 `PENSTOCK_ADMIN_ORIGIN` 为浏览器访问的精确 HTTPS origin，例如 `https://console.example`，不含路径、末尾斜线或凭据。再设置 `PENSTOCK_ADMIN_ENABLED=true` 并启动 JAR。缺少账号、重复用户名、角色绑定或哈希格式不合法、来源配置错误均拒绝启动。按 [API §5.1](./04-api-design.md#51-认证与权限) 调用登录、当前用户、登出；不要禁用 Secure Cookie 以便本地开发。

| 资源 | 固定上限与行为 |
| --- | --- |
| 登录体 | 4096 字节、30 秒，超过限制拒绝 |
| Argon2id | `admin-password` 最多 2 个工作线程，每线程排队 4 项，队满 503；另预留 JVM 和直接内存开销 |
| 登录保护 | 进程滚动 60 秒最多受理 60 次，含未知用户名；同一已配置账号连续 5 次失败（相邻间隔小于 15 分钟）锁定 15 分钟，锁定中正确密码也拒绝，成功重置计数。429 建议保守等待 900 秒；代理另做来源限流 |
| 会话 | 最多 1024 个，不挤掉其他有效会话，容量不足返回 503；登录后固定 30 分钟，过期查询或下次成功验证时回收 |

账号和角色仅启动加载，撤销或轮换须更新 Secret 并重启。重启让全部会话失效，也清空登录保护；不支持滚动升级保留会话或多副本共享锁定。`admin.audit` 记录直连端地址（使用代理时是代理地址），部署方负责日志采集、保留和访问控制。日志丢失不触发事务回滚；不能作为要求持久、原子审计的业务写入方案。无管理数据库或 Redis 依赖。

### 3.12 非流式收费入口

阶段 A 受控验证，非生产发布。`penstock.gateway.billed-enabled`（环境变量 `PENSTOCK_BILLED_GATEWAY_ENABLED`）默认 `false`，与 `development-enabled` 同时为真时启动失败。仅业务监听允许[两个非流式 POST](./04-api-design.md#收费请求契约)，不开放模型列表。不要让反向代理重试、跟随重定向、合并重复头或记录正文及凭据；使用 TLS 并在代理侧限制并发、来源和请求体。管理会话不参与收费鉴权。

**可复现验证**：在仓库根目录运行 `./mvnw -B -ntp clean verify`、`python -I scripts/smoke_billed.py`（需 Docker）。脚本只使用回环临时容器、一次性凭据和模拟上游；测试夹具初始化的账号及余额不是运行时能力。

**部署前置**：

1. 在独立 PG16 主库上由迁移所有者使用 Flyway `-locations=filesystem:penstock-governance/src/main/resources/db/billing migrate` 后用同一位置 `validate`，确认 V1–V7 全部成功。数据库地址与迁移凭据通过外部受控环境注入迁移工具，不交给网关。部署前核对 WAL 持久化、备份、`fsync` 和 `full_page_writes`。JAR 不运行迁移，也不替代 Flyway 校验。
2. 单独创建无成员关系、无所有权及特权的登录角色，限制到目标库。由迁移所有者对该库执行 `psql -X -v runtime_role=billed_runtime -f penstock-bootstrap/src/test/resources/billed-runtime.sql`（替换角色名）。只授予两个 schema 的 USAGE 和 `lookup_key`、`prepare_invocation`、`dispatch_invocation`、`abort_invocation`、`record_usage`、`settle` 六个函数。**不要**对该角色再运行通用 `deploy/billing-grants.sql`。连接每次借出检查这些函数、直接表权限、schema 创建权、主要角色特权及主库持久化条件，检查失败拒绝操作。部署方仍须审计角色继承、列授权、其他 schema 和权限变更；检查不能避免检查后撤权。
3. 独立受信操作服务通过 §3.7–3.8 的操作角色和函数开户、入账并签发有模型/协议授权的 Key，记录租户及 Key UUID，安全分发一次性明文。签发方与网关注入相同的随机 pepper（UTF-8 字节 32–1024，不做 Base64 解码）。网关不持有迁移或操作凭据，不自动开户、充值、签发或解除 UNKNOWN。
4. Redis 7 使用专用实例和 ACL 用户，重置既有授权后仅允许 `~pen:*:rl:* +eval +time +hlen +hgetall +hdel +hincrby +expire +ping +hello`，独立设置凭据。PG 和 Redis 均默认开启校验证书的 TLS，只有字面地址 `127.0.0.1` 可显式设 `tls: false` 做本地验证。禁止使用管理员或匿名用户。
5. 从受控环境提供下列占位值，用 `--spring.config.additional-location=file:...` 加载独立配置。每个列表须在同一配置源中完整提供，不能用另一个源只覆盖列表中的凭据字段；使用环境变量占位符注入。收费不需要开发访问 Key。路由、权限策略与价格只在启动时绑定，更新后重启；无通配策略或默认价格。

```yaml
penstock:
  gateway:
    billed-enabled: true
    default-max-tokens: 200
    models:
      - name: text-local
        max-output-tokens: 500
        channels:
          - id: fixed
            protocol: OPENAI
            base-url: ${UPSTREAM_ORIGIN}
            physical-model: ${UPSTREAM_MODEL}
            api-key: ${UPSTREAM_KEY}
  billing:
    pepper: ${KEY_PEPPER}
    database: ${BILLING_DATABASE}
    postgres:
      host: ${PG_HOST}
      port: 5432
      username: ${PG_RUNTIME_USER}
      password: ${PG_RUNTIME_PASSWORD}
    redis:
      host: ${REDIS_HOST}
      port: 6379
      username: ${REDIS_LIMIT_USER}
      password: ${REDIS_LIMIT_PASSWORD}
    prices:
      - model: text-local
        channel-id: fixed
        version: v1
        input-token-limit: 1000
        input-price: 1500
        output-price: 2500
    limits:
      - tenant-id: ${TENANT_UUID}
        key-id: ${KEY_UUID}
        rpm: 30
        tpm: 60000
```

每模型恰好一个渠道和一条按模型名、渠道 ID 精确匹配的价格（1–128 个模型）。价格版本为 1–64 位 ASCII 字母、数字、`_` 或 `-`，单价为每百万 Token 的非负整数 micros，缺失拒绝，显式零价允许。输入预留与最大输出各 1–1,000,000，TPM 和预扣按输入上限加本次 `max_tokens`，不是输入估算。`limits` 为 1–4096 个不重复的 `(tenant-id,key-id)`，RPM/TPM 均须显式提供，范围见 §3.10。缺策略或存储异常返回 503，不放行；本地 429 带 Redis 返回的整秒重试建议。重试仍计窗口，后续失败不补偿。

| 资源 | 收费运行边界 |
| --- | --- |
| HTTP | 请求体 10 MiB、30 秒；JSON 上游响应 10 MiB。沿用 §3.6 的连接数、等候队列、默认 Token 数与超时；非流式 `first-token-timeout` 覆盖整次响应，`max-duration` 最多 300 秒。仅 `singleAttempt`，忽略开发 `max-attempts`，无传输重试或回退 |
| 编解码 | 独立 2 线程、每线程最多排队 16 项；指纹与预检见 §3.9 |
| PG | R2DBC 池初始 0，最多 16，等待队列 32，借用 3 秒，建连和锁等待 2 秒，语句 4 秒，单步 5 秒，不重试。`r2dbc-pool` 与传递依赖 `reactor-pool` 由 Boot BOM 管理，均 Apache-2.0，纳入 SBOM 扫描 |
| Redis | 启动建立一个连接，连接及命令时限 2 秒，队列 128，断连不重放、不自动重连；恢复服务后重启网关。停机关闭连接、客户端、连接池与调度器 |

探针正常不表示 PG 授权、Redis ACL 或真实上游可用。首次启用先在隔离环境验证。若已派发且结果不明，保留冻结额，暂停该租户新调用；不要换号重发。用操作角色按 §3.7 执行过期恢复、核对事件及证据，再经审批处置 UNKNOWN。无自动恢复调度，不能把客户端取消等同于上游未执行。

## 4. 优雅停机与滚动发布

```mermaid
sequenceDiagram
    participant K as 编排平台
    participant N as 网关节点
    participant R as Redis/上游
    K->>N: SIGTERM
    N->>N: readiness → OUT_OF_SERVICE
    K->>K: 负载均衡摘除流量（等待传播）
    N->>N: 停止接收新请求
    N->>N: 等待在途 SSE 流完成（上限 60s）
    N->>N: 等待在途请求的持久账务提交完成
    N->>N: 关闭 EventLoop 与连接池
    N-->>K: 退出（0）
```

- 收到 `SIGTERM` 后立即将 readiness 置为 `OUT_OF_SERVICE`；在途流允许继续完成，超过最大排空时间（默认 60s）后强制取消并触发 Reconcile。
- 停机不改变已提交的 PostgreSQL 账务状态；未确认请求保留持久依据，过期后由 §3.7 的恢复扫描处理（仅人工操作角色可执行，周期调度与告警待交付）。
- 滚动发布采用 `maxUnavailable=0`、`maxSurge=1`；数据库迁移遵循 expand-contract，应用先兼容新旧两版 schema。
- 节点崩溃时没有预扣键 TTL 兜底：DISPATCHED/UNKNOWN 请求的冻结额保留，不会因 Redis 或预扣 TTL 自动消失，并阻止该租户新预扣。恢复扫描只向人工操作角色授予执行权限且当前仅有内部方法，周期调度、告警与鉴权管理入口待交付；V4 只读对账不自动修复。

---

## 5. SLO 与告警

> 表内数字在脚手架完成后须通过固定环境的压测与故障演练校准。项目尚无实现和实测数据时，这些值是待验证目标，不代表当前可用性或性能承诺。基准测试方法见 `07-testing-strategy.md` §4.1。

| SLI / SLO | 目标 | 告警条件（示例） |
| :--- | :--- | :--- |
| 请求成功率（非 5xx） | >= 99.9% / 30 天 | 5 分钟成功率 < 99.5% |
| 网关额外 TTFT 损耗 P99 | < 10ms | 持续 5 分钟 > 20ms |
| TTFT P95（按逻辑模型） | 因模型而异，以基线为准 | 相对 7 天基线上升 > 50% |
| 配置热更新时效 | P99 < 1s | 节点 epoch 落后 > 2 分钟 |
| 持久账务写入延迟 | P99 < 10s | PostgreSQL 写入延迟 > 60s 持续 5 分钟 |
| 渠道熔断 | — | 任一渠道进入 OPEN 持续 > 1 分钟 |
| Redis 可用性 | 99.95% | 任一节点 `penstock_redis_errors_total` 持续增长 |
| 上游鉴权错误 | — | `channel_auth_error` 计数 > 0 |

---

## 6. 运维 Runbook

| 场景 | 处置步骤 |
| :--- | :--- |
| **Redis 不可用** | 1) 检查连接与 Sentinel 主从切换；2) 确认限流组件按 fail-closed 拒绝（无 fail-open）；3) Redis 只保存临时限流状态，恢复后无需重建账务余额。仅收费入口装配限流，未收费开发入口不受影响。 |
| **Redis 数据丢失** | Redis 只保存临时限流状态，丢失计数会缩短限流保护，不影响 PostgreSQL 权威账务；从 AOF/副本恢复，不得以 Redis 重建余额。 |
| **PostgreSQL 不可用** | PostgreSQL 是权威账务，收费调用必须 fail-closed：拒绝且不调用上游，不得放行后补账。恢复后先核对数据库与迁移/授权状态，控制面按依赖错误处理；收费入口仅按 §3.12 显式装配。 |
| **账务写入延迟** | 检查 PostgreSQL 写入延迟与连接；收费调用按 fail-closed 拒绝，不放行。当前无独立账单队列、周期恢复或账务告警指标（待交付）。 |
| **渠道大面积熔断** | 查看 `penstock_circuit_state` 与上游状态页；必要时在控制台禁用故障渠道或调整优先级；确认备用渠道健康；恢复后等待半开探测。 |
| **渠道 401/403 告警** | 核对渠道 API Key 是否过期/被吊销；在控制台重置 Key；确认新 Key 连通性测试通过。 |
| **配置不同步** | 查看 `/system/config-version` 与各节点 epoch；触发 `POST /system/config-sync`；若仍不一致，检查 Redis Pub/Sub 连通性并重启异常节点。 |
| **护栏误拦截/漏拦截** | 调整词库并发布（自动重建 AC 自动机）；观察 `penstock_guardrail_blocked_total`；必要时临时禁用规则。 |
| **语义缓存异常命中** | 在控制台按租户/模型清理缓存；检查阈值与 `context_hash`/`params_hash` 配置；关闭对应逻辑模型的缓存开关。 |
| **UNKNOWN 冻结（节点崩溃/过期）** | 不会因 Redis 或预扣键 600s TTL 自动失效：DISPATCHED/UNKNOWN 保留冻结额，并阻止该租户新预扣。审计处置只能走内部 `resolve_unknown`（SETTLE/WAIVE），要求操作者 UUID、稳定操作号、固定原因和证据摘要；仅人工操作角色有执行权限，管理 HTTP API、操作者认证与审批入口待交付，不得直接退款。 |

---

## 7. 容量规划参考

| 资源 | 10,000 并发 SSE 连接估算 |
| :--- | :--- |
| 文件描述符 | ≥ 65,535（单连接双向 socket + 上游连接） |
| 堆外内存 | 单连接缓冲 ~ 8–32KB，预留 ≥ 1GB 并监控 Netty 泄漏 |
| EventLoop 线程 | CPU 核数（如 8 核） |
| 上游连接池 | 按渠道配置 `maxConnections`，共享 Reactor Netty 连接池 |
| Redis QPS | 每请求约 2–4 次限流 Lua 调用（RPM、TPM），压测确认单实例容量 |

---

## 8. 备份与恢复

- **PostgreSQL**：每日全量备份 + WAL 归档（PITR）；恢复演练每季度一次。
- **Redis**：AOF everysec + 主从；只保存临时限流状态，不保存权威账务，丢失计数不影响 PostgreSQL 账务。
- **配置导出**：控制面提供配置导出（JSON）能力（后续迭代），用于灾难恢复与迁移。
