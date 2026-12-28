# 现状问题诊断与优化迭代计划

> - 评审日期：2026-12-25
> - 最近更新：2026-12-28
> - 基线版本：`709dffa`（`feat: 加固审批幂等与工单状态机并补充Agent契约测试`）
> - 当前实现分支：已合并入 `csa-patch2`（合并提交 `9c28bdd`，实现分支 `claude/elastic-elion-846864` 最新提交 `c644cbb`，尚未合并回 `csa-patch1` / `main`）
> - 状态：第一阶段 1.1–1.5、第二阶段 2.1–2.3 已完成并有测试覆盖，第三阶段 3.1 已完成（指标扩展、35 条数据集、LLM-as-judge、线上失败案例回流，已合并入 `csa-patch2`；CI/定时 LLM 评测受任务 1.0 阻塞）；3.2 已完成（P2-3 随 `c644cbb` 合并入 `csa-patch2`，OTel 追踪、`llm_usage` 版本/耗时字段、物流提供方抽象与部分退款于本次补齐）；任务 1.0 构建基线（Maven Wrapper/Enforcer/CI）尚未完成
> - 关联文档：`architecture.md`、`week2-4-execution-plan.md`、`tool-loop-integration-plan.md`

### 实施进度速览（2026-12-28）

| 任务 | 状态 | 实现提交 | 主要交付 |
|---|---|---|---|
| 1.0 构建与测试基线 | 未完成（仅 README 声明 JDK 21+ 要求） | — | 缺 Maven Wrapper、maven-enforcer-plugin、CI workflow；`Dockerfile` 仍 `-DskipTests` |
| 1.1 工单粒度拆分与状态机交叉修复 | 已完成 | `fa04ebc` | 按意图隔离工单、写库前校验、审批死锁修复；并发唯一键 `tickets.active_key` 见 3.2 |
| 1.2 退款业务闭环 + Outbox | 已完成 | `8f353e6` | V4 迁移、`RefundGateway`/`MockRefundGateway`、Outbox 调度与重试、状态流转到 `refund=EXECUTED / order=REFUNDED` |
| 1.3 Reviewer 结构化事实护栏 | 已完成 | `daa75cc` | `GuardrailFacts`、退款完成态断言拦截、引用兜底与 `[n]` 越界校验 |
| 1.4 流式一致性改造 | 已完成 | `103857f` | 风险分级流式、`progress`/`replace` SSE 事件、超时预算统一 |
| 1.5 事务瘦身、用量统计与 Trace | 已完成 | `4c2184e`、`5792af9` | `TransactionTemplate` 短事务、`REQUIRES_NEW` 用量落库与 GROUP BY 统计、V5 `turn_no`、步骤摘要字段、工具耗时审计 |
| 2.1 会话槽位与多轮意图路由 | 已完成 | `9f28fa4` | `ConversationContextState`（Redis/内存）、规则路由修复、槽位+历史注入分类器、`UNKNOWN` 澄清 Agent |
| 2.2 RAG 检索与知识库运营 | 已完成（可选增强未做） | `d22e4d1`、`2171514` | 标题分块、BM25+RRF 混合检索与阈值、被引用 citation 绑定、V6 知识文档表与运营 API、原子重建索引 |
| 2.3 人工与审批通知实时触达 | 已完成 | `db27fc1` | SSE `/chat/{conversationId}/events`、`afterId` 增量拉取、接管超时释放、客户自助查询；当前事件总线为单机内存实现 |
| 3.1 分层评估体系 | 已完成（已合并入 `csa-patch2`；CI/定时 LLM 评测待 1.0） | `5f6164b`、`c644cbb`、`9c28bdd` | `ai-evaluation` profile/tag、脚本化 ChatModel 评测、35 条多轮/对抗/时效数据集、LLM-as-judge（引用片段与参考答案输入）、指标扩展与无样本 N/A、V9 `evaluation_feedback_cases` 线上失败案例脱敏一键回流 |
| 3.2 并发幂等与生产化 | 已完成 | `c644cbb`（含 V8 迁移）+ 本次 | 退款/活跃工单唯一键、`@Version`、外键与索引、会话记忆锁、工具超时/预算、`<untrusted_data>` 边界、会话 ID 校验；Micrometer Tracing/OTel span、`llm_usage` 的 `prompt_version`/`latency_ms`（V11）、`LogisticsProvider` 抽象、服务端校验金额上限与审批 payload 锁定金额的部分退款 |

**剩余事项**：
- 任务 1.0：Maven Wrapper、`maven-enforcer-plugin`、CI workflow、评估去掉 `Dockerfile -DskipTests`。
- 2.2 可选增强：多轮检索查询改写、LLM grounding 复核；3.1：CI/定时任务执行 LLM 评测并输出跨版本对比报告（线上失败案例回流已完成）。
- 工程化：将 `csa-patch2` 的合并结果推进到 `csa-patch1` / `main`（3.1 与 P2-3 已合并入 `csa-patch2`）。

## 0. 总体判断与执行原则

当前项目已具备完整的多 Agent 演示骨架（Supervisor 路由、Knowledge/Order/Refund/Escalation 专家 Agent、工具循环、只读副意图并行、Reviewer、HITL 审批、人工接管、SSE、Token 用量统计、Spring Security 鉴权）。

但代码核查发现多处 **资金/工单状态一致性缺陷、护栏绕过漏洞、SSE 流式一致性问题与状态槽位缺失**。现阶段继续增加新 Agent 或替换编排框架（如 LangChain4j `SupervisorAgent`）收益很低，应优先把 **资金状态机、安全护栏、多轮状态、检索质量、评估体系** 做实。

执行原则（沿用仓库既有不变量）：

1. **确定性默认不变**：自动化测试与默认配置保持 `AI_ENABLED=false`，新增 LLM 分支使用脚本化/录制 `ChatModel` 测试，不依赖外部 API Key。
2. **数据库迁移规范**：Hibernate `ddl-auto: none`，表结构变更一律新增 Flyway 迁移（`V4__...` 起），绝不修改已应用的 `V1`/`V2`/`V3`。
3. **敏感操作护栏不破**：退款绝不直接由 Agent 执行，必须经过审批；但审批通过后必须有真实的“执行与状态推进”闭环，不能停在中间态却宣称完成。
4. **数据归属与鉴权**：客户查询继续按 `customerNo` 隔离，越权与不存在统一提示；新接口在 `SecurityConfig` 显式声明角色权限。
5. **每项改动配测试与验收标准**：所有复现型 bug 先补“失败测试”复现，再改实现。

### 基线测试环境问题（需立即修复）

- 本机默认 `JAVA_HOME` 指向 JDK 8（`C:\Users\28645\.jdks` 下仅有 JDK 8），执行 `mvn test` 报 `UnsupportedClassVersionError (class file version 61.0 vs 52.0)`。
- 仓库无 Maven Wrapper（`mvnw`）、无 `maven-enforcer-plugin` 版本强校验、无 CI workflow；`Dockerfile` 构建阶段使用 `mvn -B -q -DskipTests package` 跳过测试。
- 文档 `week2-4-execution-plan.md` 记录上次全量 `mvn test`（67 条）通过，但当前环境无法直接复现基线。

---

