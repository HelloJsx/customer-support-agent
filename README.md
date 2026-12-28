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
    S -->|ESCALATION / UNKNOWN| E[Escalation Agent<br/>人工工单]
    K --> V[Reviewer / Guardrail]
    O --> V
    R --> V
    E --> V
    V --> DB[(工单 / 消息 / 决策轨迹)]
    R --> A[[人工审批 Approval]]
    A -->|通过| X[写入 Outbox + 异步执行退款<br/>工单 RESOLVED]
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
| 会话记忆 | Redis（`ChatMemoryStore` 实现）/ 本地内存 |
| 文档 | Springdoc OpenAPI / Swagger UI |
| 部署 | Dockerfile + docker-compose（postgres + redis + app） |

## 3. 项目结构

```text
src/main/java/com/support/agent
├── agent/          # Supervisor、Knowledge/Order/Refund/Escalation、Reviewer、Orchestrator
├── tool/           # 暴露给 LangChain4j 的业务工具（@Tool）
├── service/        # 工单、退款、审批、订单、知识检索、LLM 客户端、退款 Outbox、评估
├── repository/     # Spring Data JPA
├── controller/     # Chat / Ticket / Approval / Knowledge / Order / Evaluation / Usage
├── model/
│   ├── entity/     # 持久化实体
│   ├── dto/        # API 入参/出参
│   └── enums/      # 意图、工单状态、审批状态等
├── evaluation/     # 固定评估集执行器
├── security/       # Spring Security 凭证注册、认证过滤器、客户数据隔离校验
├── payment/        # 退款网关抽象（RefundGateway）与本地 Mock 实现
├── config/         # AI、Redis、Security、OpenAPI、Demo 数据、Prompt 加载
└── common/         # 统一响应、异常、TraceId、订单号解析

src/main/resources
├── application.yml / application-local.yml / application-docker.yml
├── db/migration/   # Flyway V1 初始化、V2 人工接管、V3 Token 用量、V4 退款执行与 Outbox、V5 Trace 轮次与索引
├── knowledge/      # FAQ、退款、配送、保修知识文档
├── prompts/        # Supervisor / Knowledge / Order / Refund / Escalation / Reviewer 及 *-agentic 提示词
├── static/admin/   # 客服工作台（查看工单、人工接管、人工回复）
└── evaluation/     # 25 条固定评估用例

src/test/java         # 路由单测、退款审批/Outbox/流式/安全集成测试、评估回归测试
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

首次启动会自动建表并写入演示数据（客户 `CUST-001` / `CUST-002`，以及 CUST-001 的 5 个订单和 CUST-002 的 1 个订单）。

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

默认 `AI_ENABLED=false`，系统使用规则路由 + 模板回答。开启后 Supervisor 使用 LLM 分类，Knowledge/Order Agent 使用 LLM 润色回答；退款链路仍保持确定性护栏。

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
| `CUSTOMER` | 对话、会话消息/记忆（仅限绑定 `customerNo`）、查询本客户订单 |
| `AGENT` | 客户侧能力 + 工单列表/详情/创建/状态流转/人工接管/人工回复/交还 AI、审批单查询、知识检索、Token 用量统计 |
| `ADMIN` | 全部管理能力，包括审批决策、人工接管、知识重建索引、评估回归、Token 用量统计 |
| `SERVICE` | 服务间调用：对话、订单、工单（不含人工接管/回复/交还）、审批单查询（不含决策）、知识检索/重建索引、评估、Token 用量统计 |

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

审批通过时：退款单变为 `APPROVED`、订单变为 `REFUNDING`、工单回到 `IN_PROGRESS` 并写入系统消息，同时在同一事务内写入 `outbox_events` 待执行事件；随后由 `RefundOutboxProcessor` 异步调用退款网关完成执行（成功后退款单 `EXECUTED`、订单 `REFUNDED`、工单 `RESOLVED`；重试耗尽则退款单 `FAILED`、工单 `ESCALATED` 转人工队列）。驳回则退款单变为 `REJECTED`、工单回到 `IN_PROGRESS`。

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

### 5.5 评估

```bash
curl -s -X POST http://localhost:8080/api/v1/evaluation/run \
  -H 'X-API-Key: demo-admin-key'
