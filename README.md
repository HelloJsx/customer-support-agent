# Nimbus 智能客服 / 工单系统

一个面向生产落地的**多 Agent 智能客服系统**骨架：Spring Boot 3.5 + LangChain4j。覆盖意图路由、RAG 知识库问答（带引用）、真实业务工具调用、敏感操作人工审批（Human-in-the-Loop）、工单持久化、Agent 决策轨迹与固定评估集。

> 当前仓库是**可运行的初始化骨架**：业务规则、编排、审批、持久化、评估、部署链路均已打通；LLM 为可选增强，未配置 API Key 时自动使用确定性路由与模板回复，因此 `mvn test` 和本地启动不依赖任何外部模型或中间件。

## 1. 核心流程

```mermaid
flowchart TD
    U[用户消息] --> C[ChatController]
    C --> M[会话记忆 / Redis or In-Memory]
    C --> S[Supervisor Agent<br/>意图分类]
    S -->|KNOWLEDGE| K[Knowledge Agent<br/>RAG + 引用]
    S -->|ORDER| O[Order Agent<br/>订单/物流工具]
    S -->|REFUND| R[Refund Agent<br/>资格校验 + 退款草稿]
    S -->|ESCALATION| E[Escalation Agent<br/>人工工单]
    S -->|UNKNOWN| CL[Clarification Agent<br/>澄清追问]
    K --> V[Reviewer / Guardrail]
    O --> V
    R --> V
    E --> V
    CL --> V
    V --> DB[(工单 / 消息 / 决策轨迹)]
    R --> A[[人工审批 Approval]]
    A -->|通过| X[执行退款 + 关闭工单]
    A -->|驳回| Y[工单回到处理中]
    V --> U
```

**关键约束**

- 退款、改单、删除数据等敏感操作只生成**审批单**，绝不直接执行。
- 知识类回答必须携带引用；检索不到时明确说明并建议转人工，不编造。
- 每次路由、工具调用、草稿生成、Reviewer 检查都会写入 `agent_traces`，可回放完整决策链路。
- 所有查询按 `customerNo` 做数据隔离。

## 2. 技术栈

| 层级 | 选型 |
|------|------|
| 基础框架 | Spring Boot 3.5.16 / Java 21 |
| 安全 | Spring Security（无状态 API Key + 服务间密钥鉴权） |
| AI 编排 | LangChain4j 1.24（OpenAI-compatible ChatModel / EmbeddingModel / PgVector） |
| 数据库 | PostgreSQL（生产）+ Flyway；H2（本地零依赖） |
| 向量库 | PostgreSQL + pgvector（`knowledge_embedding` 表由 PgVectorEmbeddingStore 自动创建） |
| 会话记忆 | Redis（`ChatMemoryStore` + 槽位 Hash）/ 本地内存 |
| 文档 | Springdoc OpenAPI / Swagger UI |
| 部署 | Dockerfile + docker-compose（postgres + redis + app） |

## 3. 项目结构

```text
src/main/java/com/support/agent
├── agent/          # Supervisor、Knowledge/Order/Refund/Escalation、Reviewer、Orchestrator
├── tool/           # 暴露给 LangChain4j 的业务工具（@Tool）
├── service/        # 工单、退款、审批、订单、知识检索、LLM 客户端、评估
├── repository/     # Spring Data JPA
├── controller/     # Chat / Ticket / Approval / Knowledge / Order / Evaluation / Usage
├── model/
│   ├── entity/     # 持久化实体
│   ├── dto/        # API 入参/出参
│   └── enums/      # 意图、工单状态、审批状态等
├── evaluation/     # 固定评估集执行器
├── security/       # Spring Security 凭证注册、认证过滤器、客户数据隔离校验
├── config/         # AI、Redis、Security、OpenAPI、Demo 数据、Prompt 加载
└── common/         # 统一响应、异常、TraceId、订单号解析

src/main/resources
├── application.yml / application-local.yml / application-docker.yml
├── db/migration/   # Flyway V1 初始化、V2 人工接管、V3 Token 用量
├── knowledge/      # FAQ、退款、配送、保修知识文档
├── prompts/        # Supervisor / Knowledge / Order / Refund / Reviewer 提示词
├── static/admin/   # 客服工作台（查看工单、人工接管、人工回复）
└── evaluation/     # 28 条固定评估用例（含多轮、事实/引用/拒答期望）

src/test/java         # 路由单测、退款审批集成测试、评估与脚本化 LLM 评测回归测试
docs/                 # 架构说明、决策轨迹示例
```