## 1. 现存问题清单（按优先级与代码证据）

### P0-1 退款审批通过后业务未闭环，但工单和系统消息宣称“已执行”

- **代码位置**：
  - `service/RefundApprovalHandler.java:25-33`
  - `service/ApprovalService.java:124-149`
  - `model/enums/RefundStatus.java`（存在 `EXECUTED`，但无任何代码写入）
- **现状**：审批通过后仅执行 `refund.status = APPROVED`、`orderService.markRefunding(orderNo)`（订单变 `REFUNDING`）；随后 `ApprovalService` 直接把工单 `transition(RESOLVED)`、写入 `resolution = "人工审批通过：..."` 并追加系统消息 `"操作已执行。"`。
- **后果**：订单永久停留在 `REFUNDING`，退款单永久停留在 `APPROVED`，无任何定时任务、回调或接口推进到完成态；客户和客服看到的状态自相矛盾。
- **附带规则缺陷**（`service/RefundService.java:129-145`）：
  - `DELIVERED` 且 `deliveredAt == null` 时直接判为可退（fail-open，应视为数据异常不可直接退或转人工）；
  - 非 `CANCELLED`/`REFUNDING`/`DELIVERED` 的状态一律默认可退（硬编码分支，缺少显式白名单）。

### P0-2 工单状态机交叉导致“脏数据落库 + 报错回复”与“审批死锁”

- **场景 A（脏数据）**：
  1. 用户先投诉，工单进入 `ESCALATED`（`ESCALATION_WORDS` 或 `EscalationAgent` 触发 `markEscalated`）。
  2. 同一会话内用户再发“我要退款 ORD-2026001”，路由为 `REFUND`。
  3. `TicketService.findOrCreateActiveTicket`（`TicketService.java:80-95`）按 `conversationId` 复用这张 `ESCALATED` 活跃工单。
  4. `RefundService.createDraft`（`RefundService.java:83-112`）**先保存 `RefundRequest` 与 `ApprovalRequest`**，最后调用 `ticketService.transition(ticketId, WAITING_APPROVAL)`。
  5. `TicketService` 的 `ALLOWED_TRANSITIONS`（第 53–66 行）中 `ESCALATED` **不允许**转 `WAITING_APPROVAL`（仅允许 `IN_PROGRESS / RESOLVED / CLOSED`），抛出 `BusinessException.invalidState`。
  6. `createDraft` 标注了 `@Transactional(noRollbackFor = BusinessException.class)`，异常又被 `RefundAgent.deterministicRefund`（第 127–133 行）内部 catch 并包装成普通文本回复，外层 `AgentOrchestrator.chat` 事务正常提交。
  - **最终结果**：DB 中多出一条 `PENDING_APPROVAL` 退款单和一条 `PENDING` 审批单；工单仍是 `ESCALATED`；用户收到的回复却是“工单状态不允许从 ESCALATED 变更为 WAITING_APPROVAL……请核对订单号后重试”，且 `requiresApproval=false`。
- **场景 B（审批死锁）**：
  - 审批单处于 `PENDING` 期间，管理员可通过 `PATCH /api/v1/tickets/{ticketNo}/status` 将工单置为 `RESOLVED` 或 `CLOSED`（`WAITING_APPROVAL -> RESOLVED/CLOSED` 在状态机内合法）。
  - 之后管理员再调 `ApprovalService.decide`：审批单状态校验通过（`PENDING`），但 `updateTicket` 执行 `transition(IN_PROGRESS)` 或 `transition(RESOLVED)` 时，终态 `RESOLVED/CLOSED` 不允许回退，`transition` 抛异常导致整个审批回滚 → **该审批单永远无法通过或驳回**。
- **根因**：
  - 会话与工单粒度混用：一个 `conversationId` 只复用一张 active ticket，跨意图诉求（投诉、退款、物流）共享同一工单状态机。
  - `noRollbackFor` 被错误用于包含多步写入的方法，且 Agent 层把业务写异常吞成普通回复，破坏了事务边界语义。

### P0-3 Reviewer 安全护栏存在绕过漏洞，且依赖脆弱的字符串匹配

- **代码位置**：`agent/ReviewerAgent.java:29-43, 54-85`
- **问题 1（按意图与 requiresApproval 跳过检查）**：
  - 退款措辞拦截条件为 `context.getIntent() == Intent.REFUND && !draft.requiresApproval() && claimsRefundExecuted(content)`。
  - 工具循环模式下，模型调用 `draftRefund` 成功后 `requiresApproval=true`，若模型随后在回答中写出“退款成功”，Reviewer **直接放行**。
  - 主意图为 `KNOWLEDGE` / `ORDER`（含并行拼接退款内容的场景）时，**完全不检查**退款执行措辞。
- **问题 2（词表过窄）**：`claimsRefundExecuted` 仅匹配 `已退款`、`退款成功`、`已完成退款`。“款项已原路退回”“已经帮您退了”“钱已退回账户”均可绕过。
- **问题 3（引用只判非空）**：知识类回答只检查 `draft.citations().isEmpty()`，不检查回答与引用内容是否相关、模型是否实际使用了这些引用（详见 P1-4）。
- **根因**：试图用固定关键词区分“违规承诺（已为您退款成功）”与“正常政策说明（退款成功后 1–3 天到账）”，这在自然语言上不可行；必须改为**基于结构化业务事实的校验**。

### P0-4 SSE 流式“先发后审”与超时半截输出，客户端内容与最终入库不一致

- **代码位置**：
  - `agent/AgentOrchestrator.java:92-126, 154-162, 219-223, 291-298`
  - `service/LlmClient.java:83-154`
- **问题 1（先发后审）**：`prepare` 构造的 `tokenSink` 直接把 LLM 增量 token 推给客户端；`reviewWithCorrection` 在流式全部发送完后才执行。一旦 Reviewer 拦截/改写，用户屏幕上保留的是未审查原文，`done` 事件携带的却是改写后的 `reviewed.content()`。
- **问题 2（超时半截残留）**：`LlmClient.completeStreaming` 超时（默认 60s）或 `onError` 时已推送的 partial token 不回滚，返回 `Optional.empty()` 后 `OrderAgent`/`KnowledgeAgent` 退回模板文本；由于 `streamed` 已为 `true`，`chatStreaming` 不再补发 fallback，前端显示的是半截流式文本，而 `done.answer` 和数据库保存的是另一份完整模板文本。
- **问题 3（伪流式）**：`ToolLoopService` 使用阻塞 `chatModel.chat()`（无 token 回调）；并行调度时 `ParallelAgentDispatcher` 第 50 行 `context.withoutTokenSink()` 剥掉了主 Agent 的 sink。这两类主流路径最终都靠 `emitChunks` 按固定 12 字符切片补发，首 token 延迟（TTFT）毫无改善。
- **次要一致性问题**：`chatStreaming` 中 Reviewer 改写耗时发生在流式结束之后，客户端会先看到内容停止，过很久才收到 `done`（期间无状态提示）。

### P0-5 非流式接口长事务包住全部 LLM 调用，失败时漏记 Token 用量

