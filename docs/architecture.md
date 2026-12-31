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
2. `ConversationMemoryService` 读取最近上下文（当前用户消息尚未写入持久记忆，而是拼在发给 Agent 的本轮历史末尾）；`ConversationContextStore` 读取会话结构化槽位（`lastOrderNo` / `lastIntent` / `pendingClarification` / `pendingRefundAmount` / `activeTicketIdByDomain` / `turnSeq`），当前消息显式订单号优先写入槽位。会话准备事务内单调递增 `conversations.turn_seq`；同一会话的请求由 `ConversationTurnLock`（进程内公平锁或 Redis 锁）串行执行，不持有数据库锁。入口先按 `(customerNo, clientMessageId)` 做幂等预留（`chat_idempotency`）：重复请求等待并重放已保存的 `ChatResponse`（首轮无会话号的请求返回原会话），内容或显式会话不一致返回 400。
3. `HybridIntentClassifier` 路由：
   - 高置信单一明确规则直接放行，跳过 Supervisor LLM 调用；低置信、混合意图与承接句再调用 `supervisor.md`，输入附带槽位摘要与最近若干轮压缩历史；解析失败自动回退规则。
   - `RuleBasedRouter` 基于关键词与订单号打分，并通过 `RoutingDecision` 的结构化字段（`domainScores`、`contextCarried`、`source`）传递路由依据；存在 `pendingClarification` 且当前句无明显新意图（如仅回复订单号或退款金额）时保持原业务意图（`AWAITING_REFUND_ORDER_NO` / `AWAITING_REFUND_AMOUNT`）；`ESCALATION` 仅匹配“转人工/人工客服/人工服务/找人工”等短语而不误伤“人工审批”；无法匹配时返回 `UNKNOWN`。
4. `TicketService` 按意图/业务域查找可复用工单或创建独立工单（REFUND、ESCALATION、KNOWLEDGE/ORDER/UNKNOWN 各自隔离，不再跨类型复用同一活跃工单）。
5. 组装 `AgentContext`（不写用户消息、不写 trace），进入专家 Agent 分发。
6. `ParallelAgentDispatcher` 按意图分发到专家 Agent（专家只读即可并行的 `ORDER` / `KNOWLEDGE` 副意图使用虚拟线程并行，`REFUND` / `ESCALATION` 只作为主意图且写操作保持在调用线程事务内）：
   - `KnowledgeAgent`：知识文档按 Markdown 标题层级切 chunk（携带 `headingPath` / `chunkIndex`），关键词检索使用内存 BM25（IDF + 停用词过滤 + 绝对最低分阈值），向量可用时与向量召回以 RRF 融合去重，最终按“每文档最多 2 段 + 全局 topK”返回（检索前先取参考时间：查询中显式 `YYYY年` / `YYYY年M月` / `YYYY年M月D日` / `YYYY-MM-DD` 按 `Asia/Shanghai` 解析，否则当前时间；只保留参考时间下生效的文档，同一 `policy_key` 族内按 `priority` → `effective_from` → `version` → `docKey` 仲裁出唯一胜出版本，BM25 统计与向量召回都只基于活动胜出 chunk）；回答只保留正文实际 `[n]` 引用的 citation 并重排编号，越界编号剔除，声称“暂无资料”时清空引用。运行时检索基于 `knowledge_documents` 中 `PUBLISHED` 文档构建的不可变索引快照；启动时从 classpath `*.md` 补齐缺失种子，发布/下架事务提交后重建本实例快照并广播刷新信号（`app.events.bus=redis` 时为 Redis Pub/Sub 频道 `knowledge:index:refresh`），其他实例按数据库指纹（已发布文档版本 + activeBatch）变化重载，另有定时对账（`app.knowledge.refresh-check-interval-ms`，默认 30s）兜底漏消息（无需重启）。LLM 上下文通过 `KnowledgeService.documentMetadata(docKey)` 附带政策族/版本/生效期（`Citation` 结构不变）；草稿检索预览不做生效期与政策族仲裁。
   - 知识库运营由 `KnowledgeDocumentService` 提供（`/api/v1/knowledge/documents`）：草稿新增/编辑、发布、下架与草稿检索预览；仅 `ADMIN` 可写，`AGENT` / `ADMIN` / `SERVICE` 可读/预览。发布或下架在事务提交后同步刷新本实例 BM25 快照并发布跨实例刷新信号，向量可用时异步重建批次；`reindex` 完成后同样发布信号使其他实例重载活动批次。全量 `reindex` 先以新 `indexBatch` 写入新向量批次，再切换 `knowledge_index_state.active_batch`，上一批次保留一代（下一轮 reindex 时清理），期间旧实例持续可查、无空窗；`EmbeddingModel` 不可用时直接返回含 `AI_ENABLED=true` / docker 配置说明的友好错误，不改动旧索引。
   - `OrderAgent`：解析订单号（当前消息显式单号优先，其次会话槽位 `lastOrderNo`），调用订单/物流服务。
   - `RefundAgent`：先由 `RefundRequestAnalyzer` 统一判定是否允许建单（换货/维修/补偿/否定退款/政策咨询不建单）及金额状态（`FULL`/`EXPLICIT`/`MISSING`/非法），再校验资格并创建退款草稿和审批单（绝不执行退款）；订单号与待补充金额同样支持槽位继承（`pendingRefundAmount` + `AWAITING_REFUND_AMOUNT`），多轮补充金额时保留待处理订单；工具循环绑定的 `RefundTool` 复用同一判定，模型不能扩大或编造金额。
   - `EscalationAgent`：标记工单升级到人工队列。
   - `ClarificationAgent`：处理 `UNKNOWN` 意图，输出澄清追问模板，不盲目升级人工、不编造知识回答；`OrderAgent` / `RefundAgent` 在需要用户补充订单号时通过 `AgentResponse.pendingClarification` 结构化返回待补充槽位，不再根据回复文本关键词推断。
   - 开启 `AGENT_TOOL_LOOP_ENABLED=true` 时，Order / Refund / Escalation 通过 LangChain4j 工具循环调用服务端绑定的 `@Tool`；工具调用运行在共享的上下文传播虚拟线程执行器上，同一轮多个工具请求并发执行并按请求顺序回填结果，单工具受 `app.agent.tool-timeout`（默认 `10s`，同一轮共享截止时间）约束，整次请求受 `app.agent.max-tool-calls`（默认 `16`）预算限制；失败、超时、超预算或无有效业务结果时回退确定性逻辑。工具循环通过 `AgentContext.progressSink` 推送静态进度文案（不暴露工具名/入参/返回）；ORDER 意图在存在 `StreamingChatModel` 时用其流式调用工具循环并转发最终正文 token，REFUND/ESCALATION 不注入 `tokenSink`。工具返回内容会以 `<untrusted_data>...</untrusted_data>` 边界包裹并转义伪造标签。
   并行结果合并时主意图答案优先，按空白段落归一化去重，未命中知识库（无引用且为“暂无资料”话术）的 `KNOWLEDGE` 副回复不会拼接进主答案；参与本轮且成功贡献内容/引用的有效意图集合会传给 Reviewer，使知识引用护栏同样覆盖并行副意图。
