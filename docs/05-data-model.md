# Penstock 数据模型与 Redis 键空间

> 状态：Draft · 版本：v0.2 · 更新：2026-12-22
> 本文档为 PostgreSQL 16（`pgvector`）表结构与 Redis Key/Lua 设计基线，落地时以 Flyway 迁移脚本（`penstock-bootstrap/src/main/resources/db/migration/`）为准。

---

## 1. 设计约定

- 主键使用 `BIGSERIAL`（`id`）；对外暴露的请求标识使用 UUIDv7（`request_id`）。
- 所有时间列使用 `TIMESTAMPTZ`，默认 `now()`。
- 金额使用 `BIGINT` 微美元（`micros`，1 USD = 1,000,000 micros）。
- 配置实体带 `version BIGINT`（乐观锁，每次更新 +1）。
- 密钥类字段只存密文或哈希：`*_ciphertext` + `*_kid`（信封加密），或 `*_hash`（SHA-256 + pepper）。
- 配置表为权威源；账单与审计表为只追加（append-only），按月分区。
- 所有业务表按 `tenant_id` 隔离查询；管理 API 必须带租户过滤条件。

---

## 2. PostgreSQL 表结构（DDL 草案）

### 2.0 已实现的独立持久账务组件

按 ADR-0012，权威账务使用 `penstock-governance/src/main/resources/db/billing/V1__durable_billing.sql`。该独立命名空间迁移尚未由 bootstrap 自动执行，也未接入开发调用入口。本文其余 `tenant.balance_micros` 快照、Redis 权威余额、TTL 预扣与 Stream 写账部分为已被替代的历史草案，不能用于收费部署。

| 对象 | 实际约束 |
| --- | --- |
| `billing.account` | UUID tenant_id，BIGINT 账面余额和冻结额，0 ≤ held ≤ balance |
| `billing.request` | 复合主键 tenant_id / request_id，不可变请求摘要、用量上下限与价格快照，持久状态和恢复期限 |
| `billing.checkpoint` | 每请求连续序号 1–4096，累计完整 input/output token 计数，final_usage 表示最终证据，无正文 |
| `billing.credit` | tenant_id / operation_id 唯一，正额入账，相同操作号不得改变金额 |
| `billing.event` | 非分区 UUID 主键，tenant_id / operation_id / kind / sequence 唯一，余额与冻结变动在同事务写入 |
| `billing.resolution` | V2 增量迁移，一次 UNKNOWN 处置对应稳定 operation_id、actor_id、SETTLE / WAIVE、固定原因和证据摘要，只追加且与财务变动同事务 |

V3 迁移撤销 PUBLIC 权限，仅审查的事务入口使用固定 search_path 的 SECURITY DEFINER。`deploy/billing-grants.sql` 为可信调用服务和人工操作服务分别授予必要函数，不授予直接写表和 schema 创建权限。角色不代表最终用户，跨租户授权仍由应用层负责。真实测试使用 Flyway 从 V1 升级、校验历史并验证低权限事务，默认应用不自动执行迁移。

所有变更调用数据库事务函数，锁顺序为账户后请求。预扣检查可用余额，输入与输出费用分别向上取整，使用 NUMERIC 中间结果避免 BIGINT 乘法溢出。最终结算不超过已持久预扣上限，不自动负余额扣款。事件、检查点和入账历史设置禁止 UPDATE/DELETE 的触发器。部署仍需采用非表所有者的最小权限角色，触发器不能约束超级用户。

恢复没有删除记录的 TTL。过期 RESERVED 只能在确认尚未 DISPATCHED 时释放，EVIDENCED 幂等结算，其他已调用但无法确定的请求进入 UNKNOWN 并保留冻结额。扫描批次最多 256，未知或未恢复的过期请求阻止同租户新预扣。查询缺失请求返回 empty，不能当作已结算。