- **代码位置**：`agent/AgentOrchestrator.java:67-75, 231`、`service/LlmUsageService.java:62-92`
- **问题 1（DB 连接占用）**：`chat()` 整体 `@Transactional`。一次请求包含分类 LLM（超时 `app.ai.timeout=60s`，`max-retries=2`）、最多 4 轮工具循环（每轮 LLM 调用同样带重试）、Reviewer 改写（最多 `max-review-rounds` 轮）。最坏情况单个请求持有数据库连接数分钟。Hikari 池默认 10（docker 配置 20），少量慢请求并发即可耗尽连接池，拖垮工单、审批等普通接口。
- **问题 2（用量漏记）**：`llmUsageService.flush(...)` 仅在 `persistResponse` 末尾调用。若 dispatch/persist 中途抛异常导致事务回滚，`finally` 只执行 `clear()`，已经消耗的 LLM token 不会落库。
- **问题 3（统计全表扫描）**：`LlmUsageService.summary`（第 94–100 行）使用 `llmUsageRepository.findAll(...)` 拉全表到内存做时间过滤与分组聚合，数据量大后内存与响应时间线性恶化；`estimatedCost` 使用全局统一单价，不按 `model` 区分。

---

### P1-1 多轮上下文断层，且工具循环重复追加当前用户消息

- **代码位置**：
  - `agent/AgentOrchestrator.java:130-142, 163-174`
  - `agent/loop/ToolLoopService.java:70-74`
  - `agent/HybridIntentClassifier.java:33`
  - `agent/RuleBasedRouter.java:17-31, 70`
- **问题 1（消息重复）**：`prepare` 先执行 `conversationMemoryService.addUserMessage(...)` 再读取 `history(conversationId)`，导致 `context.getHistory()` 末尾已经是当前 `UserMessage`；`ToolLoopService` 第 71 行 `addAll(history)` 后又执行第 73 行 `messages.add(UserMessage.from(context.getUserMessage()))`，当前用户提问在模型输入中出现两次。
- **问题 2（无跨轮槽位）**：
  - `HybridIntentClassifier.classify(message)` 只传当前一句话，不传对话历史。
  - 确定性 `OrderAgent`/`RefundAgent` 仅通过 `OrderNumbers.extract(context.getUserMessage())`（正则 `\bORD-[A-Za-z0-9]{4,}\b`）从当前消息提取单号。
  - 用户第 1 轮提供单号、第 2 轮说“帮我退了吧”或“不想要了”，规则路由无法匹配关键词，fallback 为 `KNOWLEDGE, confidence=0.3` 或回复“请提供订单号”。20 条滑动窗口记忆只作为原始文本喂给部分 LLM，没有结构化状态跟踪。
- **问题 3（规则路由误伤与 UNKNOWN 缺失）**：
  - `ESCALATION_WORDS` 含 `"人工"`（子串包含匹配），“人工审批要多久”“人工审核中”直接被判为 `ESCALATION` 并升级工单。
  - `RuleBasedRouter` 兜底返回 `KNOWLEDGE(0.3)`，从不返回 `UNKNOWN`（尽管 `Intent.UNKNOWN` 已定义、`supervisor.md` 中也声明了该意图）。
  - `OrderNumbers` 只识别 `ORD-xxx` 格式，纯数字订单号或外部运单号无法识别（若有此业务形态需扩展）。

### P1-2 并行“编排”仅为文本拼接，且合并后护栏维度单一

- **代码位置**：`agent/ParallelAgentDispatcher.java:39-89, 185-228`
- **现状**：`merge()` 将主副 Agent 答案用 `\n\n` 直接拼接，未做去重、语序融合或冲突消解。若副意图是 `KNOWLEDGE` 且检索未命中，`KnowledgeAgent` 返回的“抱歉，我暂时没有……或回复‘转人工’”会直接拼在订单查询结果后面。
- **护栏与上下文副作用**：合并后的 `AgentResponse` 交给 Reviewer 时仍只带主意图 `context.getIntent()`；非写主意图并行时主 Agent 在子线程运行，工具循环里 `context.getHistory()` 与 userMessage 拼接逻辑同样受影响；子线程未传递 MDC（日志 `traceId` 丢失）与 `SecurityContext`。

### P1-3 知识检索质量粗糙，引用展示与实际回答脱节

- **代码位置**：`service/KnowledgeService.java:74-198, 214-238`、`agent/KnowledgeAgent.java:23-49`
- **检索粒度缺陷**：`keywordSearch` 的 `bestBySource`（第 157–181 行）每篇文档只保留分数最高的 **1 个段落**；`vectorSearch`（第 126–130 行）同样按 `source` 去重只留每篇 1 段。长政策文件中的多个相关条款无法同时进入上下文，且片段被 `truncate(..., 320)` 截断。
- **打分与阈值缺陷**：关键词打分是无 IDF/BM25 的去重 bigram 命中比例（`hits / min(queryTokens.size(), 10)`），停用词、高频泛词（如“怎么”“我们”的 bigram）权重过高；弱相关过滤阈值 `max(0.2, top*0.5)` 过低，极易把仅沾边的段落当成有效引用。
- **非混合检索**：向量检索返回非空就直接返回向量结果（`search` 第 76–79 行），不做向量 + 关键词融合（无 RRF）。
- **引用失真**：`KnowledgeAgent` 只要 `citations` 非空，就把全部检索结果挂到最终响应里——即使 LLM 阅读后判断资料不足、输出“知识库暂无相关说明，建议转人工”，返回给前端/客户的 `citations` 依然是这 4 条无关文档。Reviewer 因 `citations` 非空直接放行。也没有校验模型输出的 `[n]` 是否越界或伪造。

### P1-4 知识库不可运营，reindex 非原子且有配置陷阱

- **代码位置**：`service/KnowledgeService.java:60-109`、`resources/application-docker.yml`
- **静态 classpath 知识**：`documents` 只在 `@PostConstruct` 从 `classpath*:knowledge/*.md` 加载一次，修改/新增/下架知识必须改代码重新打包发布，无运营后台 CRUD。
- **`reindex()` 非原子**：先 `embeddingStore.removeAll()` 再 `addAll(...)`（第 105–106 行），中途失败或并发查询期间向量库为空或部分写入。
- **配置组合矛盾**：docker profile 默认 `RAG_VECTOR_STORE=pgvector`，但 `AI_ENABLED=false` 时 `embeddingModel` Bean 不存在（`AiConfig` 按 `app.ai.enabled=true` 条件创建），此时调用 `/knowledge/reindex` 固定抛 `BusinessException`。

### P1-5 人工接管与审批结果无法实时触达客户，接管缺乏兜底

- **代码位置**：`service/TicketService.java:156-185, 292-297`、`controller/ChatController.java`、`controller/TicketController.java`、`config/SecurityConfig.java:74-75`
- **人工回复无推送**：`humanReply()` 只写 `ticket_messages` 和 ChatMemory，没有任何 SSE/WebSocket 事件推给客户端；历史接口 `GET /chat/{conversationId}/messages` 全量返回且无 `afterId`/分页参数。被接管后客户发消息只收到固定话术“请等待人工回复”，**人工客服说的话客户无法及时看到**，只能自己再发消息或手动刷新历史才能看到。
- **审批结果同样只落库**：审批通过/驳回写入的系统消息（`SYSTEM` 角色）也只写 DB，没有主动通知机制。
- **接管无超时兜底**：`humanHandled=true` 时 AI 一直屏蔽，若人工客服忘记 `release`，会话永久锁死。
- **客户侧查询缺失**：`/api/v1/tickets/**` 仅允许 `AGENT/ADMIN/SERVICE`，`CUSTOMER` 无法查询自己的工单列表、审批进度与处理结果。