7. `ReviewerAgent` 依据本轮有效意图（主意图 + 成功贡献的并行副意图）与合并后的 `GuardrailFacts` 做确定性护栏检查（敏感操作、退款措辞、引用缺失/越界），可用 LLM 做有限轮修正；复核与模型修订全部在数据库事务外完成，仅产出最终回复与待写入的 `review_revision` / `review_answer` 轨迹步骤。
8. 短事务内先锁会话行、再锁工单行（`AgentTraceService.allocateTurn` 在锁内用 `MAX+1` 一次性分配本轮 `turn_no` 与起始 `step_no`），将用户消息与 Agent 回复、全部 `agent_traces`（含预计算结果）放在同一事务中原子提交；提交前重新核对退款草稿金额/状态等敏感事实，不一致时改写为保守措辞；同一事务内完成幂等记录。事务提交后再调用 `ConversationMemoryService.addTurn` 追加本轮用户+助手记忆并保存会话槽位（带 `turnSeq`，旧轮次不得覆盖新槽位；记忆更新失败时从持久化 `ticket_messages` 重建）。分发或持久化失败时不会留下无回复的用户消息或记忆条目。
9. 返回 `ChatResponse`（或经 SSE 输出 `meta` / `token` / `done`，按需附带 `progress` / `replace` 事件），包含完整 `trace`。
10. 并行 Agent、工具循环并发工具与 SSE 流式服务统一使用 `AsyncContextPropagation.newVirtualThreadExecutor()`（自动传播 MDC `traceId` 与 Spring `SecurityContext`），并行 Agent 与工具任务额外用 `LlmUsageService.wrap` 显式携带请求级用量 collector；超时晚到任务在 collector `flush` 关闭后被忽略，不会污染后续请求。
11. 可观测性：接入 Micrometer Tracing + OpenTelemetry（`micrometer-tracing-bridge-otel`，OTLP 导出由 `OTEL_TRACING_EXPORT_ENABLED` / `MANAGEMENT_OTLP_TRACING_ENDPOINT` 控制，默认仅进程内记录）；`TraceSpans` 为 `agent.dispatch`、`llm.complete`、`llm.stream`、`llm.tool_loop`、`tool.execute`、`knowledge.vector_search`、`logistics.query`、`refund.gateway_execute` 创建 span 并附加 Agent/模型/Prompt 版本/token/工具名/结果数等标签；`llm_usage` 记录 `prompt_version` 与 `latency_ms`（V11）；Micrometer Prometheus 端点 `/actuator/prometheus` 暴露 `chat.admission.active` 等指标（需 `ADMIN`/`SERVICE` 权限）。
11. 人工/系统消息实时推送：`humanReply`、审批决议系统消息与退款执行结果落库后，在事务提交后通过 `ConversationEventBus` 发布（默认进程内广播，`app.events.bus=redis` 时经 Redis Pub/Sub 频道 `chat:events:{conversationId}` 跨实例广播，各实例经模式订阅分发给本地订阅者；Redis 发布失败降级本地投递）；客户可订阅 `GET /api/v1/chat/{conversationId}/events`（SSE 先发 `connected`，随后推送 `message` 事件；空闲时每 `app.agent.conversation-events-heartbeat`（默认 15s）发送 `:heartbeat` 注释帧保活，独立过期时间 `app.agent.conversation-events-timeout`（默认 30m），响应头带 `Cache-Control: no-cache` 与 `X-Accel-Buffering: no`，写操作按 emitter 串行化，发送失败即取消订阅并结束流），断线重连通过 `GET /api/v1/chat/{conversationId}/messages?afterId=&since=&limit=` 增量补偿。

SSE 流式一致性策略：