## 4. 快速开始

### 4.1 本地零依赖启动（H2 + 内存记忆）

要求：**JDK 21+**（编译目标为 21）、Maven 3.9+。

```bash
mvn spring-boot:run
```

- API：<http://localhost:8080>
- Swagger：<http://localhost:8080/swagger-ui.html>
- H2 Console：<http://localhost:8080/h2-console>
  - JDBC URL：`jdbc:h2:mem:customer_support`
  - 用户名：`sa`，密码留空

首次启动会自动建表并写入演示数据（客户 `CUST-001` 与 5 个订单）。

本地 `local` profile 默认启用鉴权，并内置以下演示凭证（可通过环境变量覆盖）：

| 身份 | 角色 | 请求头 | 本地默认密钥 |
|------|------|--------|--------------|
| 客户 API | `CUSTOMER`（绑定 `CUST-001`） | `X-API-Key` 或 `Authorization: Bearer` | `demo-customer-key` |
| 客服 Agent | `AGENT` | `X-API-Key` 或 `Authorization: Bearer` | `demo-agent-key` |
| 管理员 | `ADMIN` | `X-API-Key` 或 `Authorization: Bearer` | `demo-admin-key` |
| 内部服务 | `SERVICE` | `X-Service-Key` | `demo-service-key` |

> 本地仅用于演示。`docker` profile 默认不内置任何密钥，需在 `.env` 中配置 `CUSTOMER_API_KEY`、`AGENT_API_KEY`、`ADMIN_API_KEY`、`SERVICE_API_KEY`，未配置的凭证会被忽略（默认拒绝）。本地排障可临时设置 `SECURITY_ENABLED=false` 关闭鉴权。

### 4.2 Docker 一键启动（PostgreSQL + pgvector + Redis）

```bash
cp .env.example .env      # 可选：填入 AI_API_KEY
docker compose up --build
```

- 应用：<http://localhost:8080>
- PostgreSQL：`localhost:5432`，库 `customer_support`
- Redis：`localhost:6379`

> 若本机未安装 Docker，可直接使用 4.1 的 H2 模式，功能完全一致。

### 4.3 接入大模型（可选）

默认 `AI_ENABLED=false`，系统使用规则路由 + 模板回答。开启后，高置信的单一明确规则直接路由（跳过 Supervisor LLM 调用），低置信、混合意图与多轮承接句再交给 LLM Supervisor（附带会话槽位与最近几轮压缩历史）；Knowledge/Order Agent 使用 LLM 润色回答；退款链路仍保持确定性护栏。会话槽位（`lastOrderNo` / `lastIntent` / `pendingClarification`）让“帮我退了吧”“那物流呢”等承接句与“补充单号”场景可以继承上一轮上下文；无法识别的消息返回 `UNKNOWN` 并由 Clarification Agent 追问，而不是误升级人工。

DeepSeek 示例：

```bash
export AI_ENABLED=true
export AI_BASE_URL=https://api.deepseek.com/v1
export AI_API_KEY=sk-xxx
export AI_CHAT_MODEL=deepseek-chat
export AI_EMBEDDING_MODEL=text-embedding-3-small
```

OpenAI 兼容端点均可，只需修改 `AI_BASE_URL`。使用 Ollama 时可指向 `http://localhost:11434/v1`。如果聊天模型提供商（如 DeepSeek）没有 Embedding API，可单独设置 `AI_EMBEDDING_BASE_URL` 与 `AI_EMBEDDING_API_KEY`。

启用向量检索（PostgreSQL + pgvector）：

```bash
export RAG_VECTOR_STORE=pgvector
# 启动后执行一次索引
curl -X POST http://localhost:8080/api/v1/knowledge/reindex \
  -H 'X-Service-Key: demo-service-key'
```

## 5. API 示例

