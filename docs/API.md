# ai-api-center API 文档

> OpenAI 兼容排队中间件，位于多个 DSH 客户端实例与 vLLM 后端之间。
> 本文档所有端点、字段、错误码、响应头取值均以源码为准核对。

---

## 目录

1. [概述](#1-概述)
2. [快速开始](#2-快速开始)
3. [OpenAI 兼容网关 API](#3-openai-兼容网关-api)
4. [错误与排队语义](#4-错误与排队语义)
5. [准入模型说明](#5-准入模型说明)
6. [Token 记账、配额限速、响应缓存与失败重试](#6-token-记账配额限速响应缓存与失败重试)
7. [管理后台使用指南](#7-管理后台使用指南)
8. [用户门户](#8-用户门户)
9. [管理 HTTP 接口](#9-管理-http-接口)
10. [部署注意事项](#10-部署注意事项)

---

## 1. 概述

`ai-api-center` 是一个 OpenAI 兼容的排队中间件，部署在多个 DeepSeek Harness（DSH）客户端实例与一个或多个 vLLM 后端之间。它对每个请求执行：

- **会话并发控制**：按 API Key 配置同一 `x-session-id` 会话的在途请求上限（默认 1，即严格串行）。
- **后端槽位控制**：每个 vLLM 后端配置容量（`capacity`），同一时刻 in-flight 请求数不超过容量。
- **按权重分配份额**：多个 API Key 按权重比例获得服务机会（加权公平）。权重为**双层**：有效权重 = 用户权重 + Key 权重（各 0-9，见 5.4）。
- **忙时排队**：会话路径忙时返回 `503 + Retry-After`，客户端按指示重试；无会话路径槽位满返回 `429` 快速失败。
- **Token 用量记账**：逐请求记录 prompt/completion token 数（见 §6.1）。
- **配额与限速**：每 Key 可配日 token 配额、RPM、TPM，超限 429（见 §6.2）。
- **精确响应缓存**：非流式 + temperature=0 的相同请求进程内 LRU 缓存，命中直接回放（见 §6.3）。
- **失败自动重试**：上游 5xx / 连接失败时自动换后端重试，客户端无感（见 §6.4）。

服务端不维护常驻队列与排队位置——排队由客户端重试行为承载，每次重试重新走一遍准入判定。

### 架构

```
+------------------+     +------------------+     +------------------+
|   DSH 实例 A     |     |   DSH 实例 B     |     |  curl / SDK      |
|  (带 x-session-id)|    |  (带 x-session-id)|    |  (无 session)    |
+--------+---------+     +--------+---------+     +--------+---------+
         |                        |                        |
         | Authorization: Bearer sk-ac-...                  |
         | x-session-id: <会话ID>                           |
         v                        v                        v
+---------------------------------------------------------------+
|                 ai-api-center 网关 (:8090)                     |
|                                                                |
|  /v1/**  OpenAI 兼容端点                                       |
|    |                                                           |
|    v                                                           |
|  +-------------------+     +-------------------+              |
|  | 鉴权 (ApiKeyService)|    | 请求规模估算       |              |
|  | SHA-256 查表       |    | RequestEstimator  |              |
|  +--------+----------+     +--------+----------+              |
|           |                        |                           |
|           v                        v                           |
|  +--------------------------------------------------------+   |
|  | 准入调度 (AdmissionScheduler)                          |   |
|  |  - 会话并发上限检查 (AdmissionState)                    |   |
|  |  - 后端槽位检查 + 等级门槛过滤                          |   |
|  |  - 加权公平配额 (WeightedFairnessGate)                  |   |
|  |  - 选最少在途后端                                       |   |
|  +--------+-----------------------------------------------+   |
|           |  放行 / 拒绝(503+Retry-After 或 429)               |
|           v                                                    |
|  +-------------------+                                        |
|  | 转发 (HTTP/1.1)    |                                        |
|  | 原始字节透传        |                                        |
|  | SSE 逐块透传        |                                        |
|  | 上游 Key 替换       |                                        |
|  +--------+----------+                                        |
|           |                                                    |
+-----------+----------------------------------------------------+
            |
            v
+------------------+     +------------------+
| vLLM 后端 1      |     | vLLM 后端 2      |
| (capacity=1)     |     | (capacity=2)     |
| max_num_seqs=1   |     |                  |
+------------------+     +------------------+
```

### 关键约束

- 转发使用 **HTTP/1.1**（JDK HttpClient 默认对明文 HTTP 尝试 h2c 升级，vLLM 前置的 uvicorn/starlette 对该升级支持不完整，表现为上游读不到请求体并返回 400）。
- 请求体按**原始字节**转发，不重新序列化（避免丢字段、改变顺序与数字精度）。
- SSE 流式响应**逐块透传**，结束判定以协议终结标记 `data: [DONE]` 为准，不依赖读取到流末尾。
- 槽位在**转发结束后**释放（不能在收到响应头时释放——那时 vLLM 仍在生成）。

---

## 2. 快速开始

### 2.1 前置条件

- JDK 17 或更高版本
- Maven 3.9
- 依赖 `jaravel-vendor` 0.1.3（坐标 `io.github.lijialong1313`），由 Maven 中央仓库自动解析

### 2.2 构建与运行

```powershell
cd server
mvn clean package -DskipTests
java -jar target/ai-api-center.jar
```

首次启动自动建表（`admin_users` / `api_keys` / `backend_pools` / `jobs` / `failed_jobs` / `settings` / `access_requests` / `request_logs`），SQLite 数据文件默认位于 `data/ai-api-center.db`。

| 地址 | 说明 |
|---|---|
| `http://127.0.0.1:8090/healthz` | 健康探针 |
| `http://127.0.0.1:8090/admin` | 管理后台 |
| `http://127.0.0.1:8090/v1/chat/completions` | OpenAI 兼容端点 |

### 2.3 环境变量配置表

所有配置项通过环境变量注入（优先级：环境变量 > `application-local.yml` > `application.yml`）。

| 变量 | 默认值 | 作用 | 生产建议 |
|---|---|---|---|
| `SERVER_PORT` | `8090` | 监听端口 | 部署包通常设 80，配合 nginx 反代 |
| `APP_DB_PATH` | `data/ai-api-center.db` | SQLite 数据文件路径 | 生产固定路径，便于备份 |
| `JARAVEL_KEY` | `please-set-JARAVEL_KEY-in-production` | JWT 验签 / Cookie 加密 / 验证码的母密钥；多实例必须一致 | **必设**：随机 64 位十六进制；改了会使现有会话失效 |
| `JWT_SECRET` | `change-me-in-production-32-bytes-min!!` | JWT 签名密钥 | **必设**：生产更换默认值，至少 32 字节 |
| `JWT_TTL_MS` | `86400000` | JWT 有效期（毫秒），默认 24 小时 | 一般无需改 |
| `QUEUE_DRIVER` | `sync` | 队列驱动：`sync`（内存）/ `database`（jobs 表）/ `redis` | 单机无 Redis 用 `sync` 或 `database`；多机有 Redis 用 `redis` |
| `REDIS_ENABLED` | `false` | 是否装配 Redis 缓存 | 有 Redis 时设 `true` |
| `REDIS_HOST` | `127.0.0.1` | Redis 主机 | 按需 |
| `REDIS_PORT` | `6379` | Redis 端口 | 按需 |
| `REDIS_PASSWORD` | （空） | Redis 密码 | 按需 |
| `REDIS_DATABASE` | `0` | Redis 数据库编号 | 按需 |
| `CACHE_STORE` | `array` | 缓存存储：`array`（内存）/ `database` / `redis` | 单机用 `array`；多机无 Redis 用 `database` |
| `SSO_ENABLED` | `true` | 统一身份认证开关 | 生产保持 `true` |
| `SSO_BASE_URL` | `https://auth.gcu.edu.cn` | 认证系统基址 | 按需 |
| `SSO_CLIENT_ID` | （空） | 认证系统分配的 client_id | **必设** |
| `SSO_CLIENT_SECRET` | （空） | 认证系统分配的 client_secret | **必设** |
| `SSO_REDIRECT_URI` | （空） | 回调地址，必须与认证系统登记一致；留空则按当前请求推导 | 生产显式设置 |
| `SSO_CALLBACK_URL` | `/admin` | 登录成功后的落点 | 一般无需改 |
| `SSO_ADMIN_ROLES` | `教师,教职工` | 允许进后台的角色（逗号分隔，任一命中即可） | 一般无需改 |
| `ADMIN_AUTH_ENABLED` | `true` | 管理后台认证开关 | 生产必须 `true`；`false` 跳过认证仅供本机联调 |
| `BOOTSTRAP_ADMIN_STAFF_NO` | `2019095` | 启动时确保存在的管理员工号；留空关闭 | 改为实际管理员工号 |
| `BOOTSTRAP_ADMIN_NAME` | （空） | 该工号的显示名称，留空使用工号 | 按需 |
| `RETRY_AFTER_MAX_SECONDS` | `600` | 忙时 Retry-After 上限（秒） | 按实际排队时长调整 |
| `RETRY_MAX_ATTEMPTS` | `2` | 上游转发失败重试次数（0=不重试），详见 §6.3 | 按上游稳定性调整 |
| `RETRY_BASE_BACKOFF_MILLIS` | `500` | 重试退避基数（毫秒），指数退避，详见 §6.3 | 一般无需改 |
| `RESPONSE_CACHE_ENABLED` | `true` | 响应缓存总开关，详见 §6.4 | 生产保持 `true` |
| `RESPONSE_CACHE_MAX_ENTRIES` | `500` | 响应缓存容量上限（条） | 按内存调整 |
| `RESPONSE_CACHE_TTL_SECONDS` | `3600` | 响应缓存条目 TTL（秒） | 按缓存价值调整 |
| `FORWARD_TIMEOUT` | `1800000` | 转发超时（毫秒），默认 30 分钟 | 一般无需改 |

### 2.4 本地配置

仓库内只保留占位符。真实凭证写入 `application-local.yml`（已在 `.gitignore` 中），模板见 `application-local.yml.example`。

```yaml
app:
  sso:
    client-id: "<认证系统分配的 client_id>"
    client-secret: "<认证系统分配的 client_secret>"
```

---

## 3. OpenAI 兼容网关 API

### 3.0 通用说明

所有 `/v1/**` 端点由 `OpenAiGatewayController.proxy` 统一处理，行为一致：

- **鉴权**：`Authorization: Bearer <key>`，Key 格式为 `sk-ac-` + 32 字节 URL-safe Base64（无 padding）。
- **会话标识**：可选 `x-session-id` 头。携带时走会话串行准入路径（忙时 503 + Retry-After）；不携带时按普通网关处理（槽位满 429 快速失败）。
- **请求体**：原始字节透传到后端同名路径，查询串也原样保留。
- **上游鉴权**：客户端提交的是本系统颁发的 `sk-ac-*`，vLLM 不予识别；转发时若后端配置了上游 `api_key`，则替换为 `Bearer <后端api_key>`，头名默认 `Authorization`（可配）。
- **Content-Type**：透传客户端的 `Content-Type`（缺省 `application/json`）与 `Accept`（缺省 `application/json`）。
- **会话头透传**：请求确实携带 `x-session-id` 时，该头会透传给上游，便于后端日志串联。
- **转发超时**：30 分钟（`FORWARD_TIMEOUT`）。
- **流空闲看门狗**：SSE 转发期间若连续 **300 秒**未收到上游任何字节，看门狗主动关闭上游流以释放会话与槽位（防止上游假死后资源被长期占用）。正常生成不受影响——只要还有字节到达就持续刷新计时。

### 3.1 POST /v1/chat/completions

DSH 主用端点。支持流式（SSE）与非流式响应。

**请求头**

| 头 | 必需 | 说明 |
|---|---|---|
| `Authorization` | 是 | `Bearer sk-ac-...` |
| `x-session-id` | 否 | 会话标识。携带→会话串行准入；不携带→匿名网关模式 |
| `Content-Type` | 是 | `application/json` |

**请求体示例**

```json
{
  "model": "qwen2.5-72b-instruct",
  "messages": [
    {"role": "system", "content": "You are a helpful assistant."},
    {"role": "user", "content": "Hello"}
  ],
  "stream": true,
  "max_tokens": 2048
}
```

**curl 示例**

```bash
curl -X POST http://127.0.0.1:8090/v1/chat/completions \
  -H "Authorization: Bearer sk-ac-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" \
  -H "Content-Type: application/json" \
  -H "x-session-id: dsh-session-001" \
  -d '{"model":"qwen2.5-72b-instruct","messages":[{"role":"user","content":"Hello"}],"stream":true}'
```

**Python openai SDK 示例**

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:8090/v1",
    api_key="sk-ac-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
    default_headers={"x-session-id": "dsh-session-001"},
)

response = client.chat.completions.create(
    model="qwen2.5-72b-instruct",
    messages=[{"role": "user", "content": "Hello"}],
    stream=True,
)
for chunk in response:
    print(chunk.choices[0].delta.content or "", end="")
```

**响应示例（非流式）**

```json
{
  "id": "chatcmpl-xxx",
  "object": "chat.completion",
  "model": "qwen2.5-72b-instruct",
  "choices": [{"index": 0, "message": {"role": "assistant", "content": "Hello!"}}],
  "usage": {"prompt_tokens": 20, "completion_tokens": 5, "total_tokens": 25}
}
```

**响应示例（流式 SSE）**

上游返回 `Content-Type: text/event-stream` 时，网关逐块透传并额外附加两个头：

```
Cache-Control: no-cache
X-Accel-Buffering: no
```

### 3.2 POST /v1/completions

文本补全端点，行为与 `/v1/chat/completions` 一致。

### 3.3 POST /v1/embeddings

向量化端点，行为与 `/v1/chat/completions` 一致。

**请求体示例**

```json
{
  "model": "bge-m3",
  "input": ["Hello world", "你好世界"]
}
```

**curl 示例**

```bash
curl -X POST http://127.0.0.1:8090/v1/embeddings \
  -H "Authorization: Bearer sk-ac-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" \
  -H "Content-Type: application/json" \
  -d '{"model":"bge-m3","input":["Hello world"]}'
```

### 3.4 GET /v1/models

模型列表端点。**不携带 `x-session-id`**（curl / SDK 拉取模型列表的典型场景），走匿名网关模式。

**curl 示例**

```bash
curl http://127.0.0.1:8090/v1/models \
  -H "Authorization: Bearer sk-ac-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
```

**响应示例**

```json
{
  "object": "list",
  "data": [
    {"id": "qwen2.5-72b-instruct", "object": "model", "owned_by": "vllm"}
  ]
}
```

### 3.5 错误响应格式

错误响应体有两种形态，**按状态码区分**，客户端解析时需分别处理：

**① 排队类（429 / 503）— OpenAI 风格包装体**

```json
{"error": {"message": "错误描述", "type": "错误类型", "code": "错误代码"}}
```

- **429**（匿名路径槽位满）：`type` 固定为 `rate_limited`，`code` 为 `backend_full` 或 `level_blocked`，与 `X-Queue-Reason` 头一致。**不带 `retry_after` 字段**（客户端自行退避）。
- **503**（会话路径忙时）：`type` 固定为 `queue_full`，以数字字段 `retry_after`（秒）替代 `code`，与 `Retry-After` 头数值一致。

**② 其余错误（401 / 403 / 502）— 扁平体**

鉴权、终态与转发失败使用 `ResponseBuilder.error`，体为纯 `{"message": "错误描述"}`，**无 type/code 包装**：

```json
{"message": "API Key 无效或已停用"}
```

**判定建议**：先读 HTTP 状态码——429/503 走 `error.type` + `error.code|retry_after`；401/403/502 只读 `message`。

---

## 4. 错误与排队语义

### 4.1 错误码总表

| 状态码 | 触发条件 | 响应头 | 响应体 message | 客户端行为 |
|---|---|---|---|---|
| **401** | 缺少 `Authorization` 头；或 Key 无效/已停用 | — | `缺少 Authorization: Bearer <api-key>` 或 `API Key 无效或已停用` | 检查 Key 是否正确、是否被停用 |
| **403** | Key 已停用（终态；双层权重下 `weight=0` 不再触发 403，仅影响份额） | — | `该 API Key 已停用` | 不重试，联系管理员 |
| **429** | 匿名请求（无 `x-session-id`）且后端槽位已满或等级不足；或触发配额/限速（RPM/TPM/日配额，见 §6.2） | `X-Queue-Reason`；限速时另有 `Retry-After` | `所有后端繁忙，请稍后重试` 或限速提示 | 槽位满自行退避；限速按 Retry-After 重试 |
| **503** | 携带 `x-session-id` 的请求忙时 | `Retry-After`（秒）、`X-Queue-Reason` | `排队中，请按 Retry-After 重试` | 按 Retry-After 秒数重试 |
| **502** | 转发到后端失败（构造请求失败或上游不可达） | — | `构造转发请求失败` 或 `转发到后端失败：<backendId>` | 稍后重试或检查后端 |

### 4.2 X-Queue-Reason 取值

`X-Queue-Reason` 头只使用 ASCII 标识（HTTP 头只能承载 ISO-8859-1 字符，中文会导致 503 变为 500）。

**503 路径（携带 x-session-id）的全部取值：**

| X-Queue-Reason | 触发条件 | 内部中文原因 |
|---|---|---|
| `session_busy` | 同一会话已有在途请求达上限 | 同一会话已有在途请求 |
| `backend_full` | 所有 GPU 后端已满 | 所有 GPU 后端已满 |
| `level_blocked` | Key 等级不足以使用当前空闲后端 | 该 Key 等级不足以使用当前空闲后端 |
| `weight_round_wait` | 本轮由其他 Key 服务（权重配额） | 本轮由其他 Key 服务 |
| `slot_race` | 槽位竞争失败 | 槽位竞争失败，稍后重试 |
| `queued` | 其他排队情形（兜底） | — |

**429 路径（匿名）的全部取值：**

| X-Queue-Reason | 触发条件 |
|---|---|
| `backend_full` | 后端槽位已满或槽位竞争失败 |
| `level_blocked` | Key 等级不足（内部原因含「等级」时） |

### 4.3 Retry-After 语义

- **仅出现在 503**（会话路径），单位秒，整数。
- 429（匿名路径）**不带 Retry-After**——客户端自行决定退避节奏。
- 403（终态）**不带 Retry-After**——不引导客户端重试。
- 估算逻辑：按上下文规模估算排队时长（对每个候选后端，取在途请求的预测服务时长之和并按容量折算，叠加本次请求自身的预测服务时长），换算为秒并附加 2 秒向上取整余量。无实测样本时按默认值（5000ms）估算；无法估算规模时退回启发式（`2 + 在途总数`）。本轮由其他 Key 服务时按 `ceil(2 * 权重和 / 本 Key 权重)` 给出更短间隔。结果夹在 1 秒与 `RETRY_AFTER_MAX_SECONDS`（默认 600）之间。

### 4.4 客户端正确重试伪代码

```python
import time
import requests

def call_gateway(url, headers, body, max_retries=30):
    for attempt in range(max_retries):
        resp = requests.post(url, headers=headers, json=body)

        if resp.status_code == 200:
            return resp.json()

        if resp.status_code == 503:
            # 会话路径忙时：按 Retry-After 重试
            retry_after = int(resp.headers.get("Retry-After", "5"))
            # 指数退避上限保护：不超过 Retry-After 值的 2 倍
            wait = min(retry_after, retry_after * 2)
            time.sleep(wait)
            continue

        if resp.status_code == 429:
            # 匿名路径槽位满：无 Retry-After，自行指数退避
            wait = min(2 ** attempt, 60)  # 上限 60 秒
            time.sleep(wait)
            continue

        if resp.status_code == 403:
            # 终态：不重试
            raise Exception(f"Key 已停用: {resp.json()}")

        if resp.status_code == 401:
            raise Exception(f"鉴权失败: {resp.json()}")

        if resp.status_code == 502:
            # 上游失败：短暂退避后重试
            time.sleep(5)
            continue

        # 其他错误：直接抛出
        resp.raise_for_status()

    raise Exception("超过最大重试次数")
```

---

## 5. 准入模型说明

### 5.1 会话并发上限（按 Key）

每个 API Key 配置 `concurrency` 字段（`api_keys.concurrency`），表示同一 `x-session-id` 会话允许的在途请求数：

- **默认 1**：严格串行——同一会话同时只有一个请求在处理，后发者排队（503 + Retry-After）。
- **调到 2 或 3**：同会话请求可并行进入，排队消失。DSH 首次对话偶发 503（`X-Queue-Reason: session_busy`）即因默认串行——DSH 会在同一会话内并发发多个请求（主请求 + 后台自动起标题等），把并发上限调高即可解决。
- 该上限只约束同一会话，不影响后端槽位保护。是准入层的软限，不是后端的硬限。

### 5.2 后端槽位

每个 vLLM 后端配置 `capacity`（`backend_pools.capacity`），表示同一时刻允许的 in-flight 请求数：

- 大多数后端容量为 1（`max_num_seqs=1`），个别可能为 2 或更高。
- **容量应对齐 vLLM 的 `max_num_seqs`** 配置。
- 槽位在转发期间占用，转发结束后释放（包含收到响应头、转发失败、客户端断开三种路径）。
- 容量变更在下一轮调度时生效（回源间隔 5 秒）。

### 5.3 等级门槛

- 每个 API Key 有 `level`（0-99，数值越大等级越高）。
- 每个后端有 `min_level`（0 表示不限制）。
- 准入时只考虑 `min_level <= keyLevel` 的后端。所有有空槽的后端均因等级门槛不可用时，返回等级不足原因，不放行到不该给它使用的后端。

### 5.4 按权重分配份额（双层权重）

**有效权重 = clamp(用户权重 + Key 权重)**，即 `UserAdminService.effectiveWeight(key)` = `clampWeight(key.weight + owner.weight)`，`clampWeight` 夹在 [0, 9]（`WEIGHT_MIN=0` / `WEIGHT_MAX=9`）。Key 归属用户（`owner_id`）时叠加该用户权重；无归属 Key 只用 Key 自身权重。用户侧任何页面不渲染权重，权重只在管理端「用户与权重」页调整。

`WeightedFairnessGate` 采用配额制，将有效权重理解为长期服务比例：

- 设已服务总数 `t`、本 Key 已服务 `s`、本 Key 有效权重 `w`、有效权重之和 `W`。
- `ideal = (t + 1) * w / W`；`s < ideal` → 放行，否则本轮不服务。
- 统计窗口 60 秒，窗口到期后计数清零（使权重调整后的新比例不被旧数据延续，同时避免浮点精度下降）。
- 高权重 Key 获得更高服务比例，低权重 Key 有保底执行机会。
- **停用与权重解耦**：`enabled=false` 是唯一停用开关；`weight=0` 不再导致 Key 被拒（旧版 `weight<=0→1` 的纠正已移除），只影响份额比例。

### 5.5 后端选择规则

在等级允许且有空闲槽位的后端中，选取在途请求数最少的一个（天然负载均衡）。各后端容量均为 1 时，该规则等价于轮转。

### 5.6 匿名网关模式（无 x-session-id）

不携带 `x-session-id` 的请求走 `decideAnonymous`：

- **不登记会话、不做会话串行、不参与权重配额**——只受槽位容量约束。
- 有空槽 → 立即放行；槽位已满或等级不足 → 429 快速失败（**不带 Retry-After**）。
- Key 已停用（`enabled=false`）→ 403 终态。注意 `weight=0` 不再是终态条件（双层权重下 0 权重仅影响份额），调度器对「无可用 Key 记录」仍返回 403。
- 请求不会向下游透传 `x-session-id`（请求里本就没有该头）。

### 5.7 排队时长估算与实测自校正

三个组件协作（均在 `app/scheduler` 包）：

| 组件 | 职责 |
|---|---|
| `RequestEstimator` | 请求体折算为估算 token 数：中文按约 3 字节/字符、其余字符按约 4 字符/token 启发式计算，并计入 `max_tokens`（或 `max_completion_tokens`）作为生成长度上界 |
| `BackendLatencyModel` | 按上下文规模分桶（<2k / 2k–8k / 8k–32k / 32k–128k / ≥128k）维护各桶实测时长的指数滑动平均（EMA，α=0.25）；维护校正因子 `k = EMA(实测/预测)`（夹在 [0.5, 2]）；估算 = 桶 EMA（无样本回退全局均值、再回退默认 5000ms）× k，下限 100ms |
| `AdmissionScheduler` | 拒绝时按模型估算排队秒数；准入时登记预测时长，释放时上报实测时长驱动模型自校正 |

模型状态保存在进程内存中，适用于单实例部署；进程重启后从默认值重新学习。

---

## 6. Token 记账、配额限速、响应缓存与失败重试

本章描述四项增强功能：逐请求 token 用量记账（§6.1）、每 Key 配额与限速（§6.2）、精确响应缓存（§6.3）、失败自动重试（§6.4）。四项功能对客户端**完全透明**——客户端无需修改任何请求头或请求体，网关内部自动完成记账、限速判定、缓存回放与失败重试。

### 6.1 逐请求 Token 用量记账

每个经网关转发的请求，其上游响应中的 `usage` 字段会被解析并写入 `request_logs` 表：

| 字段 | 说明 |
|---|---|
| `prompt_tokens` | 输入 token 数（上游 `usage.prompt_tokens`） |
| `completion_tokens` | 输出 token 数（上游 `usage.completion_tokens`） |

**流式请求**：网关在转发时自动注入 `stream_options: {"include_usage": true}`（若客户端未携带），使 vLLM 在最后一块 SSE 帧中附带 usage 数据。网关逐帧扫描，取最后一个含 `usage` 的帧解析落库。

**兜底语义**：上游未返回 usage（如旧版 vLLM）或格式异常时，记账为 0 token——**绝不阻断主流程**，与日志「写失败静默」原则一致。

**管理后台**：7 天统计页（`/admin/stats`）新增「总 token 消耗」聚合列（prompt + completion 求和），窗口内总量展示（非按日分组）。

### 6.2 每 Key 配额与限速

每个 API Key 可独立配置三类限制（管理后台「API Key 管理」页面编辑），全部在准入之后、转发之前检查，**不占准入槽位**：

| 字段 | 含义 | 0 的语义 | 超限响应 |
|---|---|---|---|
| `rpm_limit` | 每分钟请求数上限（60 秒滑动窗口） | 不限 | 429 + `Retry-After: 60` |
| `tpm_limit` | 每分钟 token 数上限（60 秒滑动窗口） | 不限 | 429 + `Retry-After: 60` |
| `quota_tokens` | 当日 token 总配额（prompt + completion 累计） | 不限 | 429 + `Retry-After: 3600` |

**检查顺序**：RPM → TPM → 日配额。任一超限即拒绝，响应体复用现有 429 格式（`{"error":{"message":"...","type":"rate_limited","code":"..."}}`），`code` 取值为 `rpm` / `tpm` / `quota`（与 `X-Queue-Reason` 头一致）。

**计数语义**：
- RPM 在检查通过时**预占**一个名额（在途请求也被计数），避免并发请求绕过上限。
- TPM 与日配额在响应成功后**回填**真实 token 数（依赖 §6.1 的解析结果）。
- 三阈值全为 0 时热路径快速返回，不产生任何状态。

**进程内计数**：限速计数只存内存（`ConcurrentHashMap`），进程重启后窗口计数归零。滑动窗口本身只有 60 秒，重启损失可忽略；日配额是「软上限」语义（防滥用而非精确计费），重启后当天重新累计。

**跨日重置**：日配额按服务器本地日期（`LocalDate.now()`）判定，跨日自动归零。

### 6.3 精确响应缓存

非流式 + `temperature=0` 的 `POST /v1/chat/completions` 请求，进程内 LRU 缓存响应。命中的请求直接回放，**不经过准入队列**（不占槽位、不转发上游）。

**缓存条件**（全部满足才缓存）：
1. 路径为 `POST /v1/chat/completions`；
2. 非流式（请求体无 `stream: true` 且 Accept 不含 `text/event-stream`）；
3. `temperature == 0` 或缺失（后端默认 0）。

**缓存键**：SHA-256(model + messages + temperature + top_p + max_tokens + max_completion_tokens + stop + presence_penalty + frequency_penalty + response_format + tools + tool_choice)。只含影响输出的参数，客户端附加的无关字段不进键。

**命中响应**：直接回放缓存的响应体（`Content-Type: application/json`），附加响应头 `X-Cache: HIT`。未命中走正常链路，成功后存入缓存（`X-Cache: MISS` 或不带该头）。

**配置**（`application.yml` 的 `app.cache.response` 节，支持环境变量覆盖）：

| 配置项 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `enabled` | `RESPONSE_CACHE_ENABLED` | `true` | 总开关：false 时 get/put 均空操作 |
| `max-entries` | `RESPONSE_CACHE_MAX_ENTRIES` | `500` | 容量上限（条），超出淘汰最久未使用 |
| `ttl-seconds` | `RESPONSE_CACHE_TTL_SECONDS` | `3600` | 条目 TTL（秒），过期视为 miss |

**多实例注意**：缓存是进程内的，多实例部署时各实例缓存独立（命中率随实例数稀释，语义仍安全——temperature=0 的输出可复现，任实例回放结果一致）。

### 6.4 失败自动重试

上游 vLLM 后端返回 5xx 或连接类失败（拒绝 / 超时 / 中断）时，网关自动换另一个健康后端重试，对客户端**完全透明**——客户端无需修改任何请求，重试在网关内部完成。

**重试语义**（硬约束）：

| 约束 | 说明 |
|---|---|
| 不重新准入 | 重试只是换后端转发，不再进入 `AdmissionScheduler.decide()`——同会话的在途计数不会被多算 |
| 最多重试 2 次 | 1 次原始转发 + 2 次重试 = 最多转发 3 次（`app.retry.max-attempts`，默认 2） |
| 指数退避 | 第 i 次重试等 `base × 2^(i-1)` 毫秒（默认 500ms、1000ms，`app.retry.base-backoff-millis`） |
| 可重试失败 | 上游 5xx、连接类失败（`ConnectException` / `SocketTimeoutException` / `IOException`） |
| 不可重试 | 4xx 等客户端错误直接透传，不重试 |
| 流式限制 | 仅在向客户端写出第一个字节之前可重试；一旦开始写出 SSE 数据，后续失败不再重试（客户端已收到部分内容，重试会导致重复） |
| 后端选择 | 排除上次失败的后端，在其余健康后端中选在途最少者；无剩余可用后端时放弃重试 |

**配置**（`application.yml` 的 `app.retry` 节，支持环境变量覆盖）：

| 配置项 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| `max-attempts` | `RETRY_MAX_ATTEMPTS` | `2` | 最大重试次数（0=不重试） |
| `base-backoff-millis` | `RETRY_BASE_BACKOFF_MILLIS` | `500` | 退避基础等待毫秒 |

**日志**：每次重试记 INFO 日志（`[gateway] 转发失败重试: failedBackend=... retryAttempt=.../... reason=... → retryBackend=...`），运维可据此排查后端健康。

**与限速/缓存的交互**：重试发生在准入之后、转发环节内部——限速检查（§6.2）在重试循环之前已完成，缓存写入（§6.3）在重试成功之后执行。重试不触发额外的限速计数。

---

## 7. 管理后台使用指南

### 7.1 统一身份认证登录

管理后台登录完全走学校统一身份认证系统（OAuth2.0 授权码模式），**本系统不保存本地口令，也不接触用户口令**。

流程：

```
浏览器 → GET /admin/login
       → 302 到认证系统授权页（携带 client_id 与 redirect_uri）
       → 用户在认证系统完成登录（验证码等由认证方处理）
       → 302 回 GET /admin/sso/callback?code=...
       → 服务端用 code 换取 access_token，再用 token 取用户信息
       → 按学工号开通或更新 admin_users 记录
       → 签发 JWT，写入 HttpOnly Cookie（ac_admin_token，24 小时有效，SameSite=Lax）
       → 302 到 /admin
```

- **管理员判定**：认证系统返回的 `allRole` 命中 `app.sso.admin-roles`（默认 `教师,教职工`）时，本地记录角色为 `admin`，登录后进入管理后台 `/admin`；其余账号为 `user`，登录后进入**用户门户** `/portal`（选模型、提交访问申请、查看自己的 Key，见第 8 章）。纯学生账号不再落入 `/admin/forbidden` 死胡同；该提示页仅保留给**已登录但账号被停用**的场景，并新增「前往用户门户」入口。
- **登出**：`GET /admin/logout` → JWT 加入黑名单（立即失效）+ 清除 Cookie → 302 到 `/admin/login`。
- **未配置 SSO 时**：`/admin/login` 渲染提示页「统一身份认证尚未配置（app.sso.client-id / client-secret），无法登录。」

### 7.2 页面功能总览

管理后台共 8 个页面，侧栏按「接入 → 调度 → 治理」顺序排列：

| 页面 | 路径 | 用途 |
|---|---|---|
| 控制台 | `/admin` | 概览统计 + 快速开始三步 + 部署模式对照 |
| API Key 管理 | `/admin/api-keys` | 新建/修改/启停/删除 Key，权重与等级 |
| GPU 后端管理 | `/admin/backends` | vLLM 后端容量、健康检查、启停 |
| 访问申请 | `/admin/requests` | 审批用户「选模型 + 填用途」的接入申请 |
| 用户与权重 | `/admin/users-manage` | 全部账号列表 + 用户权重调整（0-9） |
| 用量统计 | `/admin/stats` | 7 天窗口聚合 + 手动清理 |
| 系统设置 | `/admin/settings` | 健康巡检阈值与间隔、手动触发巡检 |
| 管理员管理 | `/admin/users` | 管理员账号的增删改与最后管理员守卫 |

#### 控制台（/admin）

概览统计：可用 Key 数 / 全部 Key 数、参与调度后端数 / 全部后端数、可用槽位总数、可用管理员数。快速开始三步指引。部署模式对照表（单机/多机 × 有/无 Redis 对应的队列驱动选择）。

#### API Key 管理（/admin/api-keys）

- 列表展示全部 Key 及其名称、权重、等级、会话并发上限与启用状态，明文默认打码。
- **新建 Key**：生成 `sk-ac-` 前缀的随机值（32 字节 URL-safe Base64），页面提供复制（明文仅显示一次）。
- **重新生成 Key 明文**：保留名称、权重、等级、会话并发上限与启用状态，旧值立即失效。
- **修改**：名称 / 权重（0-9，双层权重语义见 5.4）/ 等级（0-99）/ 会话并发上限（1-32）/ 启用状态。
- **删除 Key**（物理删除）。
- 权重或启停状态变更后立即使调度器缓存失效，下一次准入判定即读取到新配置。

**API Key 字段含义：**

| 字段 | 范围 | 说明 |
|---|---|---|
| `weight` | 0-9 | Key 权重（`clampWeight` 夹在 [0,9]）。**停用由 `enabled` 独占**；`weight=0` 仅表示「无额外份额」，Key 仍可在有保底额度时被服务。有效权重 = clamp(用户权重 + Key 权重)，见 5.4 |
| `level` | 0-99 | Key 等级，数值越大等级越高；用于分级调度（只能使用 `min_level <= level` 的后端） |
| `concurrency` | 1-32 | 会话并发上限，默认 1（严格串行）。`<1` 会被纠正为 1 |
| `enabled` | — | 启用/停用。停用后该 Key 的请求返回 403（终态，不引导重试） |
| `owner_id` | — | Key 归属用户（管理员审批访问申请时自动挂载；手工新建可不填） |

#### GPU 后端管理（/admin/backends）

- 列表展示全部后端及其容量、等级门槛、健康状态。
- **新建后端**：`backendId`（唯一标识，留空自动生成 `gpu-xxxxxxxx`）、`name`、`baseUrl`（vLLM OpenAI 兼容端点）、`capacity`（并发容量，默认 1，min 1 max 64）、`healthPath`（默认 `/health`）、`apiKey`（上游 API Key，留空表示不鉴权）、`defaultModel`、`minLevel`（最低 Key 等级，0 表示不限制，min 0 max 99）。
- **编辑**：名称 / 地址 / 容量 / 健康路径 / 上游 Key / 主模型 / 等级门槛。上游 Key 与主模型遵循「**未提交=不改，提交空串=清空**」语义：表单始终提交该字段，因此**留空提交=清空**（上游 Key 清空后转发透传客户端 Key；主模型清空后回落默认）。服务端对 `label` / `apiKey` / `defaultModel` 三个字段保留空串语义（不做空串→null 转换），以区分「没传」与「传了空串」。
- **启用/禁用**：禁用后调度器不再向其放行。
- **手动健康检查**：向 `base_url + health_path` 发 GET；返回 404 时回退探测 `/v1/models`（部分 vLLM 部署只开放后者）。任一探测返回 2xx 即视为健康。结果写回 `last_health_status`（`UNKNOWN` / `HEALTHY` / `UNHEALTHY`）与 `last_checked_at`。
- **删除后端**。删除会**同步清除调度器中该后端的容量与准入状态**（避免已删后端的陈旧容量残留影响调度判定）。删除结果如实回显：成功→`后端已删除`，id 不存在→`后端不存在或删除失败`。

**后端字段含义：**

| 字段 | 说明 |
|---|---|
| `capacity` | 并发容量，应对齐 vLLM 的 `max_num_seqs`。默认 1 |
| `health_path` | 健康检查路径，默认 `/health`；404 时回退 `/v1/models` |
| `auth_header` | 上游鉴权头名，默认 `Authorization`（可配，如某些网关用 `X-API-Key`）。值为 `Bearer <api_key>` 形式。**仅存库生效**：当前 create/update 服务层未开放该字段写入（`resolvedAuthHeader()` 空值恒回退 `Authorization`），管理界面亦无此输入框 |
| `api_key` | 上游 API Key。客户端提交的是本系统颁发的 `sk-ac-*`，vLLM 不予识别；转发时替换为后端自身的 Key。为空表示上游不鉴权 |
| `min_level` | 最低 Key 等级，0 表示不限制。Key 等级低于此值的请求不会被调度到该后端 |
| `default_model` | 默认模型名（供参考，不影响转发——模型名由客户端请求体指定） |
| `consecutive_failures` | 连续探测失败计数（达 `gpu.health.fail_threshold` 自动下线，恢复后清零） |
| `last_health_status` | 最近探测结果：`UNKNOWN` / `HEALTHY` / `UNHEALTHY` |

#### 访问申请（/admin/requests）

用户通过认证系统登录并提交「选模型 + 填用途」的接入申请后，管理员在此审批：

- **待审批表**：列出所有 `PENDING` 申请（用户、模型、用途、提交时间），每行提供「批准 / 驳回」按钮。
- **批准**：自动为该用户生成一个 `sk-ac-*` Key（名称 `user-<userId>-<model>`、权重 1、等级 0、并发 1、`owner_id` 挂该用户），明文在结果横幅中**仅展示一次**。重复批准（申请不存在或非 PENDING）回显「申请不存在或已处理」。
- **驳回**：写入 `REJECTED` 状态与审批备注，回显「已驳回」。
- **全部申请表**：含已批准/已驳回/待审批三种状态（`APPROVED` / `REJECTED` / `PENDING`）与审批时间、备注。

#### 用户与权重（/admin/users-manage）

- 列表展示全部账号（学工号、姓名、学院、角色、状态、**权重**、最近登录）。
- **权重调整**：每行内嵌数字输入框（0-9）+ 保存按钮，提交后 302 回显「权重已更新」。权重 0-9 钳制，超出范围按边界收敛。
- **双层权重语义**：有效权重 = clamp(用户权重 + Key 权重)，夹在 [0, 9]（`WEIGHT_MIN=0`/`WEIGHT_MAX=9`，见 5.4）。`weight=0` 表示「无额外份额」而非停用——停用由 Key 的 `enabled` 开关独占。用户侧任何页面不渲染权重。
- 该页面是**全部账号**（含 admin 与 user），与「管理员管理」页（`/admin/users`，仅管理员账号治理）分工不同。

#### 用量统计（/admin/stats）

- **7 天窗口聚合**（需求 6）：总请求、放行（`ADMITTED`）、不合法请求（`ILLEGAL_NO_SESSION`，缺 `x-session-id`）、排队置空（`QUEUE_ABANDONED`/abandoned 标记）、准入拒绝（`REJECTED`）、转发失败（`FORWARD_ERROR`）六类计数。埋点在 `OpenAiGatewayController` 落库（`RequestLogService.record`，写失败静默不阻断请求）。
- **等待与执行时间**：平均/最大排队等待毫秒、平均/最大执行毫秒（仅放行记录）。
- **数据保留与清理**（需求 7）：统计窗口 7 天，保留窗口 14 天；提供「立即清理过期日志」按钮（只清 `request_logs` 统计类数据，**绝不碰** `api_keys` / `admin_users` 主数据）。定时任务每小时自动清理一次。
- **统计口径**（向管理员声明的启发式约定）：不合法请求 = 携带合法 Key 但缺 `x-session-id`；排队置空 = 503 后同会话窗口内无放行记录（服务端无法直接感知客户端放弃，属启发式推断）；等待时间 = 准入决策点到放行；执行时间 = 转发起点到响应体读完。

#### 系统设置（/admin/settings）

- **健康巡检阈值**（需求 3/4）：`gpu.health.fail_threshold`（连续失败达该次数自动下线后端，默认 3，最小 1）、`gpu.health.interval_seconds`（自动探测间隔，默认 60 秒，最小 5）。保存即写 `settings` 表（upsert）。巡检任务固定每 30 秒触发一次，内部按 Setting 间隔节流——改间隔无需重启。
- **立即触发一次健康巡检**：手动跑一遍全部可调度后端的探测（与定时任务同逻辑）。
- **全部设置项表**：列出 `settings` 表所有键值对（键、值、分组、说明）。
- 后端连续失败自动下线：探测失败累计达阈值 → `enabled=false` 并记 `consecutive_failures`；探测恢复 → 自动重新启用并清零。

#### 管理员管理（/admin/users）

- 列表展示所有账号（含未登录过的「预先授权」记录），并标出当前登录者。
- **新建**：学工号（必填，与认证系统一致，唯一键）、姓名（可留空首次登录补全）、角色（admin/user）。
- **编辑**：角色 / 启用状态 / 姓名。三个写入口（编辑 / 切换角色 / 启停）均走**最后管理员守卫**：若本次变更会移除最后一个可用管理员（降权或停用），拒绝写入并如实回显（`更新被拒绝：账号不存在，或不能停用/降权最后一个可用管理员` / `切换被拒绝：不能降权最后一个可用管理员` / `操作被拒绝：不能停用最后一个可用管理员`）。账号不存在时返回 404。
- **切换角色**：在 admin / user 之间切换。
- **启用/停用**：停用立即生效（该账号无法登录）；最后一个可用管理员不可停用。
- **删除**：最后一个可用管理员不允许删除（否则认证开启后将无法进入管理后台），删除结果如实回显（`已删除` / `删除被拒绝：不能删除最后一个可用管理员`）。
- 首次启动会用 `BOOTSTRAP_ADMIN_STAFF_NO` 在本地建一个管理员占位账号；已存在则原样保留（不修改任何字段）。

### 7.3 认证与授权中间件

`/admin/**` 挂载两道中间件（`/portal/**` 的口径见第 8 章）：

1. **`AdminAuthenticate`**：校验 JWT，同时支持 `Authorization: Bearer` 与 Cookie（`ac_admin_token`）两种传递方式。未登录时：页面请求 302 到 `/admin/login`；JSON 请求（`Accept: application/json` 或 `X-Requested-With: XMLHttpRequest`）返回 401。
2. **`RequireAdmin`**：校验 `role=admin` 且账号处于启用状态。**已登录但非管理员 → 302 到 `/admin/forbidden` 提示页**（渲染「无访问权限」，避免用户以为系统坏了）；只有**账号已停用**才返回纯 403。

以下路由**不挂**这两道中间件（免认证可达）：`/admin/login`、`/admin/sso/callback`、`/admin/logout`、`/admin/forbidden`（提示页必须在保护组之外，否则非管理员访问会被重定向回自身造成死循环）。

`app.admin.auth-enabled=false` 时跳过认证，改用虚拟管理员（仅供本机联调，启动时输出安全告警）。

---

## 8. 用户门户

普通师生（`role=user`）的自助入口：登录后选择模型、提交访问申请、跟踪审批状态、获取自己的 API Key。**普通用户不需要进入管理后台**，SSO 登录后自动落到 `/portal`（见 7.1 登录分流）。

### 8.1 认证与授权中间件

`/portal/**` 挂载两道中间件：

1. **`AdminAuthenticate`**：与后台同一套 JWT 校验（Cookie `ac_admin_token` 或 `Authorization: Bearer`）。未登录时 302 到 `/admin/login`——登录入口统一，普通用户也走同一套 SSO。
2. **`RequirePortal`**（与后台 `RequireAdmin` 相反）：
   - 账号停用 → 403（「账号已停用，请联系管理员」，与后台口径一致）；
   - 已登录且是管理员 → 302 到 `/admin`（管理员不需要门户，提前拦是为了不白渲染一次页面；`PortalController` 里也有同样的兜底跳转）；
   - `role=user` → 放行。

`app.admin.auth-enabled=false`（本机免认证模式）时由 `LocalDevAdminShim` 注入虚拟管理员，其 id=-1 在门户里查不到任何申请与 Key，页面自然为空。

### 8.2 页面路由

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/portal`、`/portal/` | — | 门户首页：申请入口 + 我的申请 + 我的 Key |
| POST | `/portal/request` | `model`（必填）、`purpose`（可空） | 提交访问申请，302 回 `/portal` 并用一次性 flash 消息回显结果 |

页面数据（服务端渲染，见 `PortalController.index`）：

- **我的申请**：本人全部访问申请，含待审批 / 已批准 / 已驳回计数。
- **我的 Key**：本人名下 Key（打码明文 + 复制入口）。`owner_id` 为空的 Key 不会出现在这里（归属查询按 `owner_id = 本人 id`）。
- **模型选项**：当前后端池配置中可用的 `default_model` 列表。

### 8.3 提交申请的规则

- `model` 为空（未选且未填）→ flash「请选择或填写要使用的模型」，不入库；模型值仅做首尾空白裁剪。
- `purpose` 为空按「未说明」入库，不阻断提交。
- 同一模型已有待审批单时重复提交 → flash 重复提交提示（`IllegalStateException`），不产生重复单。
- 提交成功 → flash「申请已提交，等待管理员审批」。flash 消息经会话一次性读取并清除。

### 8.4 与管理员侧的闭环

用户在门户提交申请 → 管理员在 `/admin/requests` 审批（见 7.2「访问申请」）→ 批准后自动为该用户生成 `sk-ac-*` Key（`owner_id` 挂该用户），用户回到门户「我的 Key」即可看到打码明文与复制入口，用该 Key 调 `/v1/chat/completions` 等 OpenAI 兼容端点（第 3 章）。

**隐私边界**：门户不向用户暴露任何权重字段——Key 的 `weight` / `level`、用户的 `weight` 均不出现在门户视图数据里（需求 8）。Key 明文只在管理员批准的那一刻回显过一次，此后门户只能看到打码值。

---

## 9. 管理 HTTP 接口

### 9.1 健康探针

```
GET /healthz
```

无需认证。响应：

```json
{"status": "ok"}
```

### 9.2 当前登录者

```
GET /admin/me
```

需要管理员会话（Cookie 或 Bearer）。响应 JSON：

```json
{
  "id": 1,
  "staffNo": "2019095",
  "name": "张三",
  "college": "计算机学院",
  "roles": ["教师"],
  "admin": true
}
```

未登录（无任何有效会话）返回 401；已登录但非管理员（role=user）会被 `RequireAdmin` 拦截，302 到 `/admin/forbidden`（页面请求）或 302 到 `/admin/forbidden`（JSON 请求同样走重定向语义，见 §9.3）。

### 9.3 管理页面路由（需管理员会话 Cookie）

以下路由除 `/admin/login`、`/admin/sso/callback`、`/admin/logout`、`/admin/forbidden` 外均需管理员会话。页面请求未登录时 302 到 `/admin/login`；已登录但非管理员时 302 到 `/admin/forbidden`。

#### API Key 管理

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/api-keys` | — | Key 列表页 |
| POST | `/admin/api-keys` | `label`、`weight`（默认1）、`level`（默认0）、`concurrency`（默认1） | 新建 Key，重定向到列表页带 `?newKey=<明文>` |
| POST | `/admin/api-keys/update` | `id`（必填）、`label`、`weight`、`enabled`、`level`、`concurrency` | 修改 Key（null=不改） |
| POST | `/admin/api-keys/regenerate` | `id`（必填） | 重新生成明文，旧值立即失效 |
| POST | `/admin/api-keys/toggle` | `id`（必填） | 启用/停用 |
| POST | `/admin/api-keys/delete` | `id`（必填） | 删除 |

#### GPU 后端管理

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/backends` | — | 后端列表页 |
| POST | `/admin/backends` | `backendId`、`name`、`baseUrl`、`capacity`（默认1）、`healthPath`、`apiKey`、`defaultModel`、`minLevel`（默认0） | 新建后端 |
| POST | `/admin/backends/update` | `id`（必填）、`name`、`baseUrl`、`capacity`、`enabled`、`healthPath`、`apiKey`（null=不改，空串=清空）、`defaultModel`、`minLevel` | 编辑后端 |
| POST | `/admin/backends/toggle` | `id`（必填） | 启用/禁用 |
| POST | `/admin/backends/delete` | `id`（必填） | 删除 |
| POST | `/admin/backends/health-check` | `id`（必填） | 手动健康检查 |

#### 管理员管理

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/users` | — | 管理员列表页 |
| POST | `/admin/users` | `staffNo`（必填）、`name`、`role`（admin/user） | 新建管理员 |
| POST | `/admin/users/update` | `id`（必填）、`name`、`role`、`enabled` | 编辑管理员 |
| POST | `/admin/users/toggle-role` | `id`（必填） | admin/user 切换 |
| POST | `/admin/users/toggle-enabled` | `id`（必填） | 启用/停用 |
| POST | `/admin/users/delete` | `id`（必填） | 删除（最后一个可用管理员不可删） |

#### 访问申请审批

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/requests` | — | 申请列表页（待审批 + 全部） |
| POST | `/admin/requests/approve` | `id`（必填）、`reviewNote`（可空） | 批准：生成 Key 挂 owner，明文经 `?message=` 回显一次 |
| POST | `/admin/requests/reject` | `id`（必填）、`reviewNote`（可空） | 驳回：写 REJECTED 与备注 |

#### 用户与权重

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/users-manage` | — | 全部账号列表 + 权重编辑 |
| POST | `/admin/users-manage/weight` | `id`（必填）、`weight`（0-9） | 调整用户权重（钳制 0-9） |

#### 用量统计

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/stats` | — | 7 天窗口聚合统计页 |
| POST | `/admin/stats/purge` | — | 手动清理超过 14 天的日志 |

#### 系统设置

| 方法 | 路径 | 表单字段 | 说明 |
|---|---|---|---|
| GET | `/admin/settings` | — | 设置页（阈值/间隔表单 + 全部设置表） |
| POST | `/admin/settings/save` | `key`（必填）、`value`（必填） | upsert 设置项 |
| POST | `/admin/settings/health-check` | — | 立即触发一次健康巡检 |

#### 登录相关（免认证）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/admin/login` | 登录入口：已登录→302 /admin；未登录→302 到认证系统 |
| GET | `/admin/sso/callback` | 认证系统回调（`?code=...`） |
| GET | `/admin/logout` | 登出：JWT 黑名单 + 清 Cookie |

### 9.4 布尔值解析规则

表单布尔字段（`enabled`）的解析（`parseBool`）：`null` → 不修改该字段；`"1"` / `"true"` / `"on"` / `"yes"` → true；其余非空值 → false。

**注意**：本系统没有「新建接口收 enabled」的路径——新建 Key / 后端 / 管理员时 `enabled` 不参与，一律按默认值落库（启用）。因此「未勾选→false」只发生在**更新接口显式传入 `enabled=false`** 时。HTML checkbox 未勾选时不提交字段，更新接口对 `enabled` 只在显式传入值时生效。

### 9.5 操作结果回显（?message= 横幅）

所有管理写操作（新建/修改/删除/启停/健康检查/角色切换）完成后 302 重定向回对应列表页，并附 `?message=<URL 编码的中文结果>`。列表页顶部渲染为横幅，如实回显成功或失败。例外：**新建 Key / 重新生成 / 批准申请**产生的明文 Key 不进 URL（避免泄露到浏览器历史/访问日志/Referer），改经会话一次性带回（`flash_message`），列表页读取即清除：

- 成功示例：`后端已创建`、`后端已更新`、`状态已切换`、`后端已删除`、`已删除`、`后端已更新`。
- 失败示例：`Key 不存在或删除失败`、`后端不存在或删除失败`、`删除被拒绝：不能删除最后一个可用管理员`、`更新被拒绝：账号不存在，或不能停用/降权最后一个可用管理员`、`切换被拒绝：不能降权最后一个可用管理员`、`操作被拒绝：不能停用最后一个可用管理员`。
- 新建 Key 成功后重定向附 `?newKey=<明文>`（仅此一次展示，页面提供复制按钮）。
- 数值字段（`weight` / `level` / `concurrency` / `capacity` / `minLevel`）传入非整数时返回 **400**，体为 `{"message":"xxx 必须是整数"}`，**不落库**。

---

## 10. 部署注意事项

### 10.1 单机 / 多机队列驱动选择

| 部署模式 | `QUEUE_DRIVER` | 协调状态存放 | 适用场景 |
|---|---|---|---|
| 单机 · 无 Redis | `sync`（默认）或 `database` | JVM 内存 / `jobs` 表 | 开发、单实例小规模 |
| 单机 · 有 Redis | `redis` | Redis | 单实例，队列状态不丢失 |
| 多机 · 无 Redis | `database` | 共享数据库 `jobs` 表 | 多实例，已有数据库，不引入 Redis |
| 多机 · 有 Redis | `redis` | Redis（原子操作、分布式锁） | 多实例，低延迟与强原子性 |

**重要限制**：准入状态（会话占用与后端槽位）目前保存在**进程内存**中，判定临界区为进程内互斥锁。因此当前实现适用于**单实例部署**。多实例部署需要将会话与槽位状态迁移到共享存储（Redis 原子操作或数据库行锁），并把临界区改为分布式锁。框架侧的队列驱动与缓存驱动已按四种组合完成装配隔离，切换时业务代码无需分叉；准入状态的共享化属于部署多实例时的后续工作。

`sync` 为进程内存队列，重启即清空；`database` 把任务写入 `jobs` 表，重启后仍可消费。`jobs` / `failed_jobs` 两张表由应用自带的迁移在启动时统一创建，无需手工执行 DDL。

### 10.2 nginx 反代 SSE 要点

SSE 流式响应（`/v1/**` 的 `text/event-stream`）必须关闭代理缓冲，否则响应会被 nginx 缓冲后一次性发送，客户端无法实时接收。

关键配置（摘自 `nginx-sample.conf`）：

```nginx
location / {
    proxy_pass http://127.0.0.1:80;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-Host $host;
    proxy_buffering off;        # 必须：SSE 要流式传输，不能被缓冲
    proxy_read_timeout 600s;
    proxy_send_timeout 600s;
}
```

要点：

- **`proxy_buffering off`**：必须。nginx 默认缓冲响应流，缓存满后才一次性发送——SSE 会被卡住或一次性到达。
- **`proxy_http_version 1.1`**：SSE 需要 HTTP/1.1（keep-alive）。
- **`proxy_set_header Host $host`**：`server_name` 必须与 SSO 登记的回调地址域名一致（`redirect_uri` 必须一字不差），否则 SSO 回跳 404。
- **SSO_REDIRECT_URI**：生产部署在 nginx TLS 终结之后时，**必须显式设置**为公网 https 回调地址（如 `https://ai-center-api.gcut.edu.cn/admin/sso/callback`）。未显式设置时服务端按当前请求推导，但推导路径会**优先采信反代写入的 `X-Forwarded-Proto` / `X-Forwarded-Host`**（取逗号分隔链最左侧=客户端侧原始值），回退 `Host` 头与 servlet 推导值——因此配好转发头后通常也能推导正确；显式配置仍是最稳妥做法。SSO 换取令牌的 HTTP 客户端带超时保护（连接 5 秒 / 读取 15 秒），认证系统无响应时快速失败而非悬挂。
- **`proxy_read_timeout` / `proxy_send_timeout`**：要大于「单次 Retry-After 上限 + 单次生成耗时」，否则长生成会被 nginx 掐断。
- 网关自身对 SSE 响应额外附加 `Cache-Control: no-cache` 与 `X-Accel-Buffering: no` 头（后者是 nginx 专用指令，告知 nginx 不缓冲该响应）。

### 10.3 Blade 模板运行时编译需 jdk.compiler

管理后台页面使用 Blade 模板（`jblade` 引擎），**模板在运行时编译**。因此部署包的 jlink 定制 JRE **必须包含 `jdk.compiler` 模块**，否则后台页面会报错（无法编译模板）。

部署包自带 `runtime\` 目录（Windows x64，含 Java 编译器），无需在目标机安装 Java。若自行构建部署环境，务必确认 JRE 含 `jdk.compiler`：

```powershell
jlink --add-modules jdk.compiler,java.base,... --output runtime
```

### 10.4 生产必设凭证

| 变量 | 说明 |
|---|---|
| `JARAVEL_KEY` | JWT 验签 / Cookie 加密 / 验证码的母密钥。未设置时框架改用进程级随机密钥，重启后所有 JWT 失效。多实例必须一致。 |
| `JWT_SECRET` | JWT 签名密钥。生产必须更换默认值（至少 32 字节）。 |
| `SSO_CLIENT_ID` / `SSO_CLIENT_SECRET` | 统一身份认证凭证。未配置时 `/admin/login` 渲染提示页，无法登录。 |

**启动自检**：应用启动时检查 `jaravel.key` 与 `app.jwt.secret` 是否仍为配置文件里的默认占位值（`please-set-JARAVEL_KEY-in-production` / `change-me-in-production-32-bytes-min!!`）或空值。命中时输出告警日志，提示用 `openssl rand -hex 32` 生成真实随机值并经环境变量注入（只告警不阻断——本地开发用默认值跑通流程是合理场景）。生产部署务必消除该告警。

### 10.5 部署包结构（Windows）

```
ai-api-center-部署包-20261125\
├─ app\ai-api-center.jar          应用（Spring Boot fat jar）
├─ runtime\                       自带 JRE（Windows x64，含 Java 编译器）
├─ config\secrets.bat             全部部署凭证（明文，勿外传、勿提交 git）
├─ data\                         SQLite 数据库目录（首次启动自动建库建表）
├─ start.bat / stop.bat           启动 / 停止
├─ nginx-sample.conf              nginx 反代样例（需改两行证书路径）
└─ logs\                         应用日志（首次启动自动创建）
```

启动需**管理员权限**（监听 80 端口）。`start.bat` 按自身位置定位各组件，解压位置可任意（建议不带空格）。

### 10.6 数据备份

备份 `data\` 目录（一个 SQLite 文件）即可；恢复时整个目录换回并重启。升级用新版部署包解压到**同一目录**覆盖（先 `stop.bat` 停服务）；`data\ai-api-center.db` 会保留，表结构变更由启动时的迁移自动完成。

### 10.7 常见问题

- **`/v1` 返回 400「缺少 x-session-id」**：这是旧版本的行为，新版已放宽——不携带 `x-session-id` 的请求按普通 OpenAI 网关处理。若仍出现 400，说明服务器上跑的还是旧 jar。
- **`/v1` 返回 429 且没有 Retry-After**：请求没带 `x-session-id` 且当时所有后端槽位已满，属正常快速失败（`X-Queue-Reason: backend_full`），稍后重试即可。
- **DSH 首次对话偶发 503（`X-Queue-Reason: session_busy`）**：DSH 会在同一会话内并发发多个请求，而每个 Key 的会话并发上限默认为 1（严格串行），后发者排队属预期行为。在后台「API Key 管理」里把对应 Key 的「并发」字段从 1 调到 2 或 3 即可。
- **SSO 回跳 404**：认证系统登记的回调地址与 `SSO_REDIRECT_URI` 不一致（协议/域名/路径任一不同），两边改到完全一致。
- **流式响应卡住或一次性到达**：确认 nginx 有 `proxy_buffering off` 与足够长的 `proxy_read_timeout`。
- **改 `JARAVEL_KEY` 后 JWT 全部失效**：属正常现象，重新走一次 SSO 登录即可。