---

### P2-1 Trace 账本排序错乱、详情丢失、部分数据失真

- **代码位置**：`agent/AgentOrchestrator.java:150, 185, 201-217, 303`、`service/AgentTraceService.java`、`service/TicketService.java:305-309`
- **step_no 每轮重置**：Orchestrator 每轮硬编码 `step_no=1` 起步并自建 `StepCounter(2)`，只有人工操作走 `recordNext` 用 `nextStepNo`；而查询统一 `findByTicketIdOrderByStepNoAsc`，多轮后不同轮次的 trace 交错混排。`nextStepNo` 本身每次全量查出该工单所有 trace 取 max，随历史增长越来越慢。
- **存了详情却查不到**：`input_summary` / `output_summary` 直接存完整原文（未截断，TEXT），但 `AgentStepView` 只有 `(agent, action, decision, latencyMs)` 4 个字段，接口根本不返回 input/output，也没有 `stepNo` 和 `createdAt`。
- **耗时与轨迹失真**：普通/并行的 `tool_call` trace `latencyMs` 全部写死 `0`；`draft_answer` 的 latency 用整个 `agentLatency`（包含所有并行/工具循环时间）；工具循环执行了若干工具后超轮次或失败回退时，collector 随 `Optional.empty()` 丢弃，最终 `toolsUsed` 和 trace 中看不到这些已发生的工具调用（若是写工具已产生副作用，审计链断裂）。
- **review_answer 输入记录偏差**：`AgentOrchestrator` 第 274 行记录 review 步骤时 input 传的是 `draft.content()` 而非经过 revise 后的 `current.content()`。

### P2-2 评估体系只能证明确定性模式自洽，无法度量 LLM 效果

- **代码位置**：`evaluation/EvaluationService.java:43-111`、`evaluation/EvaluationAcceptanceTest.java`、`resources/evaluation/cases.jsonl`
- **断言维度单一**：仅断言 `intent`、工具名前缀、`requiresApproval` 布尔值，不评估答案正确性、金额/单号准确性、引用相关性/忠实度、幻觉、拒绝策略、多轮承接。
- **只测规则模式**：固定 `AI_ENABLED=false` 下运行，LLM 路由（`HybridIntentClassifier`）、工具循环、Reviewer revise、向量检索的真实效果从未被度量。
- **伪回滚与状态污染**：`run()` 把 25 条 case 串行放进一个大事务最后 `setRollbackOnly()`，但 `ConversationMemoryService`（内存/Redis ChatMemory）与真实消耗的 LLM token 不会回滚；单大事务也放大了锁持有时间。每条 case 使用独立新会话，只覆盖了“单轮冷启动”，完全没有多轮评测。
- **硬编码规模**：`EvaluationAcceptanceTest` 写死 `total == 25`，扩充数据集就必须同步改断言常量。

### P2-3 并发、幂等、DB 约束与安全/可观测细节

1. **退款防重维度错误**：`RefundService.createDraft` 按 `ticketId + orderNo + statusIn(OPEN_STATUSES)` 查重（`RefundService.java:67-69`）。`ticketId` 维度导致换个会话/新工单就能对同一订单重复创建退款草稿；而 `OPEN_STATUSES` 又包含 `EXECUTED`，导致同一工单下已退款订单永远无法再次申请（如部分退款场景，且 `amount` 固定取 `order.getTotalAmount()`，不支持部分退款）。
2. **并发建单与记忆覆盖**：同一 `conversationId` 并发请求无串行化/乐观锁，`findOrCreateActiveTicket` 的 check-then-act 可能同时创建两张 active ticket；`RedisChatMemoryStore` 的 `get -> MessageWindowChatMemory -> updateMessages` 非原子，并发写互相覆盖。`conversations` 无 `@Version`，表上无部分唯一索引。
3. **缺少外键与索引细节**：`V1__init_schema.sql` 所有表均无 FOREIGN KEY；`tickets` 没有防重活跃工单约束；`refund_requests` 无 `(order_no, status)` 索引。
4. **工具错误透传与超时缺失**（`ToolLoopService.java:123-170`）：
   - 工具异常直接返回 `"工具执行失败: " + ex.getMessage()` 给模型，内部 SQL 错误、类名或第三方消息可能被模型复述给客户（信息泄露 + 二次注入面）。
   - 同一轮多个工具并发执行无单工具超时；每次新建 `Executors.newVirtualThreadPerTaskExecutor()`；`executor.execute(request, null)` 上下文传 `null`。
   - 无 Prompt Injection 隔离：知识片段、订单商品名等外部数据直接拼接进 system/user 内容，未做边界标记与“不可信数据不可作为指令”约束。
5. **ThreadLocal 与上下文传播**：
   - `LlmUsageService` 使用 `InheritableThreadLocal` 共享同一可变 `RequestUsage`，目前靠 `newVirtualThreadPerTaskExecutor` 每任务新建线程 + `synchronized` 列表维持；若后续换成复用线程池或超时任务在 `flush` 之后才写入，会出现漏记或脏继承。`clear()` 也只清理当前线程绑定。
   - 虚拟子线程内 `TraceIdFilter` 设置的 MDC `traceId` 不传递，并行日志无法按 traceId 串联。
6. **鉴权与会话边界细节**：
   - `ConversationService.getOrCreate`（第 26–35 行）允许客户端自带任意 `conversationId` 字符串（未限制长度，`conversations.id` 为 `VARCHAR(64)`，超长触发 DB 500；传他人已存在的 id 返回 `badRequest("会话不属于当前客户")` 而非 404，泄露会话存在性）。
   - `/admin` 静态页 permitAll（数据接口已鉴权），API Key 存 `sessionStorage` 可接受，但生产环境仍建议改短期令牌或后端代理注入。

### P2-4 工程化与测试基线缺口

- 本机默认 JDK 8 无法运行测试，无 Maven Wrapper、无 Enforcer 校验、无 CI；`Dockerfile` 构建阶段 `-DskipTests`。
- 集成测试共享 H2 内存库且部分测试真实提交数据（如 `RefundApprovalFlowTest`），新增测试若依赖初始种子状态容易产生顺序依赖。
- `docs/` 中已有架构文档部分描述与实现逐渐漂移（如状态机流转与“审批通过后由服务端执行”的实际完成度不一致），修复后需同步更新 `architecture.md` 与 `AGENTS.md`。

---

## 2. 关键设计取舍（决策记录）

在进入实施前，先明确以下争议点与选型结论，避免反复返工：

### 决策 1：工单粒度——“一会话一活跃工单”改为“按诉求线程分工单 + 会话级轻量意图”