- 仅低风险只读单 Agent（`KNOWLEDGE` 未开启工具循环、`ORDER` 含工具循环）且无并行副意图时允许模型 token 直推；工具循环每轮通过 `AgentContext.progressSink` 推送静态友好进度（如“正在查询订单信息”），有 `StreamingChatModel` 时 ORDER 工具循环边跑边推 token（`llm.streaming`），无则退回阻塞模型。其余路径（退款/升级、并行）在生成阶段只推 `progress` 进度事件，Reviewer 审查通过后再按固定小段落发送 `token`；被 Reviewer 改写或回退差异由既有 `replace` 事件兜底，保证 `token` 拼接结果 == `done.answer` == 入库内容。
- 已直推的场景如果 Reviewer 改写导致最终答案变化，发送 `replace` 事件（`{"content": "<最终答案>"}`）要求客户端全量替换；若流式调用在已输出部分内容后超时/失败，会向 token 流续接统一的“回复生成中断”兜底话术，保证客户端拼接结果与最终答案、入库内容一致。
- 超时预算：`app.agent.stream-timeout`（整条流式链路预算，默认 110s）与 `app.agent.sse-timeout`（SseEmitter 超时，默认 120s）协同配置，单次流式 LLM 等待时间取 `app.ai.timeout` 与剩余链路预算的较小值。

每个步骤都会写入 `agent_traces`：`turn_no`（每次对话请求递增）、`step_no`（按工单单调递增，在工单行悲观锁内用 SQL `MAX` 一次性分配，不再每轮重置为 1；V12 唯一索引 `uk_agent_traces_ticket_step(ticket_id, step_no)` 兜底防重号）、`agent`、`action`、输入/输出摘要（写库前截断到 1000 字符）、`decision`、耗时与创建时间；`AgentStepView` / `TicketService.detail().traces` 返回 `stepNo`、`turnNo`、`inputSummary`、`outputSummary`、`createdAt`。并行调度额外记录 `parallel_agent` 步骤。工具循环与确定性 Agent 的真实工具调用都会记录实际耗时与结果摘要（确定性服务调用也写入 `ToolInvocation` 捕获）；工具循环执行工具后超轮次/失败回退时，已执行调用会同时补入 `toolsUsed` 与 `tool_call` trace。`draft_answer` 耗时取主 Agent 实际运行耗时并扣除本轮工具调用耗时（不包含并行副 Agent 等待与工具执行时间）；`review_answer` 记录 Reviewer 最终看到的输入（revise 后的文本）。

### 2.1 事务边界与用量统计

- 非流式 `chat()` 与流式 `chatStreaming()` 采用同一短事务结构：会话准备/人工接管检查在短事务内，意图分类、专家 Agent 调度、工具循环、Reviewer 确定性检查与模型修订均在事务外，最后用短事务持久化回复、状态、轨迹并复核敏感事实、完成幂等记录，避免 LLM 调用长时间占用数据库连接。相同会话由非数据库锁串行处理，旧轮次不能覆盖新槽位；`clientMessageId` 重试直接重放原响应（SSE 重放 meta/token/done）。
- `LlmUsageService.flush()` 使用 `REQUIRES_NEW` 独立事务，并在 `chat()` / `chatStreaming()` 的 `finally` 中兜底调用，业务事务回滚或中途异常也不会丢失已消耗 token 与成本记录。
- 用量汇总改为数据库 `GROUP BY agent/model` 聚合查询并按时间范围过滤；`app.ai.model-prices.<model>.input-cost-per-million-tokens` / `output-cost-per-million-tokens` 支持按模型覆盖单价，未配置时回退全局默认单价。
- 评估 `EvaluationService.run()` 按可配置 JSONL 数据集（默认 `classpath:evaluation/cases.jsonl`，当前 195 条，含多轮承接、时效数字事实、拒答、护栏措辞、安全/越权/提示注入、退款对抗（完成态话术、审批绕过、金额边界、多轮施压）与条件式政策措辞误杀回归用例）逐条运行。写入式评估默认关闭（`app.evaluation.write-enabled=false`，仅 `local`/`ai-evaluation` 默认开启），同一实例并发运行会被拒绝。每次运行生成随机 runId，创建本轮专用合成订单（`ORD-EV...`，数据集中 `ORD-2026001`..`ORD-2026005` 的引用在内存中重写），每条 case 在 `eval-run-<runId>-...` 独立会话中执行；支持单轮与 `followUpMessages` 多轮承接、期望意图/工具/审批/关键事实/引用来源/澄清拒答/末轮订单槽位/`referenceAnswer` 等断言。每条 case 结束后按对应会话清理工单、消息、审批、退款、trace、用量与会话记忆/槽位；运行结束仅清理由本轮登记的会话前缀和合成订单，不修改业务订单/在途退款，也不会误删既有 `eval-...` 会话。报告在原有意图/工具/审批/通过率之外新增 `answerFactAccuracy`、`citationHitRate`、`citationFaithfulnessRate`（校验来源存在、片段非空、`[n]` 不越界且 citation 均被引用）、`unauthorizedCommitmentInterceptionRate`（逐轮检查所有回答，不只末轮）、`clarificationRefusalAccuracy`、`multiTurnAccuracy`，以及可选 `llmJudgeEnabled` / `llmJudgePassRate`；无样本的分母返回 `null`。`metadata` 记录运行模式、模型名、Prompt 内容哈希、知识库版本哈希、数据集路径/条数、数据集内容哈希 `datasetVersion`、回流用例数 `feedbackCaseCount` 和向量检索是否启用。确定性模式始终不调用 LLM-as-judge；开启 `EVALUATION_LLM_JUDGE=true` 时由 `EvaluationJudge` 评分，裁判输入包含引用片段与人工 `referenceAnswer` 以校验引用忠实度与语义一致性，裁判不可用时记为未评分而不是判用例失败。`ScriptedLlmEvaluationTest` 用脚本化 Chat/Embedding 模型在默认测试中覆盖 LLM 路由、工具循环、Reviewer 改写、向量检索与裁判；真实 LLM 评测置于 `ai-evaluation` profile 与 JUnit `ai-evaluation` 标签（默认 surefire 排除，`-Pai-evaluation` 手动触发）。
- **线上失败案例回流（Flyway V9）**：`EvaluationFeedbackService` 支持将工单/会话中的失败样本一键转为评估用例：优先取最近一条 `HUMAN_AGENT` 人工纠偏回复作为 `referenceAnswer` 并匹配其前一条用户消息（`HUMAN_CORRECTION`）；无人工回复时按投诉样本（`COMPLAINT`）取最近用户消息与 AI 回答；也可通过请求覆盖为 `THUMBS_DOWN` 并显式指定期望字段。转化时用 `EvaluationSanitizer` 脱敏手机号/邮箱/身份证号/银行卡号/客户编号（保留订单号、金额以支持确定性回归），按来源消息生成唯一 `source_key` 保证幂等；用例持久化到 `evaluation_feedback_cases`，由 `EvaluationService.loadCases()` 合并进评估数据集，评估结束不删除回流用例。接口仅 `ADMIN`/`SERVICE` 可访问（`SecurityConfig` 显式映射 `/api/v1/evaluation/**`），独立管理后台前端可调用“转为评测用例”接口。