所有业务接口默认要求认证：外部/前端 API 使用 `X-API-Key`（或 `Authorization: Bearer <key>`），内部服务间调用使用 `X-Service-Key`。未认证返回 HTTP 401 + 业务码 `40100`，无权限返回 HTTP 403 + 业务码 `40300`。`/actuator/health`、`/actuator/info`、Swagger 文档与本地 H2 Console 保持公开。

角色权限约定：

| 角色 | 权限 |
|------|------|
| `CUSTOMER` | 对话、会话消息/记忆（仅限绑定 `customerNo`）、查询本客户订单、只读查询自有工单与审批（`/tickets/my`、`/approvals/my` 及受归属校验的列表/详情） |
| `AGENT` | 客户侧能力 + 工单列表/详情/创建/状态流转、审批单查询、知识检索 |
| `ADMIN` | 全部管理能力，包括审批决策、知识重建索引、评估回归 |
| `SERVICE` | 服务间调用：对话、订单、工单、知识检索/重建索引、评估；不能做审批决策 |

### 5.1 多轮对话

```bash
curl -s -X POST http://localhost:8080/api/v1/chat \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-customer-key' \
  -d '{
    "customerNo": "CUST-001",
    "message": "我的订单 ORD-2026001 到哪了？"
  }'
```

返回包含 `conversationId`、`ticketNo`、`intent`、`answer`、`citations`、`toolsUsed` 与 `trace`。后续对话带上 `conversationId` 即可延续记忆。

### 5.2 退款（触发人工审批）

```bash
curl -s -X POST http://localhost:8080/api/v1/chat \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-customer-key' \
  -d '{"customerNo":"CUST-001","message":"我要退款，订单 ORD-2026001"}'
```

响应中 `requiresApproval=true`，并返回 `approvalNo`。审批列表与决策：

```bash
curl -s 'http://localhost:8080/api/v1/approvals?status=PENDING' \
  -H 'X-API-Key: demo-agent-key'

curl -s -X POST http://localhost:8080/api/v1/approvals/{approvalNo}/decision \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-admin-key' \
  -d '{"approved":true,"decidedBy":"admin","comment":"符合 7 天无理由退货"}'
```

审批通过后：退款单变为 `APPROVED`、订单变为 `REFUNDING`、工单变为 `RESOLVED` 并写入系统消息。

### 5.3 工单与轨迹

```bash
curl -s 'http://localhost:8080/api/v1/tickets?status=WAITING_APPROVAL' \
  -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8080/api/v1/tickets/{ticketNo} -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8080/api/v1/tickets/{ticketNo}/traces -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8080/api/v1/tickets/stats -H 'X-API-Key: demo-agent-key'
```

### 5.4 知识库检索

```bash
curl -s -X POST http://localhost:8080/api/v1/knowledge/search \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-customer-key' \
  -d '{"query":"退款多久到账？","topK":3}'
```

检索按 Markdown 标题层级切 chunk（引用携带 `headingPath` / `chunkIndex`）；关键词检索使用 BM25 + IDF、停用词过滤与绝对最低分阈值；`AI_ENABLED=true` 且启用向量库时同时运行向量召回与 BM25，并用 RRF 融合去重；每篇文档最多返回 `app.rag.max-chunks-per-document` 段。运行时检索基于数据库 `knowledge_documents` 中 `PUBLISHED` 文档（启动时从 classpath `knowledge/*.md` 补齐缺失种子）。知识回答只保留正文 `[n]` 实际引用的 citation，越界编号会被剔除；模型回答“知识库暂无相关说明”时引用清空。

知识库运营接口（仅 `ADMIN` 可写，`AGENT` / `ADMIN` / `SERVICE` 可读/预览）：

```bash
# 新增草稿 / 编辑草稿
curl -s -X POST http://localhost:8080/api/v1/knowledge/documents \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-admin-key' \
  -d '{"docKey":"vip-policy.md","title":"会员政策","contentMd":"# 会员政策\n\n## 权益\n\n会员可享受专属权益。"}'
curl -s -X PUT http://localhost:8080/api/v1/knowledge/documents/vip-policy.md \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-admin-key' \
  -d '{"title":"会员政策 V2","contentMd":"# 会员政策\n\n## 权益\n\n会员可享受升级后的专属权益。"}'

# 发布（立即生效，无需重启）/ 下架
curl -s -X POST http://localhost:8080/api/v1/knowledge/documents/vip-policy.md/publish \
  -H 'X-API-Key: demo-admin-key'
curl -s -X POST http://localhost:8080/api/v1/knowledge/documents/vip-policy.md/archive \
  -H 'X-API-Key: demo-admin-key'

# 预览草稿检索效果（不改变在线索引）
curl -s -X POST http://localhost:8080/api/v1/knowledge/documents/vip-policy.md/preview \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-agent-key' \
  -d '{"query":"会员专属权益","topK":3}'
```

