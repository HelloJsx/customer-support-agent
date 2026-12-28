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
2. `ConversationMemoryService` 写入用户消息并读取最近上下文；`ConversationContextStore` 读取会话结构化槽位（`lastOrderNo` / `lastIntent` / `pendingClarification` / `activeTicketIdByDomain`），当前消息显式订单号优先写入槽位。
3. `HybridIntentClassifier` 路由：
   - 高置信单一明确规则直接放行，跳过 Supervisor LLM 调用；低置信、混合意图与承接句再调用 `supervisor.md`，输入附带槽位摘要与最近若干轮压缩历史；解析失败自动回退规则。
   - `RuleBasedRouter` 基于关键词与订单号打分；存在 `pendingClarification` 且当前句无明显新意图（如仅回复订单号）时保持原业务意图；`ESCALATION` 仅匹配“转人工/人工客服/人工服务/找人工”等短语而不误伤“人工审批”；无法匹配时返回 `UNKNOWN`。
4. `TicketService` 按意图/业务域查找可复用工单或创建独立工单（REFUND、ESCALATION、KNOWLEDGE/ORDER/UNKNOWN 各自隔离，不再跨类型复用同一活跃工单）。
5. 持久化用户消息。
6. `ParallelAgentDispatcher` 按意图分发到专家 Agent（专家只读即可并行的 `ORDER` / `KNOWLEDGE` 副意图使用虚拟线程并行，`REFUND` / `ESCALATION` 只作为主意图且写操作保持在调用线程事务内）：
   - `KnowledgeAgent`：知识文档按 Markdown 标题层级切 chunk（携带 `headingPath` / `chunkIndex`），关键词检索使用内存 BM25（IDF + 停用词过滤 + 绝对最低分阈值），向量可用时与向量召回以 RRF 融合去重，最终按“每文档最多 2 段 + 全局 topK”返回；回答只保留正文实际 `[n]` 引用的 citation 并重排编号，越界编号剔除，声称“暂无资料”时清空引用。运行时检索基于 `knowledge_documents` 中 `PUBLISHED` 文档构建的不可变索引快照；启动时从 classpath `*.md` 补齐缺失种子，发布/下架后即时重建快照（无需重启）。
   - 知识库运营由 `KnowledgeDocumentService` 提供（`/api/v1/knowledge/documents`）：草稿新增/编辑、发布、下架与草稿检索预览；仅 `ADMIN` 可写，`AGENT` / `ADMIN` / `SERVICE` 可读/预览。发布或下架后同步刷新 BM25 快照，向量可用时异步重建批次。全量 `reindex` 先以新 `indexBatch` 写入新向量批次，再切换 `knowledge_index_state.active_batch`，最后清理旧批次，期间旧批次持续可查、无空窗；`EmbeddingModel` 不可用时直接返回含 `AI_ENABLED=true` / docker 配置说明的友好错误，不改动旧索引。
   - `OrderAgent`：解析订单号（当前消息显式单号优先，其次会话槽位 `lastOrderNo`），调用订单/物流服务。
   - `RefundAgent`：校验资格，创建退款草稿和审批单（绝不执行退款）；订单号同样支持槽位继承。
   - `EscalationAgent`：标记工单升级到人工队列。
   - `ClarificationAgent`：处理 `UNKNOWN` 意图，输出澄清追问模板，不盲目升级人工、不编造知识回答；回复要求提供订单号时记录 `pendingClarification` 供下一轮承接。
   - 开启 `AGENT_TOOL_LOOP_ENABLED=true` 时，Order / Refund / Escalation 通过 LangChain4j 工具循环调用服务端绑定的 `@Tool`；同一轮多个工具请求并发执行、按请求顺序回填结果，失败或无有效业务结果时回退确定性逻辑。
   并行结果合并时主意图答案优先，按空白段落归一化去重，未命中知识库（无引用且为“暂无资料”话术）的 `KNOWLEDGE` 副回复不会拼接进主答案；参与本轮且成功贡献内容/引用的有效意图集合会传给 Reviewer，使知识引用护栏同样覆盖并行副意图。