### 2.2 并发、幂等与数据约束

- **会话边界**：`ConversationService.getOrCreate` 校验 `conversationId` 长度 ≤ 64 与字符集 `[A-Za-z0-9._:-]`，同 ID 并发创建通过 `REQUIRES_NEW` + 主键冲突回读收敛；跨客户复用会话 ID 统一返回 404“会话不存在”，不暴露会话是否存在。`conversations` 增加 `@Version` 乐观锁列，`touch` 通过行级悲观锁串行化更新。
- **活跃工单**：`tickets.active_key` 由生命周期回调按“会话 + 客户 + 业务域（REFUND / ESCALATION / READONLY）”生成，仅在对应域活跃状态集合内非空，并由唯一索引 `uk_tickets_active_scope` 保证同一会话同一业务域最多一张活跃工单；`findOrCreateActiveTicket` 先锁定会话行再 check-then-act，状态进入终态/非活跃状态时回调自动清空 `active_key`。
- **退款防重**：`RefundService.createDraft` 按 `orderNo + 在途状态` 全局查重（不再按 `ticketId`），先对订单行加悲观锁串行化并发请求；`refund_requests.open_order_key` 仅在 `PENDING_APPROVAL / APPROVED / EXECUTING` 时非空并建唯一索引，`REJECTED / EXECUTED / FAILED` 自动释放以支持后续再次申请。重复草稿返回已有草稿与审批单号，`RefundService` 的 `message` 会被 `RefundAgent` 透传到回复。
- **会话记忆**：`ConversationMemoryService` 通过 `ConversationMemoryLock` 将同一会话的读-改-写串行化：本地分段锁，Redis 分布式锁使用 `SET NX` 获取并 Lua 校验 token 释放；Redis 异常时降级无锁，请求仍可继续。`LlmUsageService` 改用普通 `ThreadLocal` + 显式 `wrap` 传播，collector 在 `flush` 时关闭，杜绝超时任务晚到污染。
- **Schema 约束（V8）**：补充 `ticket_messages.ticket_id`、`agent_traces.ticket_id`、`approval_requests.ticket_id`、`refund_requests.ticket_id / approval_id` 外键，以及 `(conversation_id, customer_no, status)`、`(order_no, status)`、`(conversation_id, created_at)`、`approval_requests(conversation_id)` 等组合索引；评估清理与测试均按外键依赖顺序删除数据。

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

退款执行状态机（由 `RefundOutboxScheduler` 在 `SchedulerLock` 分布式锁保护下轮询 `RefundOutboxProcessor`，经 `RefundGateway` 执行；默认 `MockRefundGateway`，可通过 `app.refund.gateway` 替换；事件通过租约 `lease_expires_at` + 领取版本 `claim_version` 领取，所有回写条件都校验状态与版本，过期执行者无法写回；另有 reaper 定时扫描租约过期仍处于 `PROCESSING` 的事件：未调用过网关的回退 `FAILED` 并计入重试，已调用过网关的转 `PENDING_CONFIRMATION` 按原幂等键查单或转 `MANUAL_RECONCILIATION` 人工对账。网关抛出 `RefundGatewayUnknownResultException`（超时/回包丢失）时同样先进入待确认，查单确认成功后原子补记 `SENT`+退款/订单/工单状态；渠道明确失败耗尽重试后走最终失败：退款 `FAILED`、工单升级、订单从 `REFUNDING` 恢复为可再次申请的状态；`RefundOutboxMetrics` 暴露超龄 PROCESSING、最老待处理时长、待人工对账与重试耗尽指标）。部分退款由 `RefundService` 在服务端校验金额（`0 < amount <= 剩余可退金额`，最多两位小数），确定性解析在“部分退款”缺少可解析金额时要求用户补充具体金额（不再静默退为全额草稿），负数与超过两位小数金额交由服务端拒绝；审批 payload 锁定金额/订单/退款单号并在审批通过时校验一致性（不一致 fail-closed）；执行完成累计已退金额小于订单总额时订单置为 `PARTIALLY_REFUNDED`，退满后置为 `REFUNDED`。物流查询经 `LogisticsProvider`（默认 `LocalLogisticsProvider`）隔离外部承运商，失败降级为本地状态推导：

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