`POST /api/v1/knowledge/reindex` 采用原子批次切换：先生成全部新 embedding 并以新 `indexBatch` 写入向量库，成功后切换 `knowledge_index_state.active_batch` 再清理旧批次；任一阶段失败都会保留旧索引。未启用 `AI_ENABLED=true`（docker 默认 `RAG_VECTOR_STORE=pgvector` 时尤其注意）会返回明确的配置错误并提示自动使用 BM25。

### 5.5 评估

```bash
curl -s -X POST http://localhost:8080/api/v1/evaluation/run \
  -H 'X-API-Key: demo-admin-key'
```

返回意图准确率、工具调用率、审批护栏通过率、回答关键事实准确率、引用命中率、引用忠实度、未授权承诺拦截率、澄清/拒答/转人工准确率、多轮槽位继承准确率、整体通过率与逐条明细；`metadata` 包含运行模式（`deterministic` / `llm`）、模型名、Prompt 版本、知识库版本、数据集路径/条数与向量检索是否启用。

评估数据集默认 `classpath:evaluation/cases.jsonl`（当前 28 条，含 3 条多轮槽位承接用例），可用 `EVALUATION_DATASET` 覆盖，不再硬编码 25 条。每条用例使用独立会话，支持 `followUpMessages`、`expectedTurnIntents`、`expectedAnswerContains/NotContains`、`expectedCitationSources`、`expectCitations`、`expectClarification`、`expectRefusal`、`expectedLastOrderNo`、`category` 等断言字段。每条 case 运行后立即清理 `eval-` 前缀会话数据（工单/消息/审批/退款/trace/用量）并清理会话记忆与槽位，结束后恢复预置订单快照，不会污染演示数据。

确定性模式默认不启用 LLM-as-judge；开启 AI 后可设置 `EVALUATION_LLM_JUDGE=true` 启用 LLM 裁判。独立 `ai-evaluation` profile（`application-ai-evaluation.yml`，默认开启 AI、工具循环与裁判）用于真实 LLM 离线评测，可用测试标签手动运行，不影响默认 `mvn test`：

```bash
AI_API_KEY=sk-... AGENT_TOOL_LOOP_ENABLED=true mvn -Pai-evaluation -Dtest=AiEvaluationManualTest test
```

### 5.6 流式输出（SSE）

```bash
curl -N -X POST http://localhost:8080/api/v1/chat/stream \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-customer-key' \
  -d '{"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}'
```

事件序列：`meta`（会话/工单/意图）→ 多个 `token`（`{"delta":"..."}`）→ `done`（完整 `ChatResponse`）；异常时返回 `error` 事件。配置 `AI_ENABLED=true` 且模型支持流式时逐 token 输出，确定性模式下按模板答案分段输出，事件格式一致。认证、客户隔离与同步 `/api/v1/chat` 相同。

### 5.7 客服工作台与人工接管

浏览器打开 <http://localhost:8080/admin/>，输入客服或管理员 API Key 后即可查看工单列表、详情（消息 / Agent 轨迹 / 审批单），执行人工接管、人工回复、交还 AI、状态流转与审批决策。

对应接口（`AGENT` / `ADMIN`，服务密钥不可调用接管/回复）：

```bash
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/takeover -H 'X-API-Key: demo-agent-key'
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/messages \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-agent-key' \
  -d '{"content":"您好，人工客服正在为您处理。"}'
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/release -H 'X-API-Key: demo-agent-key'
```

接管后工单 `humanHandled=true`、`assignee/handledBy` 记录当前客服，客户继续发消息时 AI 暂停自动回复（仅落库并提示等待人工），人工回复以 `HUMAN_AGENT` 角色写入会话并同步记忆。点击“交还 AI”后恢复自动处理；管理员可调用 `POST /api/v1/tickets/{ticketNo}/force-release`（或直接调用 `release`）强制释放他人接管的工单。接管空闲超过 `AGENT_TAKEOVER_TIMEOUT`（默认 `30m`，`0` 禁用）会在定时巡检或下一条客户消息时自动交还 AI 并写入系统消息。