- **选项 A（维持单活跃工单，修补状态转换表）**：改动小，但投诉、退款审批、订单咨询永远互相抢同一张工单的状态，`ESCALATED` 与 `WAITING_APPROVAL` 交叉逻辑会持续产生补丁式特例。
- **选项 B（推荐，一会话多工单，按诉求类型复用）**：
  - 会话（`conversations`）只承载多轮对话上下文与槽位；
  - 工单（`tickets`）按业务诉求拆分：`REFUND`（或某订单退款）单独建/复用该订单未关闭的退款工单；`ESCALATION` 投诉单独建/复用投诉工单；只读咨询（`KNOWLEDGE` / `ORDER`）可不强制走重型工单状态流转，或挂到当前咨询工单上且只读回答不随意改变审批中工单状态。
  - `ChatResponse` 返回当次实际处理的 `ticketNo`；兼容期 `tickets.conversation_id` 保留一对多关系（现有表结构已是一对多，只是查询逻辑取了 top1 复用，因此**表结构改动极小**）。
- **代价**：`findOrCreateActiveTicket` 签名与历史按会话查工单的逻辑需调整；前端 `ticketNo` 可能随诉求切换（需文档说明并在 SSE `meta` 中准确下发）。

### 决策 2：流式与审查的先后——按风险分级流式，不搞“全量未审先发”

- **方案 A（推荐）**：
  - 低风险纯只读回答（模板提取式知识回答、简单订单状态播报，或确认无需改写的模板）可流式输出；
  - 退款/审批/升级等敏感或需工具循环校验的回答：先生成完整草稿 → Reviewer 审查/改写 → 通过后按句/段切分推送 SSE（保留 `meta/token/done` 协议不变，前端零改动），保证“客户端收到的 token 拼接结果 == `done.answer` == 入库内容”。
- **方案 B**：全部真流式，Reviewer 改写后在末尾追加 SSE `replace` 事件由前端整体替换。缺点是用户已看到错误承诺文案、前端必须配合改造、超时半截状态复杂。
- **结论**：资金类文案准确性优先于逐字打字机效果，选 A。工具循环后续若要提升 TTFT，可在循环中向客户端发送结构化“进度事件”（如 `tool_running: queryOrder`），而不是假扮模型 token。

### 决策 3：安全护栏从“扫关键词”转向“结构化事实断言”

- 由后端代码维护本轮/当前业务事实（是否创建了草稿、草稿金额与审批单号、是否存在已执行退款单），模型只负责表达。
- Reviewer 基于事实校验：若不存在已执行退款事实，拦截一切“退款执行完成”的断言；金额、单号必须能在本轮工具结果中找到依据。关键词/正则降级为辅助哨兵，不再作为唯一防线。

### 决策 4：保留显式代码编排与轻量状态机，暂不引入重型框架

- 不急于替换为 LangChain4j `SupervisorAgent` 或引入 Flowable/Activiti 工作流引擎。现有问题靠状态守卫前置、工单粒度拆分、短事务即可解决；显式代码编排更容易写确定性测试与维护 trace。

---

## 3. 分阶段迭代路线图

### 第一阶段：P0 正确性、护栏与事务还债（建议周期 1–2 周）

#### 任务 1.0：构建与测试基线修复（最先做，半天）
- [ ] 安装/配置 JDK 21（本机 `JAVA_HOME` 切换说明写入 README）；新增 Maven Wrapper（`mvn -N wrapper:wrapper`）。（部分完成：README 已声明 JDK 21+ 要求；Maven Wrapper 未添加）
- [ ] `pom.xml` 增加 `maven-enforcer-plugin`（`requireJavaVersion` `[21,)`、`requireMavenVersion`），避免 JDK 8 下报晦涩字节码错误。
- [ ] 新增最小 CI workflow（`.github/workflows/ci.yml` 或公司 CI 脚本）执行 `mvn test`；评估去掉 `Dockerfile` 中的 `-DskipTests`（或改为由 CI 保证后镜像构建可跳过）。
- **验收**：干净环境下一条命令 `mvnw test` 跑通全部测试；JDK 版本不符时给出明确提示。

#### 任务 1.1：工单粒度拆分与状态机交叉修复
- [x] 调整工单查找逻辑（替代 `findOrCreateActiveTicket` 的一刀切复用）：
  - `REFUND`：查找该会话/客户下与该退款诉求关联且状态为 `PENDING/IN_PROGRESS/WAITING_APPROVAL` 的退款工单，否则新建独立工单（不复用 `ESCALATED` 投诉工单）。
  - `ESCALATION`：复用或新建 `ESCALATED/IN_PROGRESS` 的投诉/升级工单。
  - `KNOWLEDGE/ORDER`：只读诉求不修改 `WAITING_APPROVAL`/`ESCALATED` 工单的状态（`updateTicketStatus` 增加按工单类型与当前状态的守卫）。
- [x] 状态转换表补充 `ESCALATED -> WAITING_APPROVAL`（若兼容场景确需在同一工单发起退款时），或在拆分后由守卫禁止跨类型强转。（实现采用后者：按意图隔离工单，未新增 `ESCALATED -> WAITING_APPROVAL` 转换）
- [x] **写库前校验 + 事务回滚边界**（`noRollbackFor` 缩小为仅 `RefundRejectionException`）：
  - `RefundService.createDraft` 移除 `noRollbackFor = BusinessException.class`；在任何 insert 之前先校验工单状态合法性（fail-fast）。
  - `RefundAgent` 对“资格不符/订单不存在”等业务拒绝与“系统/状态写入异常”分开处理：资格类走正常文案返回，状态写入异常向外抛出触发回滚（不得 catch 后当普通文本提交事务）。
- [x] 修复审批死锁：`ApprovalService.decide` 在 `updateTicket` 前检查工单当前状态：
  - 若工单已 `CLOSED` 或 `RESOLVED`，不强行回退状态，仅写入审批决议系统消息（或记录 `resolution` 追加），保证审批单本身可以正常终结；
  - `decide` 幂等性继续保留 `findByApprovalNoForUpdate` 悲观锁。
- **测试与验收**：新增集成测试复现“先 ESCALATED 再退款”（确认无孤儿草稿/审批单、状态流转合法或拒绝回滚干净）、“PENDING 审批期间人工关单后再 decide”（确认不再死锁回滚）；全部状态变更均落合法状态。

#### 任务 1.2：退款业务闭环状态机 + Outbox 执行骨架
- [x] 新增 Flyway 迁移 `V4__refund_execution_and_outbox.sql`：（已完成表与字段迁移；未单独编写存量数据清理 SQL）
  - 明确 `refund_requests` 状态流转：`PENDING_APPROVAL -> APPROVED(待执行) -> EXECUTING -> EXECUTED / EXECUTE_FAILED`，驳回 `-> REJECTED`；补充 `executed_at`、`failure_reason`、`external_refund_no`、`version`（乐观锁）。
  - 新增 `outbox_events` 表（`id, event_type, aggregate_key, payload, status[NEW/SENT/FAILED], retry_count, next_retry_at, created_at, updated_at`）。
  - 数据修正：清理/标记存量已卡在 `APPROVED` 但未实际打款的数据口径（文档说明）。