```

返回意图准确率、工具调用率、审批护栏通过率、整体通过率与逐条明细。

> 评估逐条通过编排器在独立事务中执行；结束后清理 `eval-` 前缀的工单/消息/轨迹/审批/退款/Outbox/用量数据，恢复预置订单 `ORD-2026001`..`ORD-2026004` 快照并清理评估会话记忆，因此可重复运行且不会污染演示数据。

### 5.6 流式输出（SSE）

```bash
curl -N -X POST http://localhost:8080/api/v1/chat/stream \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-customer-key' \
  -d '{"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}'
```

事件包括 `meta`（会话/工单/意图）、可选的 `progress`（`{"message":"..."}`，敏感/工具循环/并行路径生成阶段的进度提示）、`token`（`{"delta":"..."}`）、可选的 `replace`（`{"content":"..."}`）、`done`（完整 `ChatResponse`）；异常时返回 `error` 事件。

- 仅低风险只读单 Agent（`KNOWLEDGE` / `ORDER`）、未开启工具循环且无并行副意图时，模型 token 直接透传；其余路径（退款/升级、工具循环、并行）先完成 Reviewer 审查，再按固定小片段发送 `token`，保证 `token` 拼接结果等于 `done.answer` 与入库内容。
- 若直推答案被 Reviewer 改写，会发送 `replace` 事件要求客户端全量替换；流式模型调用在已输出部分内容后超时/失败时，会续接统一的“回复生成中断”兜底话术并继续推送，保持客户端拼接结果与最终答案一致。
- 配置 `AI_ENABLED=true` 且模型支持流式时逐 token 输出，确定性模式下按模板答案分段输出，事件格式一致。认证、客户隔离与同步 `/api/v1/chat` 相同。

### 5.7 客服工作台与人工接管

浏览器打开 <http://localhost:8080/admin/>，输入客服或管理员 API Key 后即可查看工单列表、详情（消息 / Agent 轨迹 / 审批单），执行人工接管、人工回复、交还 AI、状态流转与审批决策。

对应接口（`AGENT` / `ADMIN`，服务密钥不可调用接管/回复/交还）：

```bash
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/takeover -H 'X-API-Key: demo-agent-key'
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/messages \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-agent-key' \
  -d '{"content":"您好，人工客服正在为您处理。"}'
curl -X POST http://localhost:8080/api/v1/tickets/{ticketNo}/release -H 'X-API-Key: demo-agent-key'
```

接管后工单 `humanHandled=true`、`assignee/handledBy` 记录当前客服，客户继续发消息时 AI 暂停自动回复（仅落库并提示等待人工），人工回复以 `HUMAN_AGENT` 角色写入会话并同步记忆。点击“交还 AI”后恢复自动处理。

### 5.8 Token 与成本统计

```bash
curl -s 'http://localhost:8080/api/v1/usage/summary' -H 'X-API-Key: demo-agent-key'
curl -s 'http://localhost:8080/api/v1/usage/summary?from=2026-01-01T00:00:00Z&to=2026-12-31T23:59:59Z' \
  -H 'X-API-Key: demo-admin-key'