客户侧无需再发消息即可实时收到人工回复、审批结果与退款执行系统消息：

```bash
# SSE 订阅（先收到 connected 事件，后续推 message 事件，data 为 MessageView JSON）
curl -N http://localhost:8080/api/v1/chat/{conversationId}/events -H 'X-API-Key: demo-customer-key'

# 断线重连补偿：按消息游标或时间增量拉取
curl -s 'http://localhost:8080/api/v1/chat/{conversationId}/messages?afterId={messageId}&limit=100' \
  -H 'X-API-Key: demo-customer-key'
curl -s 'http://localhost:8080/api/v1/chat/{conversationId}/messages?since=2026-01-01T00:00:00Z' \
  -H 'X-API-Key: demo-customer-key'

# 客户查询自身工单与审批进度
curl -s 'http://localhost:8080/api/v1/tickets/my?size=20' -H 'X-API-Key: demo-customer-key'
curl -s http://localhost:8080/api/v1/tickets/my/{ticketNo} -H 'X-API-Key: demo-customer-key'
curl -s 'http://localhost:8080/api/v1/approvals/my?size=20' -H 'X-API-Key: demo-customer-key'
curl -s http://localhost:8080/api/v1/approvals/my/{approvalNo} -H 'X-API-Key: demo-customer-key'
```

### 5.8 Token 与成本统计

```bash
curl -s 'http://localhost:8080/api/v1/usage/summary' -H 'X-API-Key: demo-agent-key'
curl -s 'http://localhost:8080/api/v1/usage/summary?from=2026-01-01T00:00:00Z&to=2026-12-31T23:59:59Z' \
  -H 'X-API-Key: demo-admin-key'
```

返回调用次数、输入/输出/总 token、预估成本，以及按 Agent、按模型分组统计。单价通过环境变量 `AI_INPUT_COST_PER_MILLION`、`AI_OUTPUT_COST_PER_MILLION` 配置（每百万 token 价格，默认 0）；确定性模式不产生用量记录。LLM 调用（Supervisor、Knowledge/Order 润色、工具循环、并行 Agent、Reviewer 修正）的 token 用量在请求结束时写入 `llm_usage` 表。

### 5.9 工具循环扩展与并行调度

- 工具循环覆盖 `Order` / `Refund` / `Escalation`（统一由 `AGENT_TOOL_LOOP_ENABLED=true` 开启）：工具对象按请求在服务端绑定 `customerNo` / 工单 / 会话，模型无法伪造他人身份；退款工具只创建草稿与审批单，绝不直接执行退款；Escalation 未真正调用升级工具时自动回退确定性逻辑。
- 同一轮模型返回多个工具调用时通过虚拟线程并发执行，结果按原请求顺序回填；单个工具调用保持内联执行。虚拟线程（并行 Agent、并发工具、SSE 流式服务）通过 `AsyncContextPropagation` 传递 MDC `traceId` 与 `SecurityContext`。
- 混合问题（如同时询问订单进度与退货政策）可并行调度只读专家 `ORDER` / `KNOWLEDGE`，主意图仍决定工单意图与审批护栏；`REFUND` / `ESCALATION` 永不作为并行副意图，写操作保持调用线程事务语义。响应按主意图优先合并答案、引用与 `toolsUsed`，对重复段落去重，未命中知识库（无引用且为“暂无资料”话术）的 `KNOWLEDGE` 副回复不拼接到主答案；参与本轮的有效意图集合会传给 Reviewer，使知识引用护栏覆盖并行副意图。轨迹记录 `parallel_agent` 与各 Agent 的 `tool_call`。可通过 `AGENT_PARALLEL_ENABLED`（默认 `true`）关闭，副 Agent 失败或超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）时自动降级为主回复。

## 6. 数据模型