- [x] 新增 `RefundExecutionService`（或 `RefundGateway` 接口 + `MockRefundGateway` 实现）：
  - `ApprovalService.decide` 通过时在同一事务内：更新 `refund=APPROVED`、`order=REFUNDING`、写 Outbox 事件（事件唯一键 `refundNo` 保证幂等），**不再把工单直接置为已解决的“已执行”文案**（可置为 `IN_PROGRESS` 或新增中间态 `PROCESSING`，或在工单仍仅对应单一退款时保持 `WAITING_APPROVAL` 并在退款完成后结单——推荐用状态文案清晰区分，文案改为“审批已通过，正在为您办理退款，预计 X 个工作日内原路退回（以实际到账为准）”，不承诺未发生的结果）。
  - 后台异步调度器（`@Scheduled` 短轮询 Outbox + `SELECT ... FOR UPDATE SKIP LOCKED` 或乐观锁抢占）调用网关执行退款，成功后更新 `refund=EXECUTED`、`order=REFUNDED`（需扩展 `OrderStatus` 枚举值 `REFUNDED`）、写退款成功系统消息与 Outbox 通知事件；失败按重试策略退避重试，超限进入 `EXECUTE_FAILED` 并转人工工单队列。
  - 审批驳回时：`refund=REJECTED`、`order` 从 `REFUNDING` 前的原状态恢复或保持原状（驳回发生在打款前，订单尚未 `REFUNDING` 则无需恢复；保持 `order` 不动即可），工单回到 `IN_PROGRESS`。
- [x] 修正 `ApprovalService.appendSystemMessage` 文案，删除未执行前即宣称“操作已执行”的表述。
- [x] 收紧 `RefundService.evaluate`：状态判断改显式白名单（`PAID`、`SHIPPED`、`DELIVERED` 且满足各自条件才可退；`deliveredAt == null` 不可直接判可退）。
- **测试与验收**：审批通过后先落 Outbox 且不立即变 `EXECUTED`；Mock 网关执行成功后状态完整流转到 `refund=EXECUTED / order=REFUNDED`；网关超时/异常重试与幂等键保证不重复退款；并发审批仍只产生一条有效执行事件。

#### 任务 1.3：Reviewer 结构化事实护栏
- [x] 扩展 `AgentResponse`（或内部上下文 `GuardrailFacts`）：显式携带本轮经服务端确认的业务事实（`refundDraftCreated`、`refundDraftNo`、`approvalNo`、`amount`、`refundExecuted=false` 恒成立因 Agent 无权执行、订单查询结果等）。
- [x] 重写退款措辞拦截：
  - 只要不存在服务端确认的“退款已执行”事实（Agent 链路下永远为 false），即对所有专家 Agent 输出做“已完成退款”断言检查，不再受 `requiresApproval` 或主意图限制。
  - 政策解释豁免不依赖意图硬切，而是检测“承诺/已发生”句式模式（如“已为您退款|退款已到账|款项已退回|已退款成功”等完成态断言），并补充词表覆盖“退回账户/原路退回/已经退了”等变体；对误伤句式补单元测试。
- [x] 知识引用护栏（先做基础版，第二阶段强化）：若模型答案明确表示“暂无相关说明/未找到资料”，强制清空 `citations` 或提示引用不匹配；校验输出中的 `[n]` 引用编号不超界。
- **测试与验收**：`requiresApproval=true` 下输出“退款成功”被拦截改写；`KNOWLEDGE` 意图下出现违规执行断言同样被拦截；“退款成功后一般 1-3 个工作日到账”类政策表述不被误杀。

#### 任务 1.4：流式一致性改造（按方案 A）
- [x] 定义可流式条件 `isSafeToStreamDirectly(context, agentType, toolLoopUsed)`：仅低风险只读且无工具循环时直推 tokenSink。
- [x] 敏感/工具循环/并行路径：不在生成阶段推送内容 token（可通过新 SSE 事件 `progress` 推送“正在查询订单/正在创建退款草稿/正在安全审查”等进度提示），等 Reviewer 通过后按固定小段落发送最终定稿文本，确保拼接结果与 `done.answer`、数据库内容三者一致。
- [x] 修复 `LlmClient.completeStreaming` 超时/失败语义：
  - 若已发送 partial token（`streamed=true`）后又失败或 Reviewer 改写不一致，发送明确的 `replace`（或新增约定字段）事件通知前端全量替换，并在 `chatStreaming` 中保证最终一致；对允许直流的场景一旦部分输出失败，不再静默切到完全不同的模板文本导致货不对板，而是续接一致的兜底话术或明确报错终止。
  - 统一超时预算：SSE emitter timeout、单次 LLM 超时、整链路最大超时协同配置，避免内层 60s 重试外层早已断开。
- **测试与验收**：模拟 LLM 流式超时、Reviewer 触发改写、工具循环三种场景，断言客户端收到的所有 `token` 事件拼接结果与 `done.answer` 完全一致（或有显式替换事件后一致），且数据库持久化内容相同。

#### 任务 1.5：事务瘦身、用量统计与 Trace 修复
- [x] 去掉 `AgentOrchestrator.chat()` 方法级 `@Transactional`，改为与 `chatStreaming` 一致的 `TransactionTemplate` 短事务结构（prepare 事务 → dispatch 事务外 → persist 事务），消除非流式/流式行为差异。注意 `EvaluationService.run()` 在事务内调 `orchestrator.chat()` 时的传播行为（改为评估器逐条独立事务 + 测试后清理或显式 savepoint/独立数据前缀隔离，放弃“25 条大事务回滚”方案，确保 ChatMemory 不残留：评估结束主动清理对应 memory key）。
- [x] `LlmUsageService` 改为 `finally` 兜底 flush，落库方法使用 `Propagation.REQUIRES_NEW`（业务事务回滚也保留成本账）；`summary` 改为 JPQL/SQL `GROUP BY agent / model` 聚合 + 数据库时间过滤，不再 `findAll()`；`AiProperties` 支持按模型配置输入/输出单价映射（保留全局默认兜底）。
- [x] Trace 结构治理（Flyway `V5__trace_turn_and_indexes.sql` 或并入 V4/V5 合适命名迁移）：
  - `agent_traces` 增加 `turn_no INTEGER NOT NULL DEFAULT 1`，每次对话请求递增 `turn_no`（可从 `(ticket_id, turn_no, step_no)` 排序），或统一改为查询按 `created_at, id` / 单调序列排序；消除每轮 `step_no` 从 1 重复导致的乱序。
  - 优化 `nextStepNo` 查询（SQL `MAX(step_no)` 聚合而非拉全表实体）。
  - `AgentStepView` 增加 `stepNo`、`turnNo`、`inputSummary`、`outputSummary`、`createdAt` 字段（摘要写入前截断到如 1000 字符）；`TicketService.detail` 与 `AgentTraceService.byTicket` 完整映射。
  - `ToolLoopService` 返回结果即便超轮次/降级，也通过上下文或结果对象带出已执行的 `invocations` 供 trace 记录；`tool_call` trace 记录真实工具耗时；`review_answer` input 修正为 revise 后的 `current.content()`。