7. `ReviewerAgent` 依据本轮有效意图（主意图 + 成功贡献的并行副意图）与合并后的 `GuardrailFacts` 做确定性护栏检查（敏感操作、退款措辞、引用缺失/越界），可用 LLM 做有限轮修正。
8. 持久化 Agent 回复、更新工单状态、写入会话记忆，并在短事务提交后保存会话槽位（`lastOrderNo` / `lastIntent` / `pendingClarification` / `activeTicketIdByDomain`）。
9. 返回 `ChatResponse`（或经 SSE 输出 `meta` / `token` / `done`，按需附带 `progress` / `replace` 事件），包含完整 `trace`。
10. 并行 Agent、工具循环并发工具与 SSE 流式服务等虚拟线程任务统一通过 `AsyncContextPropagation` 传播 MDC `traceId` 与 Spring `SecurityContext`，任务结束后恢复/清理线程上下文。
11. 人工/系统消息实时推送：`humanReply`、审批决议系统消息与退款执行结果落库后，在事务提交后通过 `ConversationEventBus`（当前为进程内广播）发布；客户可订阅 `GET /api/v1/chat/{conversationId}/events`（SSE 先发 `connected`，随后推送 `message` 事件），断线重连通过 `GET /api/v1/chat/{conversationId}/messages?afterId=&since=&limit=` 增量补偿。

SSE 流式一致性策略：

- 仅低风险只读单 Agent（`KNOWLEDGE` / `ORDER`）、未开启工具循环且无并行副意图时允许模型 token 直推；其余路径（退款/升级、工具循环、并行）在生成阶段只推 `progress` 进度事件，Reviewer 审查通过后再按固定小段落发送 `token`，保证 `token` 拼接结果 == `done.answer` == 入库内容。
- 已直推的场景如果 Reviewer 改写导致最终答案变化，发送 `replace` 事件（`{"content": "<最终答案>"}`）要求客户端全量替换；若流式调用在已输出部分内容后超时/失败，会向 token 流续接统一的“回复生成中断”兜底话术，保证客户端拼接结果与最终答案、入库内容一致。
- 超时预算：`app.agent.stream-timeout`（整条流式链路预算，默认 110s）与 `app.agent.sse-timeout`（SseEmitter 超时，默认 120s）协同配置，单次流式 LLM 等待时间取 `app.ai.timeout` 与剩余链路预算的较小值。

每个步骤都会写入 `agent_traces`：`turn_no`（每次对话请求递增）、`step_no`（按工单单调递增，SQL `MAX` 计算，不再每轮重置为 1）、`agent`、`action`、输入/输出摘要（写库前截断到 1000 字符）、`decision`、耗时与创建时间；`AgentStepView` / `TicketService.detail().traces` 返回 `stepNo`、`turnNo`、`inputSummary`、`outputSummary`、`createdAt`。并行调度额外记录 `parallel_agent` 步骤。工具循环与确定性 Agent 的真实工具调用都会记录实际耗时与结果摘要（确定性服务调用也写入 `ToolInvocation` 捕获）；工具循环执行工具后超轮次/失败回退时，已执行调用会同时补入 `toolsUsed` 与 `tool_call` trace。`draft_answer` 耗时取主 Agent 实际运行耗时并扣除本轮工具调用耗时（不包含并行副 Agent 等待与工具执行时间）；`review_answer` 记录 Reviewer 最终看到的输入（revise 后的文本）。

### 2.1 事务边界与用量统计