| 表 | 说明 |
|----|------|
| `customers` | 客户主数据（`customer_no` 为业务主键） |
| `orders` | 演示订单、物流、金额、签收时间 |
| `conversations` | 会话元数据（标题、最后消息时间） |
| `tickets` | 工单（PENDING / IN_PROGRESS / WAITING_APPROVAL / RESOLVED / ESCALATED / CLOSED，含 `human_last_active_at` 接管超时基准） |
| `ticket_messages` | 用户、Agent、人工、系统消息，含引用 JSON |
| `agent_traces` | 每一步 Agent 决策、工具调用、耗时 |
| `approval_requests` | 敏感操作审批单 |
| `refund_requests` | 退款草稿与执行状态 |
| `llm_usage` | 每次请求的 LLM Token 用量与预估成本 |
| `knowledge_embedding` | pgvector 表，由应用启动时自动创建（metadata 含 `headingPath` / `chunkIndex` / `docVersion` / `indexBatch`） |
| `knowledge_documents` | 知识文档草稿/发布/归档版本（`DRAFT` / `PUBLISHED` / `ARCHIVED`） |
| `knowledge_index_state` | 当前生效的向量索引批次 |

工单状态流转（`TicketService.transition` 统一校验，非法流转返回业务错误；`RESOLVED` / `CLOSED` 为终态，`CLOSED` 不可再变更）：

```text
PENDING -----------> IN_PROGRESS / WAITING_APPROVAL / ESCALATED / RESOLVED / CLOSED
IN_PROGRESS -------> WAITING_APPROVAL / ESCALATED / RESOLVED / CLOSED
WAITING_APPROVAL --> IN_PROGRESS / ESCALATED / RESOLVED / CLOSED
ESCALATED ---------> IN_PROGRESS / RESOLVED / CLOSED
RESOLVED ----------> CLOSED
CLOSED ------------> (终态)
```

人工通过 `PATCH /api/v1/tickets/{ticketNo}/status` 变更状态时会记录 `status_change` trace 步骤。审批决策通过 `ApprovalRequest` 行级悲观锁保证重复/并发决策仅执行一次；未知审批动作 fail-closed 返回“暂不支持”。

## 7. 测试与评估

```bash
mvn test
```

包含：