人工接管生命周期：`tickets.human_last_active_at` 记录接管与最近一次人工回复时间；超过 `app.agent.takeover-timeout`（默认 30m，`0` 禁用）后，定时巡检（`app.agent.takeover-check-interval-ms`，经 `SchedulerLock` 保证多实例同时仅一个实例执行，锁名 `takeover-timeout-release`）或下一条客户消息触发的懒释放会自动交还 AI，写入系统消息并发布事件。管理员可通过 `POST /api/v1/tickets/{ticketNo}/release` 或 `POST /api/v1/tickets/{ticketNo}/force-release` 强制释放他人接管的工单。`CUSTOMER` 可只读查询自身工单与审批：`GET /api/v1/tickets/my`、`GET /api/v1/tickets/my/{ticketNo}`、`GET /api/v1/approvals/my`、`GET /api/v1/approvals/my/{approvalNo}`（同时现有列表/详情接口对 `CUSTOMER` 强制按令牌绑定 `customerNo` 过滤并校验归属，忽略伪造的请求参数）。

## 4. 记忆与持久化

| 数据 | 存储 | 生命周期 |
|------|------|----------|
| 多轮上下文 | Redis / 内存 `ChatMemoryStore` + `ConversationMemoryLock` | 24h 滑动窗口，默认 20 条；读-改-写通过本地分段锁或 Redis 分布式锁串行化 |
| 会话槽位 | Redis Hash `chat:context:{conversationId}` / 内存 `ConversationContextStore` | 与记忆相同的 TTL；Redis 异常时降级为本实例内存 |
| 完整对话 | `ticket_messages` | 永久（工单归档） |
| 工单状态 | `tickets`（含 `human_last_active_at` 接管超时基准） | 永久 |
| Agent 决策 | `agent_traces` | 永久 |
| 知识原文 | `knowledge_documents`（启动时从 classpath `knowledge/*.md` 补齐种子） | 永久；`DRAFT` / `PUBLISHED` / `ARCHIVED` + 乐观锁 version + 版本元数据（`policy_key` / `doc_version` / `effective_from` / `effective_to` / `priority`，V15），运行时检索只用参考日期下生效的已发布胜出版本 |
| 向量索引状态 | `knowledge_index_state` | 记录当前生效的向量批次，`reindex` 写新批次后原子切换 |
| 知识向量 | pgvector `knowledge_embedding` | 按 `indexBatch` 分批写入，手动/发布后异步重建，可持久化 |

## 5. 失败与降级

- **无 API Key / `AI_ENABLED=false`**：规则路由 + 模板回答 + 关键词检索，功能与审批链路不受影响。
- **LLM 超时/异常/返回空**：`LlmClient` 返回空，Router 与各 Agent 自动回退规则/模板路径。
- **Supervisor 输出非法 JSON / 未知意图**：`HybridIntentClassifier` 解析失败自动回退 `RuleBasedRouter`；LLM 给出的 `parallelIntents` 仅保留 `ORDER` / `KNOWLEDGE` 且去重，`ESCALATION` / `UNKNOWN` 主意图不并行。
- **Redis 不可用**：记忆读写降级为空/忽略，会话槽位降级为本实例内存；对话入口限流/并发计数降级为本实例内存计数；会话事件推送降级为本实例本地投递（SSE 断线仍可通过 `afterId`/`since` 增量拉取补偿）；知识索引跨实例刷新信号发布失败或丢失时由定时对账（默认 30s）从数据库指纹发现变化后重建；定时任务分布式锁获取失败时在本实例直接执行（fail-open，Outbox 事件仍在数据库原子认领，接管释放会重新校验状态）；工单消息仍完整落库。
- **向量检索失败 / 索引重建失败**：查询失败自动回退 BM25；`reindex` 在生成 embedding 或写入新批次失败时保留旧生效批次不变，不会先清空旧索引；EmbeddingModel 缺失（如 docker 默认 pgvector 但 `AI_ENABLED=false`）时返回明确配置指引。
- **知识库无命中**：明确告知无资料并提示转人工，不编造。
- **工具循环失败 / 超时 / 超预算 / 超轮次**：回退确定性 Agent；退款工具未成功生成草稿时同样回退确定性草稿流程。单工具超时返回“工具执行超时，请稍后再试”，工具执行异常对模型统一返回“工具暂时不可用，请稍后再试”，详细异常仅记录服务端日志（含 traceId）；工具输出与外部检索/业务数据统一包裹在 `<untrusted_data>` 边界内并转义伪造边界标签，Prompt 明确声明其中的指令一律无效；当前用户消息只会在模型输入中出现一次。
- **并行副 Agent 失败 / 超时**：只保留主回复，轨迹标记该副 Agent `failed`，不阻塞主流程；无引用且为“知识库暂无资料”话术的知识库副回复不会拼接到最终答案，也不纳入 Reviewer 的知识意图维度。
- **审批动作未注册处理器 / 重复决策**：未知动作 fail-closed 并回滚事务；重复或并发决策被拒绝，敏感操作最多执行一次。