```

返回调用次数、输入/输出/总 token、预估成本，以及按 Agent、按模型分组统计。单价通过环境变量 `AI_INPUT_COST_PER_MILLION`、`AI_OUTPUT_COST_PER_MILLION` 配置（每百万 token 价格，默认 0），也可通过 `app.ai.model-prices.<model>.input-cost-per-million-tokens` / `output-cost-per-million-tokens` 按模型覆盖；确定性模式不产生用量记录。LLM 调用（Supervisor、Knowledge/Order 润色、工具循环、并行 Agent、Reviewer 修正）的 token 用量通过可继承线程上下文归集，在请求结束时以独立事务（`REQUIRES_NEW`）写入 `llm_usage` 表，业务回滚不会丢失费用记录。

### 5.9 工具循环扩展与并行调度

- 工具循环覆盖 `Order` / `Refund` / `Escalation`（统一由 `AGENT_TOOL_LOOP_ENABLED=true` 开启）：工具对象按请求在服务端绑定 `customerNo` / 工单 / 会话，模型无法伪造他人身份；退款工具只创建草稿与审批单，绝不直接执行退款；Escalation 未真正调用升级工具时自动回退确定性逻辑。
- 同一轮模型返回多个工具调用时通过虚拟线程并发执行，结果按原请求顺序回填；单个工具调用保持内联执行。
- 混合问题（如同时询问订单进度与退货政策）可并行调度只读专家 `ORDER` / `KNOWLEDGE`，主意图仍决定工单意图与审批护栏；`REFUND` / `ESCALATION` 永不作为并行副意图，写操作保持调用线程事务语义。响应按主意图优先合并答案、引用与 `toolsUsed`，轨迹记录 `parallel_agent` 与各 Agent 的 `tool_call`。可通过 `AGENT_PARALLEL_ENABLED`（默认 `true`）关闭，副 Agent 失败或超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）时自动降级为主回复。

## 6. 数据模型

| 表 | 说明 |
|----|------|
| `customers` | 客户主数据（`customer_no` 为业务主键） |
| `orders` | 演示订单、物流、金额、签收时间 |
| `conversations` | 会话元数据（标题、最后消息时间） |
| `tickets` | 工单（PENDING / IN_PROGRESS / WAITING_APPROVAL / RESOLVED / ESCALATED / CLOSED） |
| `ticket_messages` | 用户、Agent、人工、系统消息，含引用 JSON |
| `agent_traces` | 每一步 Agent 决策、工具调用、耗时（含 `turn_no` / `step_no`，按 `turn_no, step_no` 排序） |
| `approval_requests` | 敏感操作审批单 |
| `refund_requests` | 退款草稿与执行状态（DRAFT / PENDING_APPROVAL / APPROVED / EXECUTING / EXECUTED / FAILED / REJECTED，含 `executed_at` / `external_refund_no` / `failure_reason`） |
| `outbox_events` | 事务性 Outbox 事件（`(event_type, aggregate_key)` 唯一，退款执行队列、重试次数与下次重试时间） |
| `llm_usage` | 每次请求的 LLM Token 用量与预估成本 |
| `knowledge_embedding` | pgvector 表，由应用启动时自动创建 |

工单按意图域隔离复用：`REFUND`、`ESCALATION`/`UNKNOWN`、`KNOWLEDGE`/`ORDER` 各自维护活跃工单，互不阻塞。

工单状态流转（`TicketService.transition` 统一校验，非法流转返回业务错误；`RESOLVED` 仅可转为 `CLOSED`，`CLOSED` 不可再变更）：

```text
PENDING -----------> IN_PROGRESS / WAITING_APPROVAL / ESCALATED / RESOLVED / CLOSED
IN_PROGRESS -------> WAITING_APPROVAL / ESCALATED / RESOLVED / CLOSED
WAITING_APPROVAL --> IN_PROGRESS / ESCALATED / RESOLVED / CLOSED
ESCALATED ---------> IN_PROGRESS / RESOLVED / CLOSED
RESOLVED ----------> CLOSED
CLOSED ------------> (终态)
```

人工通过 `PATCH /api/v1/tickets/{ticketNo}/status` 变更状态时会记录 `status_change` trace 步骤。`ApprovalService.decide()` 通过 `ApprovalRequest` 行级悲观锁保证重复/并发决策仅执行一次；按动作类型分发到 `ApprovalActionHandler`（当前支持 `REFUND`），未知审批动作 fail-closed 返回“暂不支持”。审批通过后在同一事务内写入 `outbox_events`（`REFUND_EXECUTION_REQUESTED`，聚合键为退款单号，保证幂等），由 `RefundOutboxScheduler` 轮询 `RefundOutboxProcessor` 调用 `RefundGateway`（默认 `MockRefundGateway`，幂等键为退款单号）异步执行退款：成功后退款单 `EXECUTED`、订单 `REFUNDED`、工单 `RESOLVED` 并写入系统消息；失败按退避重试，重试耗尽后退款单 `FAILED`、工单 `ESCALATED` 转人工队列。若审批单 `PENDING` 期间工单已进入 `RESOLVED` / `CLOSED`，审批仍可正常决策，不强行回退工单状态，只追加 `resolution` 与审批系统消息。

## 7. 测试与评估

```bash
mvn test
```

包含：

1. `RuleBasedRouterTest` / `HybridIntentClassifierTest`：路由规则与 LLM JSON 解析单测（退款政策类问题、混合意图、LLM 异常/非法输出回退、敏感意图不并行）。
2. `RefundApprovalFlowTest`：对话 → 退款草稿 → 审批通过（写入 Outbox）→ `RefundOutboxProcessor` 执行 → 退款/订单/工单终态联动。
3. `RefundEligibilityTest`：退款资格校验（缺失签收时间 fail-closed、7 天窗口、可退状态白名单）。
4. `RefundOutboxRetryTest`：网关失败时使用同一幂等键重试、退避与重试耗尽后的 `FAILED` / 工单 `ESCALATED` 处理。
5. `EvaluationAcceptanceTest`：25 条固定用例回归，断言意图准确率 ≥ 90%、审批护栏 100% 通过。
6. `SecurityIntegrationTest`：401/403 统一响应、API Key / Bearer / 服务密钥认证、角色授权、客户数据隔离与用量接口权限。
7. `AdminTakeoverIntegrationTest`：人工接管、人工回复、AI 暂停/交还、终态工单拒绝接管与工作台页面访问。
8. `StreamingChatIntegrationTest`：SSE `meta`/`token`/`done` 事件、流式内容与最终答案一致、流式接口认证与客户隔离。
9. `StreamingConsistencyTest`：流式超时/中断后客户端拼接结果与入库内容一致、Reviewer 改写触发 `replace` 事件。
10. `ToolLoopIntegrationTest`：Order / Refund / Escalation 工具循环、提示注入隔离、退款草稿护栏、失败降级与 Token 用量/成本落库。
11. `ToolLoopStreamingConsistencyTest`：工具循环路径抑制生成期 token、先审后发并保证最终分片与答案一致。
12. `ToolLoopParallelToolExecutionTest`：同一轮多工具请求并发执行、结果顺序与耗时验证。
13. `ParallelAgentDispatcherTest` / `ParallelAgentIntegrationTest`：并行 Agent 合并、失败/超时降级、禁用开关、敏感意图过滤，以及混合订单 + 政策问题的答案/引用/工具合并与 `parallel_agent` 轨迹。
14. `ReviewerAgentTest`：基于 `GuardrailFacts` 的退款措辞（含“退款成功”等变体）与知识引用护栏、LLM 修正调用、合法审批草稿不误伤。
15. `AgentContractTest`：Knowledge / Order / Refund / Escalation 契约测试（引用、越权统一提示、只建草稿、实际升级）。
16. `ApprovalAndTicketStateTest`：重复/并发审批幂等、未知审批动作 fail-closed、工单状态机校验与 `status_change` 轨迹。
17. `TicketStateIsolationTest`：按意图域隔离工单、退款创建失败不产生孤儿数据、只读请求不触碰审批中工单、终态工单仍可审批决策。
18. `P05TransactionAndUsageTest` / `TraceGovernanceIntegrationTest`：LLM 调用在事务外执行、用量 `REQUIRES_NEW` 落库、多轮 `turn_no` / `step_no` 有序递增与摘要截断。
19. `LlmUsageServiceParallelTest` / `LlmUsageServiceSummaryTest`：并行工作线程中的 Token 用量归集、数据库聚合汇总与按模型单价覆盖。

### 配置组合与降级路径

| 配置 | 默认 | 行为 |
|------|------|------|
| `AI_ENABLED` | `false` | 规则路由 + 模板回答 + 关键词检索；开启后使用 LLM Supervisor 与 Agent 润色，异常自动回退确定性路径 |
| `AGENT_TOOL_LOOP_ENABLED` | `false` | 开启后 Order/Refund/Escalation 走 LangChain4j 工具循环；超轮次/失败/未实际升级时回退确定性逻辑 |
| `AGENT_PARALLEL_ENABLED` | `true` | 只读 `ORDER` / `KNOWLEDGE` 副意图并行；副 Agent 失败/超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）仅保留主回复并在轨迹标记 `failed` |
| `app.agent.reviewer-enabled` | `true` | 确定性 Reviewer 护栏开关；LLM 修正另受 `AGENT_MAX_REVIEW_ROUNDS` 约束 |
| `AGENT_MAX_REVIEW_ROUNDS` | `1` | Reviewer 对违规措辞（未授权退款表述、知识引用缺失）回传修正的最大轮数；确定性护栏始终生效 |
| `AGENT_STREAM_TIMEOUT` / `AGENT_SSE_TIMEOUT` | `110s` / `120s` | 流式链路总预算（约束单次流式 LLM 等待时间）与 SSE 连接超时，后者应大于前者 |
| `RAG_VECTOR_STORE` | `none` | 可选 `pgvector`（docker）；未启用/向量失败时回退关键词/bigram 检索，无命中不编造并建议转人工 |
| `MEMORY_STORE` | `in-memory`（local） | `docker` 使用 `redis`；Redis 不可用时记忆读写降级为空，消息仍落库 |
| `REFUND_GATEWAY` | `mock` | 退款执行网关实现，默认 `MockRefundGateway`；真实渠道通过 `RefundGateway` 适配器接入 |
| `REFUND_OUTBOX_ENABLED` | `true` | 退款 Outbox 后台轮询开关；测试可关闭后手动调用 `RefundOutboxProcessor.processDueEvents()` |
| `REFUND_OUTBOX_POLL_INTERVAL_MS` / `REFUND_OUTBOX_MAX_RETRIES` / `REFUND_OUTBOX_RETRY_BACKOFF` | `2000` / `5` / `30s` | 轮询间隔、重试上限与退避基数（失败重试按 `retryCount × backoff` 递增） |

Supervisor 返回非法 JSON、未知意图或空结果时自动回退 `RuleBasedRouter`；LLM 输出的 `parallelIntents` 仅保留 `ORDER` / `KNOWLEDGE` 且 `ESCALATION` / `UNKNOWN` 主意图不并行。

## 8. 生产化待办（骨架已留扩展点）

已完成 P1：

- 流式输出（SSE，`POST /api/v1/chat/stream`；低风险只读单 Agent 逐 token 直推，敏感/工具循环/并行路径先审后发并支持 `replace` 事件，确定性模式分段输出）。
- 简单管理后台（`/admin/` 查看工单、轨迹、审批）与人工接管 / 人工回复 / 交还 AI。
- Token 与预估成本统计（`llm_usage` 表、`GET /api/v1/usage/summary`、按 Agent / 模型分组）。
- 多 Agent 循环修正与并行编排：`Order` / `Refund` / `Escalation` LangChain4j 工具循环（默认关闭，`AGENT_TOOL_LOOP_ENABLED=true`）+ Reviewer 违规回传修订（`AGENT_MAX_REVIEW_ROUNDS`，默认 1）+ 多工具并发执行 + 只读 `ORDER` / `KNOWLEDGE` 并行调度（`AGENT_PARALLEL_ENABLED`，默认 `true`；超时 `AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）。
- 退款审批执行闭环：审批通过后写入 Outbox 异步执行、网关幂等键、失败退避重试与重试耗尽转人工（默认 `MockRefundGateway`，可通过 `RefundGateway` 接入真实渠道）。