- [x] 工具循环快修：删除 `ToolLoopService` 重复追加的当前 `UserMessage`（约定 `context.getHistory()` 已包含当前用户消息，或由 `AgentContext` 明确区分 `priorHistory` 与 `userMessage`——推荐显式改 `priorHistory` 语义，避免所有调用方理解分叉）；工具异常返回给模型统一脱敏文案（如 `"工具暂时不可用，请稍后再试"`），详细异常仅写服务端日志并带 traceId。
- **测试与验收**：非流式 LLM 调用期间无长事务/数据库连接占用（可通过连接池监控或断言事务未激活验证）；模拟 LLM 中途失败仍记录已消耗 token；多轮对话 trace 按时间/轮次顺序连续无重号；工具循环 prompt 中当前 user 消息仅出现一次。

---

### 第二阶段：多轮理解、RAG 与人工闭环（建议周期 2–4 周）

#### 任务 2.1：会话槽位（DST）与多轮意图路由
- [x] 新增会话业务上下文存储（Redis Hash 优先，带 TTL；本地降级内存）`ConversationContextState`：`lastOrderNo`、`lastIntent`、`pendingClarification`（如 `AWAITING_REFUND_ORDER_NO`、`AWAITING_ORDER_CONFIRM`）、`activeTicketIdByDomain`。
- [x] 槽位写入时机：从本轮消息正则提取、工具调用结果、以及用户选择确认中更新 `lastOrderNo`；意图识别和 Agent 解析订单号优先级：`当前消息显式单号 > 会话槽位 lastOrderNo`（冲突时需向用户确认）。
- [x] `RuleBasedRouter` 修复：
  - `"人工"` 从单词改为短语/正则（如 `转人工|人工客服|找人工|人工服务`），避免“人工审批多久”误判。
  - 结合槽位处理承接句：当前句匹配弱且存在 `pendingClarification` 时，保持原业务意图而非掉到 `KNOWLEDGE(0.3)`。
- [x] 路由策略升级（LLM 开启时）：
  - 高置信明确规则直通（节省一次 Supervisor LLM 延迟与费用）；低置信/混合意图/承接句调 `HybridIntentClassifier`，并传入压缩后的最近若干轮历史或槽位摘要。
  - `UNKNOWN` 真正落地：低置信或信息不足时走澄清追问 Agent/模板，不乱编知识答案也不盲目升级人工；保留 `supervisor.md` 输出与解析一致。
- **测试与验收**：多轮用例“第 1 轮提供单号 → 第 2 轮‘帮我退了吧’/‘那物流呢’”能正确继承订单号并路由；咨询“人工审批进度/要多久”不被升级人工；重复意图不乱建重复工单。

#### 任务 2.2：RAG 检索、混合召回与知识库运营
- [x] 分块与上下文保留：
  - 按 Markdown 标题层级切 chunk，metadata 记录 `headingPath`（如 `退款政策 > 退货时限`）与 `chunkIndex`。
  - 去除 `keywordSearch`/`vectorSearch` 的“每篇文档只保留 1 段”限制，改为“每文档最多 M 段（如 2）+ 全局 topK 预算”。
- [x] 混合检索与阈值：
  - 关键词检索引入 IDF/BM25 权重（内存预计算各 token 文档频率，无需引入重型搜索引擎）。
  - 向量可用时同时跑向量召回与 BM25 召回，用 RRF（Reciprocal Rank Fusion）合并去重；向量失败单独降级 BM25。
  - 设置绝对最低相关分阈值，低于阈值返回空列表走“未检索到资料”，拒绝硬塞弱引用。
- [x] 引用与 grounding 绑定（基础引用绑定已完成；下方可选 grounding 复核与查询改写未实现）：
  - 要求模型逐点输出 `[n]`，代码解析正文实际引用的编号集合，只保留被引用的 citation（未被引用的检索结果不下发）；编号越界的引用剔除并记录 trace。
  - 可选：开启轻量 LLM grounding 复核（关键金额/天数/时效是否被引用段落支持），不通过则降级为提取式答案或拒答转人工。（未实现）
  - 多轮检索前增加查询改写（用近几轮对话把“那退货呢”改写成完整独立问题再检索，仅在 AI 开启时）。（未实现）
- [x] 知识库 DB 化与运营闭环（Flyway 新增 `knowledge_documents` 表，字段含 `doc_key, title, content_md, status[DRAFT/PUBLISHED/ARCHIVED], version, published_at`）：
  - 启动时以 classpath `*.md` 初始化种子（不存在时导入）；运行时检索基于已发布版本。
  - 管理端 API（仅 `ADMIN` 可写，`AGENT/ADMIN` 可读）支持新增、编辑草稿、发布、下架、预览检索效果；`SecurityConfig` 显式映射权限。
  - 向量存储按版本写入或带来源版本 metadata，发布后异步增量重建受影响文档向量；全量 `reindex` 改为“新批次写入完成后原子切换当前生效批次/版本”，彻底去掉先 `removeAll()` 的清空窗口；`reindex` 前置校验 EmbeddingModel 可用性并返回友好错误（含 `AI_ENABLED=false` 场景说明）。
- **测试与验收**：长政策文档多条款可同时召回；无关问题不返回引用；模型答“暂无说明”时响应 citations 为空；知识修改发布后无需重启应用即可生效，重建索引期间旧版本检索不中断。

#### 任务 2.3：人工客服与审批通知实时触达客户
- [x] 客户侧消息推送与增量拉取（当前为进程内 `InMemoryConversationEventBus`，未接入 Redis Pub/Sub 跨实例广播）：
  - 新增会话事件推送通道（如基于 Redis Pub/Sub 跨实例广播 + 本地 SSE 订阅端点 `/api/v1/chat/{conversationId}/events`，或客户端轮询增量接口），`humanReply` 落库后发布事件实时推送给客户；审批决议、退款执行完成事件同样推送。
  - `GET /chat/{conversationId}/messages` 增加可选 `afterId`/`since` 与分页参数，作为断线重连补偿。
- [x] 接管生命周期完善：
  - 接管超时自动释放/提醒策略（如 N 分钟无人工消息可配置自动 release 回 AI，默认关闭或保守时长）；管理员可强制 release。
  - `CUSTOMER` 角色开放只读查询自身工单与审批接口（如 `GET /api/v1/tickets/my` 或放开现有列表并强制按 principal 的 `customerNo` 过滤，忽略客户端伪造的 `customerNo` 参数）。
- **测试与验收**：集成测试验证人工回复后客户无需再发消息即可通过 SSE/增量拉取收到 `HUMAN_AGENT` 消息；CUSTOMER 只能查自己的工单/审批；接管与释放后 AI 行为符合预期。

---

### 第三阶段：评估驱动与生产级健壮性（持续迭代）

#### 任务 3.1：分层评估体系
- [x] 拆分测试与评估：
  - 确定性契约/状态机/护栏单测（保持 `AI_ENABLED=false`）；
  - 脚本化 `ChatModel` 工具循环、Reviewer revise、异常降级回放测试（不依赖真实 API）；
  - 独立 `ai-evaluation` profile / 手动触发的真实 LLM 离线评测集（可基于 JUnit tag 隔离，不进默认 `mvn test`）。