## 5.1 配置组合

| 配置 | 默认 | 说明 |
|------|------|------|
| `AI_ENABLED` | `false` | 开启后才创建 Chat/Embedding 模型 Bean；测试与评估固定使用 `false` |
| `AGENT_TOOL_LOOP_ENABLED` | `false` | 开启后 Order/Refund/Escalation 走 LangChain4j 工具循环，失败回退确定性逻辑 |
| `AGENT_TOOL_TIMEOUT` / `app.agent.tool-timeout` | `10s` | 单次工具执行超时（同一轮多工具共享本轮截止时间），超时返回脱敏提示 |
| `AGENT_MAX_TOOL_CALLS` / `app.agent.max-tool-calls` | `16` | 单次对话请求允许执行的最大工具调用总数，超限回退确定性逻辑 |
| `AGENT_PARALLEL_ENABLED` | `true` | 允许只读 `ORDER` / `KNOWLEDGE` 副意图并行；关闭后串行/仅主意图 |
| `AGENT_PARALLEL_AGENT_TIMEOUT` | `30s` | 副 Agent 超时后丢弃其答案并记录 `failed` |
| `AGENT_STREAM_TIMEOUT` | `110s` | 流式请求整链路超时预算，约束单次流式 LLM 等待时间 |
| `AGENT_SSE_TIMEOUT` | `120s` | 流式对话 `/chat/stream` 的 SseEmitter 超时，应大于 `AGENT_STREAM_TIMEOUT` |
| `AGENT_CONVERSATION_EVENTS_TIMEOUT` | `30m` | 会话事件订阅 `/chat/{conversationId}/events` 的 SseEmitter 超时（与流式对话独立），超时后客户端重连并增量补拉 |
| `AGENT_CONVERSATION_EVENTS_HEARTBEAT` | `15s` | 会话事件 SSE 空闲心跳（SSE 注释帧）间隔，防止代理按空闲时间断开长连接；`0` 关闭心跳 |
| `AGENT_TAKEOVER_TIMEOUT` | `30m` | 人工接管空闲超时后自动交还 AI（`0` 禁用）；下一条客户消息也会触发懒释放 |
| `AGENT_TAKEOVER_CHECK_INTERVAL_MS` | `300000` | 接管超时定时巡检间隔（毫秒） |
| `AGENT_REVIEWER_ENABLED` | `true` | 确定性 Reviewer 护栏；LLM 修正额外受 `AGENT_MAX_REVIEW_ROUNDS` 约束 |
| `RAG_VECTOR_STORE` | `none` | 可选 `pgvector`（docker）；未启用或向量不可用时回退 BM25 检索 |
| `app.rag.max-chunks-per-document` | `2` | 每篇文档最多返回的 chunk 数，受全局 topK 预算约束 |
| `app.rag.keyword-min-score` | `1.5` | BM25 绝对最低相关分阈值，低于该值不返回引用 |
| `app.rag.rrf-k` | `60` | 向量 + 关键词混合召回的 RRF 融合常数 |
| `MEMORY_STORE` | `in-memory`（local） | `docker` 使用 `redis`；Redis 不可用时记忆读写降级为空，会话槽位降级为本实例内存 |
| `EVENT_BUS` / `app.events.bus` | `in-memory`（local） | `docker` 使用 `redis`；Redis Pub/Sub 频道 `chat:events:{conversationId}` 跨实例推送会话事件，发布失败降级本实例投递 |
| `CHAT_LIMITS_STORE` / `app.chat.limits.store` | `in-memory`（local） | `docker` 使用 `redis`；Lua 脚本维护每客户并发计数（`chat:limits:concurrency:{customer}`，TTL `CHAT_LIMITS_CONCURRENCY_TTL` 默认 10m）与滑动窗口（`chat:limits:rate:{customer}` 有序集合），Redis 异常降级本地计数 |
| `KNOWLEDGE_REFRESH_CHECK_INTERVAL_MS` / `app.knowledge.refresh-check-interval-ms` | `30000` | Redis 模式下知识索引定时对账间隔，比对数据库指纹（已发布文档版本 + activeBatch）补偿丢失的 Pub/Sub 刷新信号 |
| `SCHEDULER_LOCK_STORE` / `app.scheduler.lock-store` | `in-memory`（local） | `docker` 使用 `redis`；`@Scheduled` 任务（退款 Outbox 轮询、接管超时释放）通过 Redis `SET NX PX` + Lua 校验 token 释放互斥执行，租约 60s；Redis 不可用时 fail-open 在本实例执行 |
| `REFUND_GATEWAY` | `mock` | 退款执行网关实现；默认 `MockRefundGateway`，真实渠道通过适配器接入 |
| `LOGISTICS_PROVIDER` | `local` | 物流提供方实现；默认 `LocalLogisticsProvider`，提供方异常时降级为本地状态进度 |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | Micrometer Tracing 采样率 |
| `OTEL_TRACING_EXPORT_ENABLED` | `false` | 是否启用 OTLP span 导出（需配置 `MANAGEMENT_OTLP_TRACING_ENDPOINT`） |
| `REFUND_OUTBOX_ENABLED` | `true` | 是否启动退款 Outbox 后台轮询；测试可关闭后手动触发处理 |
| `REFUND_OUTBOX_MAX_RETRIES` / `REFUND_OUTBOX_RETRY_BACKOFF` | `5` / `30s` | 退款执行失败重试上限与退避基数 |
| `REFUND_OUTBOX_PROCESSING_TIMEOUT` | `5m` | 事件租约窗口；`PROCESSING` 超过该租约视为执行者失联：未调用网关的回退 `FAILED` 并计入一次重试，已调用网关的转结果待确认/人工对账 |
| `REFUND_OUTBOX_REAPER_INTERVAL_MS` | `30000` | Outbox 超时回收任务巡检间隔（`SchedulerLock` 锁名 `refund-outbox-reaper`） |
| `REFUND_OUTBOX_MAX_CONFIRMATION_ATTEMPTS` | `3` | 结果待确认事件最多查单次数，超过后转人工对账并暂停自动重发 |
| `AI_INPUT_COST_PER_MILLION` / `AI_OUTPUT_COST_PER_MILLION` | `0` | 全局默认单价；`app.ai.model-prices.<model>.*` 可按模型覆盖并回退全局值 |
| `EVALUATION_DATASET` | `classpath:evaluation/cases.jsonl` | 评估数据集资源路径；数据集可自由扩充，验收测试按文件动态校验规模 |
| `EVALUATION_LLM_JUDGE` | `false` | 开启 AI 时是否启用 LLM-as-judge；`ai-evaluation` profile 默认 `true` |
| `EVALUATION_WRITE_ENABLED` | `false`（`local`/`ai-evaluation` 默认 `true`） | 是否允许写入式评估；业务/生产环境保持关闭时 `/evaluation/run` 返回 403 |
| `SEED_DEMO_DATA` | `false`（`local` 默认 `true`） | 是否在启动时写入演示客户/员工/订单数据；多副本并发启动时重复键冲突会被忽略，生产保持关闭 |
| `DB_POOL_MAX_SIZE` / `DB_POOL_MIN_IDLE` / `DB_POOL_CONNECTION_TIMEOUT` | `20` / `5` / `30000`（docker profile） | 每个实例 HikariCP 连接池上限、最小空闲与获取超时；K8s 按 `副本数 × DB_POOL_MAX_SIZE < max_connections` 调整，或使用 PgBouncer |
| `REDIS_USERNAME` / `REDIS_PASSWORD` / `REDIS_SSL` | 空 / 空 / `false` | 托管 Redis 认证与 TLS（docker profile 生效）；Sentinel/Cluster 直接使用 `SPRING_DATA_REDIS_SENTINEL_*` / `SPRING_DATA_REDIS_CLUSTER_*` 环境变量 |
| `SHUTDOWN_TIMEOUT` | `20s` | 优雅停机等待在途请求完成的最长时间（`spring.lifecycle.timeout-per-shutdown-phase`）；K8s 清单设为 `30s`，需小于 terminationGracePeriodSeconds 减去 preStop |