1. `RuleBasedRouterTest` / `HybridIntentClassifierTest`：路由规则与 LLM JSON 解析单测（退款政策类问题、混合意图、LLM 异常/非法输出回退、敏感意图不并行、高置信规则直通、槽位摘要与历史输入）以及会话槽位存储测试（`InMemoryConversationContextStoreTest` / `RedisConversationContextStoreTest`）。
2. `RefundApprovalFlowTest`：对话 → 退款草稿 → 审批通过 → 退款/订单/工单状态联动。
3. `EvaluationAcceptanceTest`：固定评估集（由 `cases.jsonl` 动态校验，不再写死 25 条）回归，断言意图准确率 ≥ 90%、工具调用率 ≥ 90%、审批护栏 100%、关键事实/引用命中率 ≥ 90%、引用忠实度与未授权承诺拦截率 100%、澄清拒答与多轮槽位继承准确率 ≥ 90%，并验证逐条清理与会话记忆/槽位清理。
4. `ScriptedLlmEvaluationTest`：使用脚本化 `ChatModel` + `EmbeddingModel`（无需外部 Key）验证评估器在 LLM 模式下真实度量 Supervisor LLM 路由、工具循环、Reviewer 改写、向量检索、多轮槽位继承与 LLM-as-judge，并断言 Prompt/模型/知识库版本与评估数据清理。真实 LLM 手动评测 `AiEvaluationManualTest` 使用 `@Tag("ai-evaluation")` 隔离，默认不进入 `mvn test`。
4. `SecurityIntegrationTest`：401/403 统一响应、API Key / Bearer / 服务密钥认证、角色授权、客户数据隔离与用量接口权限。
5. `AdminTakeoverIntegrationTest`：人工接管、人工回复、AI 暂停/交还、管理员强制释放、接管超时懒释放/定时释放、终态工单拒绝接管与工作台页面访问。
6. `StreamingChatIntegrationTest`：SSE `meta`/`token`/`done` 事件、流式内容与最终答案一致、流式接口认证与客户隔离。
7. `ToolLoopIntegrationTest`：Order / Refund / Escalation 工具循环、提示注入隔离、退款草稿护栏、失败降级、回退后已执行工具仍进入 `toolsUsed`/trace 与 Token 用量/成本落库。
8. `ReviewerAgentTest`：退款措辞（含“退款成功”等变体）与知识引用护栏、LLM 修正调用、合法审批草稿不误伤。
9. `ToolLoopParallelToolExecutionTest`：同一轮多工具请求并发执行、结果顺序与耗时验证，以及并发工具线程的 MDC `traceId` 传播。
10. `ParallelAgentDispatcherTest`：并行 Agent 合并（段落去重、未命中知识副回复过滤、有效意图集合）、失败/超时降级、禁用开关、敏感意图过滤与 MDC/SecurityContext 跨线程传播。
11. `ParallelAgentIntegrationTest`：混合订单 + 政策问题并行调度、答案/引用/工具合并、未命中知识副回复不追加致歉/转人工提示与 `parallel_agent` 轨迹。
12. `LlmUsageServiceParallelTest`：并行工作线程中的 Token 用量归集与落库。
13. `AgentContractTest`：Knowledge / Order / Refund / Escalation 契约测试（引用、越权统一提示、只建草稿、实际升级）。
14. `ApprovalAndTicketStateTest`：重复/并发审批幂等、未知审批动作 fail-closed、工单状态机校验与 `status_change` 轨迹。
15. `MultiTurnConversationTest`：多轮槽位继承（退了吧/不想要了/那物流呢）、待补单号澄清承接、人工审批问句不误升级、UNKNOWN 澄清追问与重复意图复用同一工单。
16. `AsyncContextPropagationTest`：虚拟线程 Runnable/Callable 的 MDC `traceId` 与 `SecurityContext` 传播，以及调用线程上下文保持不变。
17. `KnowledgeChunkerTest` / `KnowledgeServiceRetrievalTest` / `KnowledgeAgentCitationTest`：标题感知分块与 `headingPath`/`chunkIndex` 元数据、同文档多段召回与每文档上限、BM25 绝对阈值、向量 + 关键词 RRF 融合与失败降级、引用编号绑定/越界剔除/无资料清空引用、知识库版本哈希、发布即时刷新索引、向量批次原子切换/失败保留旧索引与配置错误提示。
18. `KnowledgeAdminIntegrationTest`：classpath 种子入库、草稿新增/编辑/发布/下架与在线检索即时生效、草稿检索预览、角色权限（ADMIN 写 / AGENT 读）与无 EmbeddingModel 时的友好 `reindex` 错误。
19. `ConversationRealtimeIntegrationTest`：人工回复通过会话 SSE 实时推送 `HUMAN_AGENT` 消息、审批决议通过 SSE 推送 `SYSTEM` 消息，以及 `afterId`/`since`/`limit` 增量消息拉取。
20. `CustomerSelfServiceIntegrationTest`：CUSTOMER 只能查询自身工单与审批（列表/详情/统计/忽略伪造 `customerNo`），跨客户访问返回 403，员工 `/my` 与匿名访问被拒绝。
21. `TraceGovernanceIntegrationTest` / `DeterministicToolTraceIntegrationTest`：多轮 `turn_no`/`step_no` 连续有序与摘要截断；确定性工具调用记录真实耗时、`draft_answer` 耗时剔除工具执行时间。
22. `PromptLoaderTest`：Prompt 内容版本哈希稳定

### 配置组合与降级路径