V7 增量替换 `billing.recover`，按租户和请求顺序锁定候选账户，使用 `FOR UPDATE OF account SKIP LOCKED` 跳过其他事务正占用的账户，再锁请求。被跳过的请求保留原状态，等待后续恢复，不阻塞其他租户取得进展。每次恢复最多处理指定数量的请求，同批变更仍在同一事务提交。迁移保留既有函数身份、授权、SECURITY DEFINER 和固定 search_path，V1–V6 文件保持不变。

V4 新增只读 `billing.reconcile_accounts`，同一语句快照比较账户、事件和请求，返回正常账户及差异，以 tenant UUID 游标每页最多 256 条，并报告 UNKNOWN / 过期计数。内部 R2DBC 接口支持单租户与整页检查，仅人工操作角色可调用，不自动修复。历史聚合工作量仍随账本增长，未做生产规模性能承诺。

不变式为账户余额等于事件 balance_delta 总和，账户冻结额等于事件 held_delta 总和及所有非终态请求 reserved_micros 总和。应在同一数据库快照中对账。跨月投影必须以非分区事件 ID 去重，不能依赖分区键唯一约束实现全局去重。

### 2.0.1 已实现的独立 Virtual Key 组件

V5 在 `identity` schema 创建 `tenant_access`、`virtual_key` 和只追加 `audit`，租户使用引用 `billing.account` 的 UUID。下节 bigint 租户表仍是尚未落地的历史草案，控制面接入前需统一标识。

实际 Key 前缀为 `sk-pen-` 加 16 位小写十六进制，长度 23，秘密为下划线后的 64 位十六进制。`key_hash` 为 SHA-256(完整 Key UTF-8 字节 + pepper) 的 32 字节，表中没有明文字段。Key 带最多 128 个模型名与 OPENAI / ANTHROPIC 协议白名单，空列表默认拒绝。模型名最多 128 字符，Key 可有 expires_at、enabled 与版本号。每次鉴权无缓存查询，过期使用数据库 statement_timestamp。

管理函数原子追加 ISSUE / DISABLE / SUSPEND / RESUME 审计，包含 tenant_id、operation_id、actor_id、key_id 及禁用预期版本。身份表不向服务角色开放 SELECT 或写入，运行角色只执行 lookup_key，操作角色只执行管理函数，PUBLIC 无权限。所有特权函数固定 search_path。后续管理 API 负责操作者认证与租户授权，内部服务不替代这些检查。

### 2.0.2 已实现的内部非流式调用绑定

V6 新增只追加 `billing.invocation`，以 tenant_id / request_id 为复合主键并引用账务请求，保存 owner_id、key_id、key_version、logical_model、protocol、channel_id 和 pricing_version。owner_id 为每次订阅生成的 UUID，用于限制异常和取消清理范围，不作为最终用户凭证。

`prepare_invocation` 在同一事务校验 Key、预扣并插入调用绑定，已有同号请求一律冲突。`dispatch_invocation` 在账户锁内复查 Key 禁用、数据库时间过期、租户与权限，成功提交后应用才调用上游。`abort_invocation` 仅清理匹配所有者，RESERVED 释放，DISPATCHED 转 UNKNOWN，EVIDENCED 按持久最终证据结算。数据库取消可能留下未知提交结果，仍需过期恢复。三个入口采用固定 search_path 的 SECURITY DEFINER，仅可信运行服务获执行权限，PUBLIC 无权限。内部组件不自动开放收费 HTTP。

### 2.0.3 已实现的单实例管理身份

[ADR-0018](./adr/0018-admin-session-boundary.md) 使用启动时注入的只读账号目录，键为唯一用户名。每项包含 Argon2id PHC 哈希、角色和可选租户 UUID（仅 `TENANT_OWNER` 必填，沿用 V5 的标识类型，不查询或创建租户）。不复用 Virtual Key 或账务角色。

进程内保存会话标识、已验证身份、CSRF Token、绝对到期时间和独立的登录失败计数、锁定截止时间、滚动窗口。重启清空，审计输出到结构化日志。没有新建 PostgreSQL 表、Redis Key 或 Flyway 迁移；下文 `admin_user`、`admin_api_token` 和 `admin_audit_log` 仍是草案。

