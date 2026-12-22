# 架构说明

## 1. 分层

```mermaid
flowchart LR
    subgraph API
        Chat[ChatController]
        Ticket[TicketController]
        Approval[ApprovalController]
        Knowledge[KnowledgeController]
        Eval[EvaluationController]
    end

    subgraph Application
        Orchestrator[AgentOrchestrator]
        Supervisor[HybridIntentClassifier]
        Agents[Knowledge / Order / Refund / Escalation]
        Reviewer[ReviewerAgent]
        Services[Ticket / Refund / Approval / Order / Knowledge]
        Trace[AgentTraceService]
    end

    subgraph Infrastructure
        JPA[(PostgreSQL / H2)]
        Redis[(Redis)]
        PgVector[(pgvector)]
        LLM[OpenAI-compatible LLM]
    end

    Chat --> Orchestrator
    Orchestrator --> Supervisor
    Supervisor -. optional .-> LLM
    Orchestrator --> Agents
    Agents --> Services
    Agents -. optional .-> LLM
    Orchestrator --> Reviewer
    Orchestrator --> Trace
    Services --> JPA
    Orchestrator --> Redis
    Services --> PgVector
```

## 2. 一次对话的处理顺序

1. `ConversationService` 获取/创建会话，校验会话归属。
2. `ConversationMemoryService` 写入用户消息并读取最近上下文。
3. `HybridIntentClassifier` 路由：
   - 有 LLM：使用 `supervisor.md` 提示词输出 JSON（可选 `parallelIntents`）；解析失败自动回退规则。
   - 无 LLM：`RuleBasedRouter` 基于关键词与订单号打分，可为混合问题补充只读副意图。
4. `TicketService` 找到会话下活跃工单，或创建新工单。
5. 持久化用户消息。
6. `ParallelAgentDispatcher` 按意图分发到专家 Agent（专家只读即可并行的 `ORDER` / `KNOWLEDGE` 副意图使用虚拟线程并行，`REFUND` / `ESCALATION` 只作为主意图且写操作保持在调用线程事务内）：
   - `KnowledgeAgent`：向量检索或本地关键词检索，生成带引用的回答。
   - `OrderAgent`：解析订单号，调用订单/物流服务。
   - `RefundAgent`：校验资格，创建退款草稿和审批单（绝不执行退款）。
   - `EscalationAgent`：标记工单升级到人工队列。
   - 开启 `AGENT_TOOL_LOOP_ENABLED=true` 时，Order / Refund / Escalation 通过 LangChain4j 工具循环调用服务端绑定的 `@Tool`；同一轮多个工具请求并发执行、按请求顺序回填结果，失败或无有效业务结果时回退确定性逻辑。
7. `ReviewerAgent` 做确定性护栏检查（敏感操作、退款措辞、引用缺失），可用 LLM 做有限轮修正。
8. 持久化 Agent 回复、更新工单状态、写入会话记忆。
9. 返回 `ChatResponse`（或经 SSE 输出 `meta` / `token` / `done`），包含完整 `trace`。

每个步骤都会写入 `agent_traces`：`step_no`、`agent`、`action`、输入/输出摘要、`decision`、耗时；并行调度额外记录 `parallel_agent` 步骤。

## 3. 人工审批状态机

```mermaid
stateDiagram-v2
    [*] --> PENDING: 审批单创建
    PENDING --> APPROVED: 管理员通过
    PENDING --> REJECTED: 管理员驳回
    APPROVED --> [*]
    REJECTED --> [*]
```

退款审批通过后的副作用（同一事务）：

1. `refund_requests.status = APPROVED`
2. `orders.status = REFUNDING`
3. `tickets.status = RESOLVED`，写入 `resolution` 与系统消息

驳回则退款单变为 `REJECTED`，工单回到 `IN_PROGRESS`。

## 4. 记忆与持久化

| 数据 | 存储 | 生命周期 |
|------|------|----------|
| 多轮上下文 | Redis / 内存 `ChatMemoryStore` | 24h 滑动窗口，默认 20 条 |
| 完整对话 | `ticket_messages` | 永久（工单归档） |
| 工单状态 | `tickets` | 永久 |
| Agent 决策 | `agent_traces` | 永久 |
| 知识原文 | classpath `knowledge/*.md` | 随版本发布 |
| 知识向量 | pgvector `knowledge_embedding` | 手动重建，可持久化 |

## 5. 失败与降级

- **无 API Key**：规则路由 + 模板回答，功能与审批链路不受影响。
- **LLM 超时/异常**：`LlmClient` 捕获后返回空，Agent 使用模板答案。
- **Redis 不可用**：记忆读写降级为空/忽略，工单消息仍完整落库。
- **向量检索失败**：自动回退到关键词检索。
- **知识库无命中**：明确告知无资料并提示转人工，不编造。
- **工具循环失败 / 超轮次**：回退确定性 Agent；退款工具未成功生成草稿时同样回退确定性草稿流程。
- **并行副 Agent 失败 / 超时**：只保留主回复，轨迹标记该副 Agent `failed`，不阻塞主流程。

## 6. 安全边界

- Spring Security 无状态过滤链：外部 API 使用 `X-API-Key` / `Authorization: Bearer`，服务间调用使用 `X-Service-Key`；未认证 401 / 无权限 403 均返回统一 `ApiResponse`。
- 角色授权：`CUSTOMER` / `AGENT` / `ADMIN` / `SERVICE`；审批决策仅 `ADMIN`，重建索引与评估允许 `ADMIN` / `SERVICE`。
- `CUSTOMER` 凭证绑定 `customerNo`，对话、会话记录与订单查询会校验归属，越权返回 403。
- 所有订单查询校验 `customerNo`，越权查询统一返回“订单不存在”。
- 退款只能生成草稿，审批通过后由服务端执行。
- Reviewer 拦截“已退款 / 退款成功”等未授权表述。
- 日志通过 `traceId` 串联，但不会记录 API Key、服务密钥或完整模型请求（可通过 `app.ai.log-requests` 临时开启）。

## 7. 后续演进

- 将 `ParallelAgentDispatcher` 的分发替换为 LangChain4j `SupervisorAgent` / `sequence` 编排。
- 审批执行改为事件驱动（Outbox + MQ），支持重试与幂等。
- Tool 层接入真实订单/支付服务，并通过 AiServices 自动生成工具调用。
- 补齐独立前端聊天界面与可观测性体系。