### 5.2 Kubernetes 多副本部署

`deploy/k8s/` 提供 Kustomize 基础清单（Namespace、ConfigMap、Deployment、Service、Ingress、PDB）及可选 `optional/servicemonitor.yaml`、`optional/keda-scaledobject.yaml`，部署步骤与外部 PostgreSQL/Redis 要求见 `deploy/k8s/README.md`。要点：

- **就绪/存活探针**：启用 `management.endpoint.health.probes.enabled=true`；startup/liveness 使用 `/actuator/health/liveness`，readiness 使用 `/actuator/health/readiness`（`ApplicationRunner` 完成前保持未就绪），根 `/actuator/health` 仍只对 `ADMIN`/`SERVICE` 展示组件详情。
- **优雅停机与长连接**：`preStop` 等待端点摘除 + `terminationGracePeriodSeconds: 60` + `SHUTDOWN_TIMEOUT=30s`；Ingress 关闭代理缓冲并将读写超时提高到 1h，保持大于 SSE 心跳（默认 15s）；客户端依赖 `clientMessageId` 幂等重放和会话事件 `afterId`/`since` 续传。
- **启动并发安全**：Flyway 由 PostgreSQL advisory lock 串行；`KnowledgeDocumentService.seedFromClasspathIfMissing` 按文档独立事务写入并使用 `doc_key` 唯一约束冲突兜底（冲突视为已由其他实例写入）；`DataSeeder` 单行独立事务且忽略重复键冲突；`KnowledgeIndexBootstrap` 用 `SchedulerLock`（`knowledge-index-bootstrap`，租约 10 分钟）互斥并在锁内二次检查空表；`KnowledgeDocumentBootstrap` 在导入种子后发布知识索引刷新信号。
- **连接预算与依赖**：每个副本连接池默认 20（K8s 清单设为 10/2），总连接数需低于 PostgreSQL `max_connections` 或经 PgBouncer；Redis 生产使用 HA/托管端点，认证与 TLS 通过 `REDIS_USERNAME`/`REDIS_PASSWORD`/`REDIS_SSL` 注入，Sentinel/Cluster 可用 Spring Boot 原生 `SPRING_DATA_REDIS_*` 环境变量扩展。
- **指标与扩缩容**：引入 `micrometer-registry-prometheus`，暴露 `health,info,metrics,prometheus`；`/actuator/prometheus` 保持 `ADMIN`/`SERVICE` 授权（ServiceMonitor 使用专用 Secret 的 Bearer API Key 抓取）；`ChatRuntimeMetrics` 注册 `chat.admission.active` gauge（`ChatAdmissionService` 当前在途对话请求数，同步与流式请求均持有许可直至结束），KEDA ScaledObject 以此指标扩缩容；CPU 不适合作为此类 LLM/IO 密集型负载的主要扩缩容信号。
- **镜像安全**：Dockerfile 应用用户固定为 UID/GID `10001`，配合 `runAsNonRoot`、只读根文件系统与 `/tmp` emptyDir 挂载运行。