仍待扩展：

- 可选的生产化增强：将静态 API Key / 服务密钥升级为可轮换、可吊销的凭证体系（如 API Key 数据库化管理，或接入 OAuth2 / JWT / 统一身份中心），支持租户级角色与审计（当前已接入 Spring Security 无状态认证与角色授权，演示与内部场景已够用）。
- 审批执行接入真实支付/退款网关（Outbox、幂等键与重试状态机已就绪，当前默认 `MockRefundGateway`）。
- 工单分配、SLA、通知；管理后台前端体系化与多客服协同。
- 前端聊天界面、Micrometer 指标与分布式链路追踪。
- 向量索引增量更新与文档版本管理。
- 评估集扩充到真实线上分布，并加入 LLM-as-judge 与人工抽检。

## 9. 设计说明

- **为什么默认关闭 AI**：保证 CI、演示、评估可重复，避免模型波动导致测试不稳定；配置 Key 后自动切换为 LLM 增强模式。
- **为什么退款不交给 LLM 执行**：退款是不可逆的资金操作，采用“Agent 生成草稿 + 人工审批 + 服务端执行”的硬约束，而不是依赖 Prompt 约束模型。
- **为什么引用存文本 JSON**：H2 与 PostgreSQL 都能运行，避免骨架阶段引入 `jsonb` 方言差异。
- **为什么长时间记忆双写**：Redis 提供短窗口上下文，`ticket_messages` 提供可审计的长期记录。

更多设计细节见 [docs/architecture.md](docs/architecture.md)，决策轨迹示例见 [docs/decision-log-example.md](docs/decision-log-example.md)。