- 非流式 `chat()` 与流式 `chatStreaming()` 采用同一短事务结构：会话准备/人工接管检查在短事务内，意图分类 LLM 调用、专家 Agent 调度与工具循环均在事务外，最后用短事务持久化回复、状态与 trace，避免 LLM 调用长时间占用数据库连接。
- `LlmUsageService.flush()` 使用 `REQUIRES_NEW` 独立事务，并在 `chat()` / `chatStreaming()` 的 `finally` 中兜底调用，业务事务回滚或中途异常也不会丢失已消耗 token 与成本记录。
- 用量汇总改为数据库 `GROUP BY agent/model` 聚合查询并按时间范围过滤；`app.ai.model-prices.<model>.input-cost-per-million-tokens` / `output-cost-per-million-tokens` 支持按模型覆盖单价，未配置时回退全局默认单价。
- 评估 `EvaluationService.run()` 按可配置 JSONL 数据集（默认 `classpath:evaluation/cases.jsonl`）逐条运行，每条 case 独立会话；支持单轮与 `followUpMessages` 多轮承接、期望意图/工具/审批/关键事实/引用来源/澄清拒答/末轮订单槽位等断言。每条 case 结束后按对应会话清理工单、消息、审批、退款、trace、用量与会话记忆/槽位，全部结束后恢复预置订单快照，不再依赖大事务回滚。报告在原有意图/工具/审批/通过率之外新增 `answerFactAccuracy`、`citationHitRate`、`citationFaithfulnessRate`、`unauthorizedCommitmentInterceptionRate`、`clarificationRefusalAccuracy`、`multiTurnAccuracy`，以及可选 `llmJudgeEnabled` / `llmJudgePassRate`；`metadata` 记录运行模式、模型名、Prompt 内容哈希、知识库版本哈希、数据集路径/条数和向量检索是否启用。确定性模式始终不调用 LLM-as-judge；开启 `EVALUATION_LLM_JUDGE=true` 时由 `EvaluationJudge` 评分。`ScriptedLlmEvaluationTest` 用脚本化 Chat/Embedding 模型在默认测试中覆盖 LLM 路由、工具循环、Reviewer 改写、向量检索与裁判；真实 LLM 评测置于 `ai-evaluation` profile 与 JUnit `ai-evaluation` 标签（默认 surefire 排除，`-Pai-evaluation` 手动触发）。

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
3. 写入 `outbox_events`（`REFUND_EXECUTION_REQUESTED`，聚合键为退款单号，保证幂等）
4. 工单回到 `IN_PROGRESS`，写入 `resolution` 与系统消息说明“退款处理中，等待执行”，不宣称已执行

驳回则退款单变为 `REJECTED`，工单回到 `IN_PROGRESS`。若审批单 `PENDING` 期间工单已被人工置为 `RESOLVED`/`CLOSED`，审批仍可正常通过或驳回：不强行回退工单状态，只追加 `resolution` 与审批决议系统消息。

退款草稿创建会在任何写入前校验工单状态合法性；`createDraft` 不再使用 `noRollbackFor`，工单状态异常会向上抛出并回滚事务，不再产生孤儿退款单/审批单。

退款执行状态机（由 `RefundOutboxScheduler` 轮询 `RefundOutboxProcessor`，经 `RefundGateway` 执行；默认 `MockRefundGateway`，可通过 `app.refund.gateway` 替换）：

```mermaid
stateDiagram-v2
    [*] --> PENDING_APPROVAL: 创建退款草稿
    PENDING_APPROVAL --> APPROVED: 审批通过并入 Outbox
    PENDING_APPROVAL --> REJECTED: 审批驳回
    APPROVED --> EXECUTING: 开始执行
    EXECUTING --> EXECUTED: 网关成功
    EXECUTING --> EXECUTING: 网关失败且未达重试上限（退避重试）
    EXECUTING --> FAILED: 重试耗尽
```

- 执行成功：`refund_requests.status = EXECUTED`（记录 `executed_at` / `external_refund_no`）、`orders.status = REFUNDED`、工单 `RESOLVED` 并写入系统消息。
- 重试耗尽：`refund_requests.status = FAILED`（记录 `failure_reason`）、工单 `ESCALATED` 转人工队列并写入失败消息。
- 网关调用使用退款单号作为幂等键；Outbox 事件按 `(event_type, aggregate_key)` 唯一约束防止重复执行。