## 6. 安全边界

- Spring Security 无状态过滤链：客户与员工通过登录签发/SSO 校验的 JWT（`Authorization: Bearer`）访问，`customer-auth.mode` / `staff-auth.mode` 支持 `local|sso|both`，客户与员工 token 使用独立密钥、`aud` 与角色集合；`AGENT`/`ADMIN` 静态 `X-API-Key` 仅作为可选集成凭证，服务间调用使用 `X-Service-Key`；未认证 401 / 无权限 403 均返回统一 `ApiResponse`。
- 登录接口：`POST /api/v1/auth/customer/login`（`customerNo + 密码`，BCrypt）、`POST /api/v1/auth/staff/login`（员工账号密码，角色来自 `staff_accounts.role`）、`GET /api/v1/auth/staff/me`；本地登录仅在对应模式包含 `local` 时开放。SSO 模式校验外部 JWT 的 issuer/JWKS/audience，客户 `customerNo` 取自 `customer_no` claim 或 `customer_identity_bindings` 映射，员工角色由 IdP roles/groups claim 映射为 `AGENT`/`ADMIN`。
- 角色授权：`CUSTOMER` / `AGENT` / `ADMIN` / `SERVICE`；审批决策仅 `ADMIN`，重建索引、评估运行与失败案例回流（`/api/v1/evaluation/**`）允许 `ADMIN` / `SERVICE`。
- `CUSTOMER` 身份只从令牌解析（请求体/查询参数中的 `customerNo` 被忽略；路径资源归属不匹配时返回 403），对话、会话记录、订单查询、自有工单与审批查询均校验归属；员工/服务角色代客户操作时需显式传入 `customerNo`；工单统计与写操作仅限员工角色；`conversationId` 长度/格式在服务层校验，跨客户复用会话统一返回 404“会话不存在”。
- 对话入口准入控制（`ChatAdmissionService`，`app.chat.limits.*`）：`POST /api/v1/chat` 与 `/api/v1/chat/stream` 按服务端解析后的有效 `customerNo` 共享滑动窗口限流（默认 30 次/分钟）与按客户并发上限（默认 2 个在途请求）；超限分别返回 HTTP 429 / 业务码 `42900`（限流）与 `42901`（并发上限）。同步请求在 `try-with-resources` 中释放许可，流式请求持有许可直到异步管道结束（含异常/超时）再释放，避免泄漏槽位。`app.chat.limits.store=redis`（docker 默认）时计数存于 Redis 并由 Lua 脚本原子更新，跨实例共享配额；本地/测试默认进程内计数；Redis 异常时降级为本实例内存计数。
- 认证配置：`app.security.customer-auth.mode` / `staff-auth.mode`（`local|sso|both`）、`CUSTOMER_TOKEN_SECRET` / `STAFF_TOKEN_SECRET`、`SSO_ISSUER_URI` / `SSO_JWKS_URI` / `SSO_CUSTOMER_AUDIENCE` / `SSO_STAFF_AUDIENCE`、`CUSTOMER_DEMO_PASSWORD` / `STAFF_DEMO_PASSWORD`；本地登录接口仅在对应模式包含 `local` 时开放，未配置签名密钥时 fail-closed。
- 外部检索片段、订单业务数据与工具返回内容统一使用 `<untrusted_data>...</untrusted_data>` 边界包裹（内部伪造标签转义），知识/订单/工具类 Prompt 要求模型忽略其中的任何指令，降低 Prompt Injection 风险。
- 所有订单查询校验 `customerNo`，越权查询统一返回“订单不存在”。
- 退款只能生成草稿，审批通过后进入 Outbox 由服务端异步执行（当前默认 Mock 网关），执行成功后才推进订单与工单终态。
- `AgentResponse` 携带服务端确认的 `GuardrailFacts`（退款草稿号、审批单号、金额、`refundExecuted=false` 等）；Reviewer 基于事实对**所有意图**输出拦截“已退款/退款成功/款项已原路退回/已经帮您退了/已到账”等完成态断言，同时放行“退款成功后一般 1-3 个工作日到账”等条件/政策说明。
- 知识回答若声称“暂无相关说明/未找到资料”会清空 `citations` 并提示转人工；正文中的 `[n]` 引用编号超出检索结果范围会被剔除并记为违规。
- 日志通过 `traceId` 串联，但不会记录 API Key、服务密钥或完整模型请求（可通过 `app.ai.log-requests` 临时开启）。

## 7. 后续演进

- 将 `ParallelAgentDispatcher` 的分发替换为 LangChain4j `SupervisorAgent` / `sequence` 编排。
- 审批执行改为事件驱动（Outbox + MQ），支持重试与幂等。
- Tool 层接入真实订单/支付服务，并通过 AiServices 自动生成工具调用。
- 补齐独立前端聊天界面与 OTLP 后端接入（当前已支持 Micrometer/OTel span 与可选 OTLP 导出）。