### 2.1 租户、管理员与 Virtual Key

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE tenant (
    id              BIGSERIAL PRIMARY KEY,
    code            VARCHAR(64)  NOT NULL UNIQUE,
    name            VARCHAR(128) NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | SUSPENDED
    balance_micros  BIGINT       NOT NULL DEFAULT 0,          -- Redis 余额的周期快照
    balance_snapshot_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE admin_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,                      -- Argon2id
    role          VARCHAR(32)  NOT NULL,                      -- ADMIN | TENANT_OWNER
    tenant_id     BIGINT REFERENCES tenant(id),               -- TENANT_OWNER 必填
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    failed_attempts INT        NOT NULL DEFAULT 0,
    locked_until  TIMESTAMPTZ,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE admin_api_token (
    id          BIGSERIAL PRIMARY KEY,
    admin_user_id BIGINT NOT NULL REFERENCES admin_user(id) ON DELETE CASCADE,
    name        VARCHAR(128) NOT NULL,
    token_prefix VARCHAR(16) NOT NULL UNIQUE,
    token_hash  CHAR(64) NOT NULL,
    expires_at  TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE virtual_key (
    id             BIGSERIAL PRIMARY KEY,
    tenant_id      BIGINT NOT NULL REFERENCES tenant(id),
    name           VARCHAR(128) NOT NULL,
    key_prefix     VARCHAR(16) NOT NULL UNIQUE,               -- 如 sk-pen-a1b2c3d4
    key_hash       CHAR(64) NOT NULL,                         -- SHA-256(secret + pepper)
    allowed_models TEXT[] NOT NULL DEFAULT '{}',              -- 空数组 = 不允许任何模型
    rpm_limit      INTEGER,                                   -- NULL = 不限制
    tpm_limit      BIGINT,
    expires_at     TIMESTAMPTZ,
    enabled        BOOLEAN NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at   TIMESTAMPTZ,
    version        BIGINT NOT NULL DEFAULT 1
);
CREATE INDEX idx_vk_tenant ON virtual_key(tenant_id);
```

> 说明：`allowed_models` 为空数组表示不允许任何模型（最小权限）；控制台提供“全部模型”选项时写入当前全部启用的逻辑模型名，或在后续版本引入通配符 `*`（见 §6 未决问题）。

### 2.2 四层路由与渠道

```sql
CREATE TABLE routing_category (
    id   BIGSERIAL PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,        -- chat | embedding | mcp
    name VARCHAR(64) NOT NULL
);

CREATE TABLE routing_endpoint (
    id          BIGSERIAL PRIMARY KEY,
    category_id BIGINT NOT NULL REFERENCES routing_category(id),
    protocol    VARCHAR(16) NOT NULL,        -- OPENAI | ANTHROPIC | GEMINI
    path        VARCHAR(128) NOT NULL,       -- /v1/chat/completions ...
    enabled     BOOLEAN NOT NULL DEFAULT TRUE,
    version     BIGINT NOT NULL DEFAULT 1,
    UNIQUE (protocol, path)
);

CREATE TABLE logical_model (
    id                    BIGSERIAL PRIMARY KEY,
    name                  VARCHAR(128) NOT NULL UNIQUE,        -- 对外别名，如 coding-fast
    category_id           BIGINT NOT NULL REFERENCES routing_category(id),
    strategy              VARCHAR(32) NOT NULL DEFAULT 'WEIGHTED_RR', -- WEIGHTED_RR | COST_FIRST | LATENCY_EMA
    default_max_tokens    INTEGER NOT NULL DEFAULT 1024,
    max_output_tokens     INTEGER NOT NULL DEFAULT 8192,
    cache_enabled         BOOLEAN NOT NULL DEFAULT FALSE,
    cache_threshold       NUMERIC(4,3) NOT NULL DEFAULT 0.950,
    embedding_model       VARCHAR(128),                        -- 语义缓存使用的 embedding 逻辑模型
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    version               BIGINT NOT NULL DEFAULT 1,
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE logical_model_endpoint (
    logical_model_id BIGINT NOT NULL REFERENCES logical_model(id) ON DELETE CASCADE,
    endpoint_id      BIGINT NOT NULL REFERENCES routing_endpoint(id) ON DELETE CASCADE,
    PRIMARY KEY (logical_model_id, endpoint_id)
);

CREATE TABLE upstream_channel (
    id                              BIGSERIAL PRIMARY KEY,
    logical_model_id                BIGINT NOT NULL REFERENCES logical_model(id) ON DELETE CASCADE,
    name                            VARCHAR(128) NOT NULL,
    provider                        VARCHAR(16)  NOT NULL,     -- OPENAI | ANTHROPIC | GEMINI | DEEPSEEK
    base_url                        VARCHAR(512) NOT NULL,
    api_key_ciphertext              BYTEA        NOT NULL,     -- AES-256-GCM 密文
    api_key_kid                     VARCHAR(64)  NOT NULL,     -- 主密钥版本标识
    physical_model                  VARCHAR(128) NOT NULL,
    input_price_micros_per_million  BIGINT       NOT NULL DEFAULT 0,
    output_price_micros_per_million BIGINT       NOT NULL DEFAULT 0,
    weight                          INTEGER      NOT NULL DEFAULT 1 CHECK (weight > 0),
    priority                        INTEGER      NOT NULL DEFAULT 0,   -- 数值越小优先级越高
    ttft_timeout_ms                 INTEGER      NOT NULL DEFAULT 5000,
    idle_timeout_ms                 INTEGER      NOT NULL DEFAULT 15000,
    enabled                         BOOLEAN      NOT NULL DEFAULT TRUE,
    version                         BIGINT       NOT NULL DEFAULT 1,
    updated_at                      TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_channel_lm ON upstream_channel(logical_model_id, priority);
```

### 2.3 额度调整与账单

```sql
CREATE TABLE quota_topup (
    id            BIGSERIAL PRIMARY KEY,
    tenant_id     BIGINT NOT NULL REFERENCES tenant(id),
    amount_micros BIGINT NOT NULL,                -- 正数充值，负数扣减
    reason        VARCHAR(255) NOT NULL,
    operator_id   BIGINT REFERENCES admin_user(id),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_topup_tenant_time ON quota_topup(tenant_id, created_at);

CREATE TABLE usage_ledger (
    id                BIGSERIAL,
    request_id        VARCHAR(36) NOT NULL,
    trace_id          VARCHAR(32),
    tenant_id         BIGINT      NOT NULL,
    key_id            BIGINT      NOT NULL,
    logical_model     VARCHAR(128) NOT NULL,
    channel_id        BIGINT,
    protocol_in       VARCHAR(16) NOT NULL,
    protocol_out      VARCHAR(16),
    prompt_tokens     INTEGER     NOT NULL DEFAULT 0,
    completion_tokens INTEGER     NOT NULL DEFAULT 0,
    usage_estimated   BOOLEAN     NOT NULL DEFAULT FALSE,
    cost_micros       BIGINT      NOT NULL DEFAULT 0,
    reserved_micros   BIGINT      NOT NULL DEFAULT 0,
    saved_micros      BIGINT      NOT NULL DEFAULT 0,
    ttft_ms           INTEGER,
    total_ms          INTEGER     NOT NULL,
    status            VARCHAR(24) NOT NULL,   -- SUCCESS | CANCELLED | ABORTED | UPSTREAM_ERROR | RATE_LIMITED | GUARDRAIL_BLOCKED | CACHE_HIT | ...
    fallback_count    SMALLINT    NOT NULL DEFAULT 0,
    cache_hit         BOOLEAN     NOT NULL DEFAULT FALSE,
    error_code        VARCHAR(64),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

-- 按月创建分区，例如：
CREATE TABLE usage_ledger_2026_12 PARTITION OF usage_ledger
    FOR VALUES FROM ('2026-12-01 00:00:00+00') TO ('2027-01-01 00:00:00+00');

CREATE UNIQUE INDEX uq_ledger_request ON usage_ledger(request_id, created_at);
CREATE INDEX idx_ledger_tenant_time ON usage_ledger(tenant_id, created_at DESC);
CREATE INDEX idx_ledger_key_time    ON usage_ledger(key_id, created_at DESC);
CREATE INDEX idx_ledger_trace       ON usage_ledger(trace_id);
```

- 写入器按 `request_id` 幂等写入（`ON CONFLICT (request_id, created_at) DO NOTHING` 或在应用层去重）。
- 分区维护：定时任务提前创建下月分区；历史分区按保留策略归档/删除（默认保留 12 个月，可配置）。

### 2.4 MCP

```sql
CREATE TABLE mcp_server (
    id            BIGSERIAL PRIMARY KEY,
    workspace     VARCHAR(64) NOT NULL,
    code          VARCHAR(16) NOT NULL,          -- 命名空间前缀，<= 16 字符
    name          VARCHAR(128) NOT NULL,
    transport     VARCHAR(16) NOT NULL,          -- STREAMABLE_HTTP | SSE
    url           VARCHAR(512) NOT NULL,
    auth_ciphertext BYTEA,
    auth_kid      VARCHAR(64),
    enabled       BOOLEAN NOT NULL DEFAULT TRUE,
    health_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN', -- UNKNOWN | HEALTHY | UNHEALTHY
    last_health_at TIMESTAMPTZ,
    version       BIGINT NOT NULL DEFAULT 1,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (workspace, code)
);

CREATE TABLE mcp_tool_acl (
    id            BIGSERIAL PRIMARY KEY,
    key_id        BIGINT NOT NULL REFERENCES virtual_key(id) ON DELETE CASCADE,
    server_id     BIGINT NOT NULL REFERENCES mcp_server(id) ON DELETE CASCADE,
    tool_name     VARCHAR(128) NOT NULL,          -- 工具名或 '*'
    allowed       BOOLEAN NOT NULL DEFAULT FALSE,
    qps_limit     INTEGER,                        -- NULL = 不限制
    deny_patterns JSONB NOT NULL DEFAULT '[]',    -- [{"name":"...","regex":"..."}]
    version       BIGINT NOT NULL DEFAULT 1,
    UNIQUE (key_id, server_id, tool_name)
);

CREATE TABLE mcp_audit_log (
    id                 BIGSERIAL,
    request_id         VARCHAR(36) NOT NULL,
    tenant_id          BIGINT NOT NULL,
    key_id             BIGINT NOT NULL,
    workspace          VARCHAR(64) NOT NULL,
    server_code        VARCHAR(16) NOT NULL,
    tool_name          VARCHAR(128) NOT NULL,
    arguments_redacted JSONB,
    result_summary     JSONB,
    duration_ms        INTEGER NOT NULL,
    status             VARCHAR(24) NOT NULL,      -- SUCCESS | DENIED | RATE_LIMITED | BLOCKED | UPSTREAM_ERROR
    error_code         VARCHAR(64),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_mcp_audit_key_time ON mcp_audit_log(key_id, created_at DESC);
```

### 2.5 护栏与语义缓存

```sql
CREATE TABLE guardrail_keyword (
    id        BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT REFERENCES tenant(id),       -- NULL = 全局
    keyword   VARCHAR(255) NOT NULL,
    action    VARCHAR(16)  NOT NULL,              -- BLOCK | ALERT | MASK
    category  VARCHAR(64),
    enabled   BOOLEAN NOT NULL DEFAULT TRUE,
    version   BIGINT NOT NULL DEFAULT 1
);

CREATE TABLE guardrail_pii_rule (
    id                  BIGSERIAL PRIMARY KEY,
    rule_code           VARCHAR(64)  NOT NULL UNIQUE, -- PHONE_CN | ID_CARD_CN | EMAIL | API_KEY_*
    pattern             VARCHAR(512) NOT NULL,
    enabled             BOOLEAN NOT NULL DEFAULT TRUE,
    restore_on_response BOOLEAN NOT NULL DEFAULT TRUE,
    version             BIGINT NOT NULL DEFAULT 1
);

CREATE TABLE semantic_cache (
    id                BIGSERIAL PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    logical_model     VARCHAR(128) NOT NULL,
    system_prompt_hash CHAR(64)    NOT NULL,
    context_hash      CHAR(64)     NOT NULL,
    params_hash       CHAR(64)     NOT NULL,
    prompt_text       TEXT         NOT NULL,      -- 规范化后的最新 user 文本（已脱敏）
    embedding         vector(1536) NOT NULL,
    response_text     TEXT         NOT NULL,      -- 含 PII 占位符的响应文本
    finish_reason     VARCHAR(32)  NOT NULL DEFAULT 'stop',
    completion_tokens INTEGER      NOT NULL,
    hit_count         INTEGER      NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_hit_at       TIMESTAMPTZ,
    expires_at        TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_sc_scope ON semantic_cache(
    tenant_id, logical_model, system_prompt_hash, context_hash, params_hash, expires_at
);
CREATE INDEX idx_sc_embedding ON semantic_cache
    USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);
```

### 2.6 管理审计

```sql
CREATE TABLE admin_audit_log (
    id            BIGSERIAL PRIMARY KEY,
    operator_id   BIGINT,
    operator_role VARCHAR(32),
    action        VARCHAR(64)  NOT NULL,          -- CREATE | UPDATE | DELETE | LOGIN | QUOTA_ADJUST ...
    resource_type VARCHAR(64)  NOT NULL,
    resource_id   VARCHAR(64),
    tenant_id     BIGINT,
    before_json   JSONB,
    after_json    JSONB,                          -- 敏感字段已脱敏
    ip            VARCHAR(64),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_admin_audit_time ON admin_audit_log(created_at DESC);
```

---

## 3. Redis 键空间与 Lua 设计

本节余额、预扣、结算及账单 Stream 内容为 ADR-0012 替代的历史草案，尚未实现。Redis 不再是权威账务存储，当前只保留限流、缓存与通知方向。实际账务表和函数见 §2.0。

### 3.0 已实现的限流键

ADR-0017 的实际 Key 为 `pen:{tenantId}:rl:{keyId}:rpm` 与 `pen:{tenantId}:rl:{keyId}:tpm`，标识仅接受 UUID。Lua 内置于 `penstock-governance/src/main/java/io/penstock/governance/ratelimit/RateLimitScript.java`，Redis TIME 决定秒字段。每维最多 61 桶，保留 now-60 到 now，起始秒加 61 秒失效，以保守覆盖滚动 60 秒，最多多限制约一秒。成功准入刷新 120 秒 TTL，拒绝不增加计数、不刷新 TTL。增量与限额不超过 1,000,000,000,000，超过 61 字段、非法整数及未来桶拒绝，先验证再修改。

RPM 与 TPM 各自原子执行，后续 PG 预扣失败不退款，不与财务事务跨库原子化。Redis 不存储财务事实，重启丢失限流状态可能缩短保护窗口。组件尚未接入身份策略存储、收费或 HTTP。下表仍含未来规划和旧财务草案，当前限流以本段和实际 Lua 为准。

### 3.1 键空间

| Key 模式 | 类型 | TTL | 说明 |
| :--- | :--- | :--- | :--- |
| `pen:{{{tenantId}}}:balance` | String（int64 micros） | 无 | 租户热余额（权威值） |
| `pen:{{{tenantId}}}:rl:{keyId}:rpm` | Hash（秒桶 → 计数） | 120s | RPM 60 秒滑动窗口 |
| `pen:{{{tenantId}}}:rl:{keyId}:tpm` | Hash（秒桶 → Token 数） | 120s | TPM 60 秒滑动窗口 |
| `pen:{{{tenantId}}}:rl:tool:{keyId}:{serverCode}:{toolName}` | Hash（秒桶 → 计数） | 10s | MCP 工具级 QPS（1 秒窗口） |
| `pen:{{{tenantId}}}:reserve:{requestId}` | Hash | 600s | `{keyId, reserved, ts}` 预扣记录 |
| `pen:ledger:stream` | Stream | MAXLEN ~ 1,000,000 | 账单事件缓冲（消费组 `penstock-writer`） |
| `pen:mcp:session:{clientSessionId}` | Hash | 1h（滑动） | `{serverCode: upstreamSessionId, ...}` |
| `pen:config:events` | Pub/Sub channel | — | 配置变更广播 |
| `pen:config:epoch` | String（int64） | 无 | 全局配置纪元 |
| `pen:node:{nodeId}:heartbeat` | String | 30s | 节点存活心跳（节点列表/告警） |

- 多键 Lua 使用 `{tenantId}` Hash Tag 保证同槽，兼容 Redis Cluster（首期部署以 Sentinel 为主）。
- 实际限流时间桶字段来自 Redis `TIME`，保守保留 `now-60 .. now` 最多 61 个桶，规则见 §3.0。

### 3.2 Reserve Lua（伪代码）

```lua
-- KEYS[1] = pen:{tenant}:balance
-- KEYS[2] = pen:{tenant}:rl:{keyId}:tpm
-- KEYS[3] = pen:{tenant}:reserve:{requestId}
-- ARGV[1] = tpmLimit (-1 = 不限制)
-- ARGV[2] = reservedTokens
-- ARGV[3] = reservedMicros
-- ARGV[4] = reserveTtlSeconds
-- ARGV[5] = keyId
-- 说明：RPM 已在 Filter 3（RpmFilter）单独完成，本脚本只负责 TPM + 余额预扣。

local t = redis.call('TIME')
local now = tonumber(t[1])
local windowStart = now - 59

local fields = redis.call('HGETALL', KEYS[2])
local tpmSum = 0
for i = 1, #fields, 2 do
  local bucket = tonumber(fields[i])
  local value = tonumber(fields[i + 1])
  if bucket < windowStart then
    redis.call('HDEL', KEYS[2], fields[i])
  else
    tpmSum = tpmSum + value
  end
end

if tonumber(ARGV[1]) >= 0 and tpmSum + tonumber(ARGV[2]) > tonumber(ARGV[1]) then
  return {'TPM_LIMIT_EXCEEDED', tostring(60 - (now % 60))}
end

local balance = tonumber(redis.call('GET', KEYS[1]) or '0')
local reserved = tonumber(ARGV[3])
if balance < reserved then
  return {'QUOTA_EXHAUSTED', tostring(balance)}
end

redis.call('DECRBY', KEYS[1], reserved)
redis.call('HINCRBY', KEYS[2], now, tonumber(ARGV[2]))
redis.call('HSET', KEYS[3], 'keyId', ARGV[5], 'reserved', ARGV[3], 'ts', now)
redis.call('PEXPIRE', KEYS[2], 120000)
redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[4]) * 1000)

return {'OK', tostring(balance - reserved)}
```

> RPM 检查使用独立 Lua（Filter 3），只读写 `rpm` Hash 并返回计数结果；Reserve（Filter 7）不重复计入 RPM。

### 3.3 Reconcile Lua（伪代码）

```lua
-- KEYS[1] = pen:{tenant}:balance
-- KEYS[2] = pen:{tenant}:reserve:{requestId}
-- ARGV[1] = actualMicros

if redis.call('EXISTS', KEYS[2]) == 0 then
  return {'ALREADY_SETTLED', '0', redis.call('GET', KEYS[1]) or '0'}
end

local reserved = tonumber(redis.call('HGET', KEYS[2], 'reserved'))
local actual = tonumber(ARGV[1])
local delta = reserved - actual

if delta ~= 0 then
  redis.call('INCRBY', KEYS[1], delta)
end
redis.call('DEL', KEYS[2])

return {'SETTLED', tostring(delta), redis.call('GET', KEYS[1]) or '0'}
```

Reconcile 成功后，由调用方执行 `XADD pen:ledger:stream MAXLEN ~ 1000000 * ...` 写入账单事件。若 `XADD` 失败则本地重试并告警。

### 3.4 账单事件字段（Stream 消息）

```json
{
  "request_id": "0193...",
  "trace_id": "4bf92f...",
  "tenant_id": 12,
  "key_id": 101,
  "logical_model": "coding-fast",
  "channel_id": 42,
  "protocol_in": "ANTHROPIC",
  "protocol_out": "OPENAI",
  "prompt_tokens": 120,
  "completion_tokens": 340,
  "usage_estimated": false,
  "cost_micros": 1520,
  "reserved_micros": 2048,
  "saved_micros": 0,
  "ttft_ms": 412,
  "total_ms": 2380,
  "status": "SUCCESS",
  "fallback_count": 1,
  "cache_hit": false,
  "error_code": null,
  "created_at": "2026-12-22T08:00:00Z"
}
```

---

## 4. 数据一致性与维护

下表为原 Redis 账务草案。当前财务恢复以 §2.0 的 PG 事务、持久请求及事件不变式为准，余额快照不能替代完整账本。

| 主题 | 方案 |
| :--- | :--- |
| 余额快照 | 后台任务每 30 秒把 Redis 余额批量回写 `tenant.balance_micros`（仅对变更租户） |
| 日终对账 | `Σ(quota_topup.amount_micros) − Σ(usage_ledger.cost_micros)` 对比 Redis 余额，漂移告警 |
| 账单幂等 | 当前幂等键/唯一约束设计未定；需按 ADR-0009 选择稳定 `event_id`，并解决月分区下全局去重限制 |
| 分区维护 | 定时任务提前创建下月分区；历史分区按保留策略归档（默认 12 个月） |
| 迁移 | Flyway 版本化迁移；破坏性变更采用 expand-contract（先加列/双写，再切读，最后删旧列） |
| 备份 | PostgreSQL 每日全量 + WAL 归档；Redis AOF + 副本 |

---

## 5. 索引与查询模式

| 查询 | 使用索引 |
| :--- | :--- |
| 账单按租户/时间检索 | `idx_ledger_tenant_time` |
| 账单按 Key/时间检索 | `idx_ledger_key_time` |
| 按 TraceId 定位调用 | `idx_ledger_trace` |
| 语义缓存作用域过滤 + 向量排序 | `idx_sc_scope` + `idx_sc_embedding` |
| 渠道按逻辑模型加载 | `idx_channel_lm` |

> 向量检索说明：`idx_sc_scope` 先做等值过滤，再在过滤结果上按 HNSW 排序；若租户/模型过滤选择性很高导致 HNSW 召回不足，可开启 pgvector 迭代索引扫描（`SET LOCAL hnsw.iterative_scan = relaxed_order`）或按租户分区。

---

## 6. 跨域不变式与待补模型

- 账单事件必须携带稳定的 `event_id`，不能只依赖 `request_id` 作为所有事件的全局幂等键，因为一个请求可能产生额度调整、结算和补偿等不同事件。
- `usage_ledger` 的月分区唯一键必须包含分区键。若要求 `request_id` 全局唯一，应选用独立幂等登记表、非分区事件索引表或经验证的等价设计，避免仅靠跨分区唯一索引声明实现不存在的保证。
- Reserve/Reconcile 状态和账单事件写入的原子关系仍待 ADR-0009 决定。此处现有 Lua 伪代码不能单独证明账单不会丢失。
- 配置发布需要可追溯的不可变版本/快照和发布记录，具体表结构待 ADR-0010 Accepted 后补齐。配置变更 Outbox 应与配置事务同库提交，避免只在应用内存中保留待发布消息。

## 7. 未决问题

1. `virtual_key.allowed_models` 是否需要通配符 `*` 表示全部模型（当前为空数组即拒绝所有）。
2. `semantic_cache.embedding` 固定 1536 维；若后续支持不同维度 embedding 模型，需要分表或列类型迁移方案。
3. `mcp_audit_log` 是否需要与 `usage_ledger` 一样通过 Redis Stream 缓冲写入（当前设计为异步有界队列批量写）。