审批执行与并发约束：

- `ApprovalService` 通过 `ApprovalActionHandler` 策略按动作类型执行副作用，目前显式支持 `REFUND`；未知动作直接抛 `BusinessException.invalidState`（fail-closed），不会只记录日志就标记审批通过。
- `decide()` 对审批单行加悲观锁（`PESSIMISTIC_WRITE`）并在同一事务内校验 `PENDING` 状态，重复或并发决策只有一次生效，其余返回“审批单已处理”。
- 审批号 / 退款号 / 工单号在生成时做唯一性检查并重试，避免随机号冲突触发数据库唯一约束异常。

工单状态机（所有状态变更统一经 `TicketService.transition()` / `validateTransition()` 校验；`ESCALATED` 不允许直接转 `WAITING_APPROVAL`，退款诉求使用独立退款工单）：

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> IN_PROGRESS
    PENDING --> WAITING_APPROVAL
    PENDING --> ESCALATED
    PENDING --> RESOLVED
    PENDING --> CLOSED
    IN_PROGRESS --> WAITING_APPROVAL
    IN_PROGRESS --> ESCALATED
    IN_PROGRESS --> RESOLVED
    IN_PROGRESS --> CLOSED
    WAITING_APPROVAL --> IN_PROGRESS
    WAITING_APPROVAL --> ESCALATED
    WAITING_APPROVAL --> RESOLVED
    WAITING_APPROVAL --> CLOSED
    ESCALATED --> IN_PROGRESS
    ESCALATED --> RESOLVED
    ESCALATED --> CLOSED
    RESOLVED --> CLOSED
    CLOSED --> [*]