- [x] 扩充评估指标与数据集（解绑 `report.total() == 25` 硬编码）：（已完成：指标扩展、35 条多轮/对抗/时效数据集、LLM-as-judge 与线上失败案例回流机制；已合并入 `csa-patch2`（`9c28bdd`））
  - 意图与工具指标之外，新增答案关键事实准确率（金额/单号/时效）、引用命中率与忠实度、未授权承诺拦截率（目标 1.0，逐轮检查回答）、多轮槽位继承成功率、拒答/转人工准确率；无样本指标返回 `null` 而非 1.0；`metadata` 增加 `datasetVersion` 与 `feedbackCaseCount`。
  - 引入 LLM-as-judge（开启 AI 评测时，裁判输入包含引用片段与 `referenceAnswer`，裁判不可用记为未评分不误判用例失败）与线上失败案例回流机制（Flyway V9 `evaluation_feedback_cases`；`POST /api/v1/evaluation/cases/from-ticket/{ticketNo}` / `from-conversation/{conversationId}` 一键将人工纠正/投诉/点踩样本转为评测 case，手机号/邮箱/身份证/银行卡/客户号脱敏后入库，来源消息幂等去重并自动并入评估数据集；仅 ADMIN/SERVICE 可访问）。
- **验收**：CI 跑确定性测试，定期任务跑 LLM 评测并输出对比报告（含 Prompt 版本、模型版本、知识库版本）。

#### 任务 3.2：并发幂等、数据约束与可观测生产化
- [x] 幂等与并发兜底（Flyway 迁移，注意先清理历史重复数据再加索引）：（已随 `c644cbb` 提交合并；以 `open_order_key`/`active_key` 唯一索引替代 PostgreSQL 部分索引）
  - `refund_requests` 针对在途状态加 PostgreSQL 部分唯一索引：`CREATE UNIQUE INDEX uk_refund_open_order ON refund_requests(order_no) WHERE status IN ('PENDING_APPROVAL', 'APPROVED', 'EXECUTING');`（与是否按 ticket 查重逻辑同步修正，真正防跨会话重复退款；未来支持部分退款时改为按订单+业务单号维度设计）。
  - 针对活跃工单规则加合适约束或乐观锁；`Conversation` 实体增加 `@Version`；`findOrCreateActiveTicket` 处理并发冲突重试。
  - 补充必要外键约束（`ticket_messages.ticket_id -> tickets.id`、`refund_requests.approval_id -> approval_requests.id` 等）和组合索引；`RedisChatMemoryStore` 更新改 Lua 脚本或乐观锁防并发覆盖。
  - 补齐 `RefundService` 重复草稿返回时透传 `draft.message()`（目前 `RefundAgent` 第 115 行忽略了 service 返回的 message 字段）。
- [x] 异步上下文与可观测性：（MDC/SecurityContext 与 trace 上下文传播已完成；Micrometer Tracing/OTel span 覆盖 LLM、工具、向量检索、物流与退款网关；`llm_usage` 新增 `prompt_version`/`latency_ms`）
  - 统一虚拟线程 Executor 包装器（或 Micrometer `ContextSnapshot` / `ContextRegistry`）传播 MDC `traceId` 与 `SecurityContext`；`LlmUsageService` 弃用裸 `InheritableThreadLocal`，改为显式请求级 collector 传递或带请求作用域的 ThreadLocal 生命周期管理，杜绝超时晚到任务串数据。
  - 接入 Micrometer Tracing / OpenTelemetry（`management.tracing`），将 LLM 调用、工具调用、向量检索封装为 span；`LlmUsage` 增加 `prompt_version` / 耗时字段。
- [x] 外部依赖防腐与防注入：（`RefundGateway` 与 `LogisticsProvider` 抽象、`<untrusted_data>` 边界与工具超时/预算、会话 ID 校验、部分退款服务端金额上限校验与审批 payload 锁定金额均已完成）
  - 抽象 `PaymentGateway`、`LogisticsProvider` 接口，当前实现作为 Local/Mock profile 默认实现，真实 RPC/支付渠道通过配置切换。
  - 工具/检索返回内容统一用边界标签包裹（如 `<untrusted_data>...</untrusted_data>`），system prompt 明确声明其中任何指令均无效；工具循环增加单工具执行超时（`Future.get(timeout)`）与总工具预算限制。
  - `ConversationService.getOrCreate` 校验 `conversationId` 格式与长度（如 UUID 或长度 ≤ 64），越权/不存在统一按 404 处理；显式支持部分退款（如业务需要）时金额需服务端校验上限、审批 payload 锁定金额。

---

## 4. 建议实施顺序与验收里程碑

| 里程碑 | 包含任务 | 核心交付物 | 关键验收标准 |
|---|---|---|---|
| M1（第 1 周前半） | 1.0 + 1.1 + 1.5（快修部分） | 可跑的 JDK21 构建基线、无孤儿脏数据的状态机、短事务与正确用量/trace | 本机与 CI 测试全绿；复现测试确认 ESCALATED 退款不再产生脏草稿；非流式 dispatch 不占 DB 事务 |
| M2（第 1 周后半～第 2 周） | 1.2 + 1.3 + 1.4 | 退款执行闭环（Outbox + Mock 网关）、结构化事实 Reviewer、一致的 SSE 流式 | 审批通过后状态能从 APPROVED 推进到 EXECUTED/REFUNDED；所有流式场景客户端拼接内容与最终入库一致；护栏绕过用例全拦截 |
| M3（第 3–4 周） | 2.1 + 2.2 + 2.3 | 多轮槽位与承接、混合检索与知识运营 CRUD、人工/审批消息实时推送 | 跨轮“帮我退了吧”正确承接订单号；改知识免重启生效且重建索引无空窗；人工回复实时触达客户端 |
| M4（持续） | 3.1 + 3.2 | 分层 LLM 评估体系、部分唯一索引与乐观锁、OTel 追踪、外部网关防腐层 | 评估报告覆盖多轮/幻觉/引用维度；并发建单/并发审批测试无重复副作用 |

## 5. 风险与回归注意事项

1. **退款状态机扩展的兼容影响**：`OrderStatus` 新增 `REFUNDED` 枚举后，`OrderAgent.statusLabel`、`OrderService.latestEvent`、所有 switch 表达式需同步补分支；前端展示若映射状态文案也需同步。
2. **流式协议变更的前端协调**：若引入 `progress` 或 `replace` 事件，需要同步更新 SSE 消费方（当前客户端前端不在本仓库，文档与示例需明确向后兼容策略：默认不强制依赖 `progress`，`replace` 仅在已发生部分输出且需替换时发送）。
3. **工单粒度拆分的 API 兼容**：`ChatResponse.ticketNo` 同一 session 不同诉求可能返回不同工单号，需在 API 文档与 `docs/API/` 中说明；管理后台 `admin/index.html` 需确认按 ticket 展示不受影响。
4. **数据库部分唯一索引兼容性**：PostgreSQL 支持 `WHERE` 条件部分索引，但本地 H2（PostgreSQL mode）需验证兼容性；若 H2 不支持或语法差异大，唯一约束测试改用 Testcontainers PostgreSQL 或应用层 + 乐观锁方案。若本地无 Docker/JDK 环境限制测试，可先写应用层锁保证并在 CI（Ubuntu + Postgres service）验证 PG 索引迁移。
5. **每次变更同步文档**：完成各阶段后更新 `architecture.md`（状态机图、流式顺序、RAG 与配置矩阵）、`README.md`、`AGENTS.md`（关键不变量若有新增）及 `docs/API/` 下对应接口文档。