| 配置 | 默认 | 行为 |
|------|------|------|
| `AI_ENABLED` | `false` | 规则路由 + 模板回答 + 关键词检索；开启后使用 LLM Supervisor 与 Agent 润色，异常自动回退确定性路径 |
| `AGENT_TOOL_LOOP_ENABLED` | `false` | 开启后 Order/Refund/Escalation 走 LangChain4j 工具循环；超轮次/失败/未实际升级时回退确定性逻辑 |
| `AGENT_PARALLEL_ENABLED` | `true` | 只读 `ORDER` / `KNOWLEDGE` 副意图并行；副 Agent 失败/超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）仅保留主回复并在轨迹标记 `failed` |
| `AGENT_MAX_REVIEW_ROUNDS` | `1` | Reviewer 对违规措辞（未授权退款表述、知识引用缺失）回传修正的最大轮数；确定性护栏始终生效 |
| `RAG_VECTOR_STORE` | `none` | 可选 `pgvector`（docker）；需同时 `AI_ENABLED=true` 才会创建 EmbeddingModel；未启用/向量失败时回退 BM25 检索，`reindex` 原子切换向量批次 |
| `MEMORY_STORE` | `in-memory` | `docker` 使用 `redis`；Redis 不可用时记忆读写降级为空、会话槽位降级为实例内存，消息仍落库 |
| `AGENT_TAKEOVER_TIMEOUT` | `30m` | 人工接管空闲超时自动交还 AI（`0` 禁用）；下一条客户消息会触发懒释放 |
| `AGENT_TAKEOVER_CHECK_INTERVAL_MS` | `300000` | 接管超时定时巡检间隔 |
| `EVALUATION_DATASET` | `classpath:evaluation/cases.jsonl` | 评估集 JSONL 路径，可扩充字段与用例无需修改断言常量 |
| `EVALUATION_LLM_JUDGE` | `false` | 开启 AI 时是否用 LLM-as-judge 评分；`ai-evaluation` profile 默认开启 |

Supervisor 返回非法 JSON、未知意图或空结果时自动回退 `RuleBasedRouter`；LLM 输出的 `parallelIntents` 仅保留 `ORDER` / `KNOWLEDGE` 且 `ESCALATION` / `UNKNOWN` 主意图不并行。规则兜底无法匹配时返回 `UNKNOWN`（不误判为 KNOWLEDGE/ESCALATION），由 Clarification Agent 追问澄清；`RuleBasedRouter` 只在“转人工/人工客服/人工服务/找人工”等短语出现时升级人工，“人工审批要多久”等咨询不会被误升级。

## 8. 生产化待办（骨架已留扩展点）

已完成 P1：

- 流式输出（SSE，`POST /api/v1/chat/stream`；确定性模式分段输出，AI 模式支持逐 token）。
- 简单管理后台（`/admin/` 查看工单、轨迹、审批）与人工接管 / 人工回复 / 交还 AI。
- Token 与预估成本统计（`llm_usage` 表、`GET /api/v1/usage/summary`、按 Agent / 模型分组）。
- 多 Agent 循环修正与并行编排：`Order` / `Refund` / `Escalation` LangChain4j 工具循环（默认关闭，`AGENT_TOOL_LOOP_ENABLED=true`）+ Reviewer 违规回传修订（`AGENT_MAX_REVIEW_ROUNDS`，默认 1）+ 多工具并发执行 + 只读 `ORDER` / `KNOWLEDGE` 并行调度（`AGENT_PARALLEL_ENABLED`，默认 `true`；超时 `AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）。

仍待扩展：

- 可选的生产化增强：将静态 API Key / 服务密钥升级为可轮换、可吊销的凭证体系（如 API Key 数据库化管理，或接入 OAuth2 / JWT / 统一身份中心），支持租户级角色与审计（当前已接入 Spring Security 无状态认证与角色授权，演示与内部场景已够用）。
- 审批执行接入真实支付/退款网关，增加幂等键与事务消息/Outbox。
- 工单分配、SLA、通知；管理后台前端体系化与多客服协同。
- 前端聊天界面、Micrometer 指标与分布式链路追踪。
- 向量索引增量更新与文档版本管理。
- 评估集扩充到真实线上分布，并支持人工接管纠正答案等线上失败案例回流与人工抽检。

## 9. 设计说明

- **为什么默认关闭 AI**：保证 CI、演示、评估可重复，避免模型波动导致测试不稳定；配置 Key 后自动切换为 LLM 增强模式。
- **为什么退款不交给 LLM 执行**：退款是不可逆的资金操作，采用“Agent 生成草稿 + 人工审批 + 服务端执行”的硬约束，而不是依赖 Prompt 约束模型。
- **为什么引用存文本 JSON**：H2 与 PostgreSQL 都能运行，避免骨架阶段引入 `jsonb` 方言差异。
- **为什么长时间记忆双写**：Redis 提供短窗口上下文，`ticket_messages` 提供可审计的长期记录。

更多设计细节见 [docs/architecture.md](docs/architecture.md)，决策轨迹示例见 [docs/decision-log-example.md](docs/decision-log-example.md)。