```

非法流转抛 `BusinessException.invalidState`；人工通过 `PATCH /api/v1/tickets/{ticketNo}/status` 变更状态时额外记录 `status_change` trace 步骤。`RESOLVED` / `CLOSED` 记录 `closedAt`，`CLOSED` 为终态。保留 `PENDING -> RESOLVED` 以兼容管理后台直接关闭新建工单的既有行为。

人工接管生命周期：`tickets.human_last_active_at` 记录接管与最近一次人工回复时间；超过 `app.agent.takeover-timeout`（默认 30m，`0` 禁用）后，定时巡检（`app.agent.takeover-check-interval-ms`）或下一条客户消息触发的懒释放会自动交还 AI，写入系统消息并发布事件。管理员可通过 `POST /api/v1/tickets/{ticketNo}/release` 或 `POST /api/v1/tickets/{ticketNo}/force-release` 强制释放他人接管的工单。`CUSTOMER` 可只读查询自身工单与审批：`GET /api/v1/tickets/my`、`GET /api/v1/tickets/my/{ticketNo}`、`GET /api/v1/approvals/my`、`GET /api/v1/approvals/my/{approvalNo}`（同时现有列表/详情接口对 `CUSTOMER` 强制按绑定 `customerNo` 过滤并校验归属，忽略伪造的 `customerNo` 参数）。

## 4. 记忆与持久化

| 数据 | 存储 | 生命周期 |
|------|------|----------|
| 多轮上下文 | Redis / 内存 `ChatMemoryStore` | 24h 滑动窗口，默认 20 条 |
| 会话槽位 | Redis Hash `chat:context:{conversationId}` / 内存 `ConversationContextStore` | 与记忆相同的 TTL；Redis 异常时降级为本实例内存 |
| 完整对话 | `ticket_messages` | 永久（工单归档） |
| 工单状态 | `tickets`（含 `human_last_active_at` 接管超时基准） | 永久 |
| Agent 决策 | `agent_traces` | 永久 |
| 知识原文 | `knowledge_documents`（启动时从 classpath `knowledge/*.md` 补齐种子） | 永久；`DRAFT` / `PUBLISHED` / `ARCHIVED` + 乐观锁 version，运行时检索只用已发布版本 |
| 向量索引状态 | `knowledge_index_state` | 记录当前生效的向量批次，`reindex` 写新批次后原子切换 |
| 知识向量 | pgvector `knowledge_embedding` | 按 `indexBatch` 分批写入，手动/发布后异步重建，可持久化 |

## 5. 失败与降级

- **无 API Key / `AI_ENABLED=false`**：规则路由 + 模板回答 + 关键词检索，功能与审批链路不受影响。
- **LLM 超时/异常/返回空**：`LlmClient` 返回空，Router 与各 Agent 自动回退规则/模板路径。
- **Supervisor 输出非法 JSON / 未知意图**：`HybridIntentClassifier` 解析失败自动回退 `RuleBasedRouter`；LLM 给出的 `parallelIntents` 仅保留 `ORDER` / `KNOWLEDGE` 且去重，`ESCALATION` / `UNKNOWN` 主意图不并行。
- **Redis 不可用**：记忆读写降级为空/忽略，会话槽位降级为本实例内存；工单消息仍完整落库。
- **向量检索失败 / 索引重建失败**：查询失败自动回退 BM25；`reindex` 在生成 embedding 或写入新批次失败时保留旧生效批次不变，不会先清空旧索引；EmbeddingModel 缺失（如 docker 默认 pgvector 但 `AI_ENABLED=false`）时返回明确配置指引。
- **知识库无命中**：明确告知无资料并提示转人工，不编造。
- **工具循环失败 / 超轮次**：回退确定性 Agent；退款工具未成功生成草稿时同样回退确定性草稿流程。工具执行异常对模型统一返回“工具暂时不可用，请稍后再试”，详细异常仅记录服务端日志（含 traceId）；当前用户消息只会在模型输入中出现一次。
- **并行副 Agent 失败 / 超时**：只保留主回复，轨迹标记该副 Agent `failed`，不阻塞主流程；无引用且为“知识库暂无资料”话术的知识库副回复不会拼接到最终答案，也不纳入 Reviewer 的知识意图维度。
- **审批动作未注册处理器 / 重复决策**：未知动作 fail-closed 并回滚事务；重复或并发决策被拒绝，敏感操作最多执行一次。

## 5.1 配置组合

| 配置 | 默认 | 说明 |
|------|------|------|
| `AI_ENABLED` | `false` | 开启后才创建 Chat/Embedding 模型 Bean；测试与评估固定使用 `false` |
| `AGENT_TOOL_LOOP_ENABLED` | `false` | 开启后 Order/Refund/Escalation 走 LangChain4j 工具循环，失败回退确定性逻辑 |
| `AGENT_PARALLEL_ENABLED` | `true` | 允许只读 `ORDER` / `KNOWLEDGE` 副意图并行；关闭后串行/仅主意图 |
| `AGENT_PARALLEL_AGENT_TIMEOUT` | `30s` | 副 Agent 超时后丢弃其答案并记录 `failed` |
| `AGENT_STREAM_TIMEOUT` | `110s` | 流式请求整链路超时预算，约束单次流式 LLM 等待时间 |
| `AGENT_SSE_TIMEOUT` | `120s` | SseEmitter 超时，应大于 `AGENT_STREAM_TIMEOUT` |
| `AGENT_TAKEOVER_TIMEOUT` | `30m` | 人工接管空闲超时后自动交还 AI（`0` 禁用）；下一条客户消息也会触发懒释放 |
| `AGENT_TAKEOVER_CHECK_INTERVAL_MS` | `300000` | 接管超时定时巡检间隔（毫秒） |
| `AGENT_REVIEWER_ENABLED` | `true` | 确定性 Reviewer 护栏；LLM 修正额外受 `AGENT_MAX_REVIEW_ROUNDS` 约束 |
| `RAG_VECTOR_STORE` | `none` | 可选 `pgvector`（docker）；未启用或向量不可用时回退 BM25 检索 |
| `app.rag.max-chunks-per-document` | `2` | 每篇文档最多返回的 chunk 数，受全局 topK 预算约束 |
| `app.rag.keyword-min-score` | `1.5` | BM25 绝对最低相关分阈值，低于该值不返回引用 |
| `app.rag.rrf-k` | `60` | 向量 + 关键词混合召回的 RRF 融合常数 |
| `MEMORY_STORE` | `in-memory`（local） | `docker` 使用 `redis`；Redis 不可用时记忆读写降级为空，会话槽位降级为本实例内存 |
| `REFUND_GATEWAY` | `mock` | 退款执行网关实现；默认 `MockRefundGateway`，真实渠道通过适配器接入 |
| `REFUND_OUTBOX_ENABLED` | `true` | 是否启动退款 Outbox 后台轮询；测试可关闭后手动触发处理 |
| `REFUND_OUTBOX_MAX_RETRIES` / `REFUND_OUTBOX_RETRY_BACKOFF` | `5` / `30s` | 退款执行失败重试上限与退避基数 |
| `AI_INPUT_COST_PER_MILLION` / `AI_OUTPUT_COST_PER_MILLION` | `0` | 全局默认单价；`app.ai.model-prices.<model>.*` 可按模型覆盖并回退全局值 |
| `EVALUATION_DATASET` | `classpath:evaluation/cases.jsonl` | 评估数据集资源路径；数据集可自由扩充，验收测试按文件动态校验规模 |
| `EVALUATION_LLM_JUDGE` | `false` | 开启 AI 时是否启用 LLM-as-judge；`ai-evaluation` profile 默认 `true` |

## 6. 安全边界

- Spring Security 无状态过滤链：外部 API 使用 `X-API-Key` / `Authorization: Bearer`，服务间调用使用 `X-Service-Key`；未认证 401 / 无权限 403 均返回统一 `ApiResponse`。
- 角色授权：`CUSTOMER` / `AGENT` / `ADMIN` / `SERVICE`；审批决策仅 `ADMIN`，重建索引与评估允许 `ADMIN` / `SERVICE`。
- `CUSTOMER` 凭证绑定 `customerNo`，对话、会话记录、订单查询、自有工单与审批查询均校验归属，越权返回 403；客户侧列表忽略客户端传入的 `customerNo` 参数；工单统计与写操作仅限员工角色。
- 所有订单查询校验 `customerNo`，越权查询统一返回“订单不存在”。
- 退款只能生成草稿，审批通过后进入 Outbox 由服务端异步执行（当前默认 Mock 网关），执行成功后才推进订单与工单终态。
- `AgentResponse` 携带服务端确认的 `GuardrailFacts`（退款草稿号、审批单号、金额、`refundExecuted=false` 等）；Reviewer 基于事实对**所有意图**输出拦截“已退款/退款成功/款项已原路退回/已经帮您退了/已到账”等完成态断言，同时放行“退款成功后一般 1-3 个工作日到账”等条件/政策说明。
- 知识回答若声称“暂无相关说明/未找到资料”会清空 `citations` 并提示转人工；正文中的 `[n]` 引用编号超出检索结果范围会被剔除并记为违规。
- 日志通过 `traceId` 串联，但不会记录 API Key、服务密钥或完整模型请求（可通过 `app.ai.log-requests` 临时开启）。

## 7. 后续演进

- 将 `ParallelAgentDispatcher` 的分发替换为 LangChain4j `SupervisorAgent` / `sequence` 编排。
- 审批执行改为事件驱动（Outbox + MQ），支持重试与幂等。
- Tool 层接入真实订单/支付服务，并通过 AiServices 自动生成工具调用。
- 补齐独立前端聊天界面与可观测性体系。
