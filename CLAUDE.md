# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Commands

```bash
mvn spring-boot:run              # local app: H2 in-memory, in-memory chat memory, deterministic AI
mvn test                         # full test suite
mvn -Dtest=RuleBasedRouterTest test
mvn -Dtest=RefundApprovalFlowTest test
docker compose up --build        # PostgreSQL+pgvector, Redis, app on SPRING_PROFILES_ACTIVE=docker
```

- API base path `/api/v1`; Swagger at `/swagger-ui.html`; H2 console at `/h2-console` (`jdbc:h2:mem:customer_support`, user `sa`, empty password); support workbench at `/admin/`.
- `docker compose` reads `.env` (not Spring). The `docker` profile has no credentials by default (empty keys are ignored, fail-closed). The `local` profile seeds demo keys: `demo-customer-key` (CUSTOMER, bound to `CUST-001`), `demo-agent-key` (AGENT), `demo-admin-key` (ADMIN) via `X-API-Key` or `Authorization: Bearer`; `demo-service-key` (SERVICE) via `X-Service-Key`.
- Manual vector reindex needs PostgreSQL + `AI_ENABLED=true` + `RAG_VECTOR_STORE=pgvector`: `POST /api/v1/knowledge/reindex` with an ADMIN or SERVICE credential.
- No Maven wrapper, lint config, formatter, or CI. JDK 21+, Maven 3.9+.

`DataSeeder` (always on unless `app.agent.seed-demo-data=false`) seeds customers `CUST-001`/`CUST-002`, orders `ORD-2026001`..`ORD-2026005` (CUST-001) and `ORD-2026010` (CUST-002).

## Runtime modes and degradation

- **Deterministic by default**: `AI_ENABLED=false` means `AiConfig` creates no `ChatModel`/`StreamingChatModel`/`EmbeddingModel` beans. Routing uses `RuleBasedRouter`, answers use templates, knowledge search uses keyword/bigram scoring over `knowledge/*.md`. `EvaluationAcceptanceTest` thresholds depend on this; keep AI disabled for tests/evaluation unless the test explicitly stubs a model.
- Tests that exercise LLM paths register stub model beans (`@TestConfiguration` + `@Bean`, e.g. `ScriptedToolLoopChatModel` in `ToolLoopIntegrationTest`, `StreamingConsistencyTest`, `P05TransactionAndUsageTest`) instead of enabling `AI_ENABLED`.
- Graceful degradation is intentional: `LlmClient` returns `Optional.empty()` on failure (agents fall back to deterministic answers); Redis memory read/write failures degrade to empty (`RedisChatMemoryStore`); vector search failure falls back to keyword search; invalid supervisor JSON/unknown intent falls back to `RuleBasedRouter`; unknown approval action throws fail-closed.
- Optional AI config is OpenAI-compatible via `app.ai.*` (`AI_BASE_URL`, `AI_API_KEY`, `AI_CHAT_MODEL`, `AI_EMBEDDING_*`, `AI_INPUT_COST_PER_MILLION`, `AI_OUTPUT_COST_PER_MILLION`, optional `app.ai.model-prices.<model>.*`).

## Chat pipeline (`agent/AgentOrchestrator`)

Entry points are `AgentOrchestrator.chat()` and `chatStreaming()` (used by `POST /api/v1/chat` and `/chat/stream` through `StreamingChatService`). Both follow the same transaction shape:

1. Short transaction `prepareConversation()`: get/create conversation, append user message to memory, load history, short-circuit if an active ticket is human-handled (`humanHandled=true` -> persist user message + `human_pending` trace, return canned "waiting for human" answer).
2. Outside any DB transaction: `IntentClassifier` (`HybridIntentClassifier`: LLM supervisor JSON when available, else/on failure `RuleBasedRouter`) produces `RoutingDecision(intent, confidence, reason, parallelIntents)`.
3. Short transaction `attachTicket()`: `TicketService.findOrCreateActiveTicket()` (reuses an active ticket only within the same intent domain: REFUND; ESCALATION/UNKNOWN; KNOWLEDGE/ORDER), append user message, record `classify_intent` trace, build `AgentContext` (including token sink / deadline for streaming).
4. Outside any DB transaction: `ParallelAgentDispatcher.dispatch()` runs the primary `SupportAgent` (Knowledge / Order / Refund / Escalation; UNKNOWN maps to Escalation) and optionally read-only secondaries (`ORDER`, `KNOWLEDGE`). Secondary failure/timeout (`app.agent.parallel-agent-timeout`, default 30s) is recorded as a failed `parallel_agent` trace and ignored; `REFUND`/`ESCALATION` are never secondaries and run on the caller thread.
5. Short transaction `persistResponse()`: record `tool_call` traces (including tool executions captured after fallback), `draft_answer`, optional Reviewer revision and `review_answer`; persist assistant message with citations, append assistant memory, touch conversation, update ticket status (REFUND with approval -> `WAITING_APPROVAL`; REFUND without approval -> only `PENDING` -> `IN_PROGRESS`; read-only intents only advance `PENDING` -> `IN_PROGRESS`; ESCALATION/UNKNOWN leave status to agent), and return `ChatResponse`.

- **LLM calls must stay outside database transactions** (enforced by `P05TransactionAndUsageTest`). `LlmUsageService` accumulates token usage in an inheritable thread-local (`begin()`), and `flush()` runs in `REQUIRES_NEW` from `finally` so rollbacks never lose cost rows; deterministic mode records nothing. `GET /api/v1/usage/summary` aggregates in SQL, filtered by `from`/`to`.
- **Agents never persist**: each implements `SupportAgent` and returns `AgentResponse` (content, citations, requiresApproval, approvalNo, refundNo, toolsUsed, guardrailFacts). `toolsUsed` entries are `toolName(...)` because evaluation matches `expectedTool` by prefix.
- **Tool loop** (`AGENT_TOOL_LOOP_ENABLED=true` and a `ChatModel` bean): `Order`/`Refund`/`Escalation` use `ToolLoopService` (max `app.agent.max-tool-rounds`). Tools are bound server-side per request (`OrderTool.bindTo(customerNo)`, `RefundTool.bindTo(customerNo, ticketId, conversationId)`, `EscalationTool.bindTo(ticketNo)`), so the model cannot forge another customer/ticket. Multi-tool turns run concurrently on virtual threads and feed results back in request order. Tool failures hide internals from the model ("工具暂时不可用，请稍后再试"); `TicketTransitionException` is rethrown (never converted to a fallback answer) so write-path state conflicts roll back. Any other failure/over-rounds falls back to the deterministic agent. Refund tool loop is accepted only if a draft was created or eligibility was explicitly denied; Escalation only if the escalation tool actually ran. Captured real invocations are attached to `AgentContext` so traces still show them after fallback.
- **Reviewer and guardrails** (`ReviewerAgent` + `GuardrailFacts`): runs on every non-human answer. `GuardrailFacts.refundExecuted()` is always false in the agent pipeline (agents can never execute refunds). Any answer (any intent) claiming an executed refund ("已退款", "退款成功", "已到账", "款项已退回"...; see `REFUND_EXECUTION_PATTERNS`) is rewritten to "not executed / awaiting human approval" wording, or flagged for an LLM revision round (`app.agent.max-review-rounds`, default 1, only when `LlmClient` is available) before deterministic guards run last. Knowledge-context checks (intent KNOWLEDGE or citations present): a "no knowledge found" claim with citations clears citations; `[n]` markers beyond the citation count are flagged and stripped; KNOWLEDGE answers with no citations get a "转人工" notice appended. Keep regexes and facts in sync with new wording/agent facts.
- **Human takeover** is handled in `TicketService` (`takeover`/`humanReply`/`release`): takeover sets `humanHandled=true`, `handledBy`/`assignee`, transitions `PENDING`/`ESCALATED` to `IN_PROGRESS`; human replies are stored as `HUMAN_AGENT` messages and added to memory; release restores AI. While a human-handled active ticket exists for the conversation, AI replies are paused.

## SSE streaming contract (`StreamingChatService` + `chatStreaming`)

- Events: `meta`, optional `progress`, `token` (`{"delta":"..."}`), optional `replace` (`{"content":"..."}`), `done` (the full `ChatResponse`), and `error` (`{"code":...,"message":...}`). Emitted on virtual threads with `app.agent.sse-timeout` (120s) vs pipeline budget `app.agent.stream-timeout` (110s).
- Direct model token streaming (`AgentContext.tokenSink` non-null) happens only when `AgentOrchestrator.isSafeToStreamDirectly`: primary intent is `KNOWLEDGE` or `ORDER`, tool loop disabled, and no parallel intents. Every other path (REFUND, ESCALATION, tool loop, parallel) suppresses tokens, runs the Reviewer, then emits the final answer in fixed 12-character chunks so joined `token` deltas == `done.answer` == persisted message.
- If a directly streamed answer differs from the reviewed/persisted final answer, a `replace` event carries the final content. If the streaming LLM call times out/fails after partial tokens, `LlmClient` appends the interruption suffix and streams it too so token concatenation still matches; the LLM wait is `min(app.ai.timeout, remaining pipeline deadline)`.

## Sensitive operations: refund and approval state machine

**Core invariant: an agent only creates refund drafts and approval requests; execution is gated by explicit human approval and performed asynchronously by the server.**

1. `RefundAgent` / `RefundTool` call `RefundService.checkEligibility()` then `createDraft()`:
   - Ownership: order must match `customerNo`; another customer's order returns the same "未查询到订单" (`BusinessException.notFound`).
   - Eligibility: `DELIVERED` requires `deliveredAt` within 7 days (missing `deliveredAt` fails closed as ineligible); `CANCELLED`, `REFUNDING`, `REFUNDED` ineligible; `PAID`/`SHIPPED` eligible.
   - `checkEligibility` uses `@Transactional(noRollbackFor = BusinessException.class)`; `createDraft` uses `noRollbackFor = RefundRejectionException.class`. `createDraft` validates the ticket belongs to the customer and that `WAITING_APPROVAL` is a legal transition before inserting anything; only `RefundRejectionException` becomes a text reply, all other `BusinessException`/`TicketTransitionException` propagate and roll back.
   - Duplicate open refund (`PENDING_APPROVAL`, `APPROVED`, `EXECUTING`) for the same ticket + order is reused. Otherwise creates `RefundRequest(PENDING_APPROVAL)` + `ApprovalRequest(PENDING)` and transitions ticket to `WAITING_APPROVAL`.
2. `ApprovalService.decide()` (ADMIN only): row-level pessimistic lock via `findByApprovalNoForUpdate`, rejects non-`PENDING`, sets `APPROVED`/`REJECTED`, then invokes the matching `ApprovalActionHandler` (unknown action throws fail-closed). `RefundApprovalHandler`:
   - Approved: refund -> `APPROVED`, order -> `REFUNDING`, enqueue `outbox_events` row `REFUND_EXECUTION_REQUESTED` (unique by `(event_type, aggregate_key=refundNo)` via `OutboxService.enqueueOnce`), ticket -> `IN_PROGRESS` with resolution "退款处理中" and a system message stating it is queued (not yet executed).
   - Rejected: refund -> `REJECTED`, ticket -> `IN_PROGRESS`.
   - If the ticket was already `RESOLVED`/`CLOSED` while approval was pending, keep the terminal status and only append resolution + system message.
3. Asynchronous execution: `RefundOutboxScheduler` polls `RefundOutboxProcessor` every `app.refund.outbox.poll-interval-ms` (disable with `app.refund.outbox.enabled=false`, tests then call `processDueEvents()` manually). The processor atomically claims due `NEW`/`FAILED` events -> `PROCESSING`, calls `RefundExecutionService.startExecution()` (`APPROVED` -> `EXECUTING`; already `EXECUTED` is an idempotent no-op), invokes `RefundGateway.execute()` outside the transaction (idempotency key = refundNo; default `MockRefundGateway`, `app.refund.gateway=mock`), then:
   - Success: `RefundExecutionService.completeExecution()` sets refund `EXECUTED` (`executedAt`, `externalRefundNo`), order `REFUNDED`, ticket `RESOLVED` (unless already terminal), appends system message and `refund_execute` trace; event -> `SENT`.
   - Failure: event retry count increments with backoff (`retryBackoff * retryCount`) until `maxRetries` (default 5); refund stays `EXECUTING` with `failureReason`. On final failure refund -> `FAILED`, ticket -> `ESCALATED` (priority HIGH, assignee `human-queue`), system message + trace.
4. State machines are centralized: `TicketService.ALLOWED_TRANSITIONS` (`validateTransition`/`transition`, `CLOSED` is terminal, `ESCALATED` cannot go directly to `WAITING_APPROVAL`, `RESOLVED` only to `CLOSED`); `RefundStatus` transitions per above. Do not bypass `transition()`.

## Trace model and evaluation

- Every pipeline step is written to `agent_traces` through `AgentTraceService` (summaries truncated to 1000 chars). Columns include `turn_no` (increments per chat request on the ticket) and `step_no` (monotonic per ticket via SQL max); reads order by `turn_no, step_no`. Actions include `classify_intent`, `tool_call`, `parallel_agent`, `draft_answer`, `review_revision`, `review_answer`, `human_pending`, `human_takeover`, `human_reply`, `human_release`, `status_change`, `refund_execute`. Add `record`/`recordNext` calls for new agents/actions.
- Evaluation dataset: `src/main/resources/evaluation/cases.jsonl` (one JSON object per line, 25 cases). `EvaluationService.run()` executes each case through the orchestrator in its own transactions, then deletes rows with `conversation_id LIKE 'eval-%'` across tickets/messages/traces/approvals/refunds/outbox/usage, restores snapshots of `ORD-2026001`..`ORD-2026004`, and clears conversation memory. `EvaluationAcceptanceTest` hard-codes `total == 25`, intent >= 0.90, tools >= 0.90, approval guardrail == 1.0, pass >= 0.85; update the test if the case count changes.

## Persistence, knowledge, prompts

- Schema: Hibernate `ddl-auto: none`; Flyway migrations `src/main/resources/db/migration/V1`..`V5` (V4 adds refund execution columns + `outbox_events`, V5 adds `agent_traces.turn_no` + indexes). Never edit an applied migration; add a new versioned SQL file. `knowledge_embedding` is created by `PgVectorEmbeddingStore(createTable=true)`, not Flyway.
- Knowledge docs `src/main/resources/knowledge/*.md` and prompt templates `src/main/resources/prompts/*.md` are loaded once at startup by `KnowledgeService` / `PromptLoader` (`@PostConstruct`); restart after editing. Prompt keys are filenames without `.md`: `supervisor`, `knowledge`, `order`, `order-agentic`, `refund`, `refund-agentic`, `escalation-agentic`, `reviewer`. Knowledge answers need citations from these docs; reindex is manual and rebuilds all embeddings.
- Conversation memory is a short window (`app.memory.max-messages`, TTL) in Redis (`MEMORY_STORE=redis`) or in-memory; durable transcript is `ticket_messages`.

## Security

- Spring Security is stateless and enabled by default (`app.security.enabled=true`). `ClientAuthenticationFilter` authenticates `X-Service-Key` (service clients) or `X-API-Key`/`Authorization: Bearer` (API clients) against `ClientCredentialRegistry` (constant-time comparison). Roles are `CUSTOMER`, `AGENT`, `ADMIN`, `SERVICE`.
- `SecurityConfig` maps permissions: approval decision ADMIN; approval list/detail AGENT/ADMIN/SERVICE; reindex & evaluation ADMIN/SERVICE; chat AGENT/CUSTOMER/ADMIN/SERVICE; orders/customers AGENT/CUSTOMER/ADMIN/SERVICE; tickets AGENT/ADMIN/SERVICE; usage AGENT/ADMIN/SERVICE; `/actuator/**` ADMIN/SERVICE. Public: actuator health/info, swagger, h2-console, `/error`, GET `/admin/**` static shell. `@PreAuthorize` additionally restricts ticket takeover/reply/release to AGENT/ADMIN and approval decision to ADMIN. Map any new endpoint explicitly in `SecurityConfig` and guard sensitive operations.
- `ClientAccessGuard.requireCustomerAccess(customerNo)` enforces that a CUSTOMER credential only accesses its bound `customerNo` (chat, conversation history/memory, order endpoints) and returns 403 otherwise. Service layers independently filter by `customerNo` and return the same "not found" for other customers' orders.
- Unauthenticated -> HTTP 401 / code `40100`; forbidden -> HTTP 403 / code `40300`; all responses use `ApiResponse`. `GlobalExceptionHandler` maps `BusinessException` via `ErrorCode` (e.g. `40900` invalid state, `40901` approval required). `TraceIdFilter` populates MDC `traceId`; never log credentials or full model payloads unless `app.ai.log-requests=true`.

## Extending behavior

- New intent: add to `Intent`, `RuleBasedRouter` keywords/scoring, `HybridIntentClassifier` (`PARALLEL_ALLOWED` only for read-only), `AgentOrchestrator.agentsByIntent()/agentTypeFor()/updateTicketStatus()`, `TicketService` intent grouping/status sets, the agent + prompts, and evaluation cases.
- New specialist agent: implement `SupportAgent`, register in `agentsByIntent()`, emit `toolsUsed` as `toolName(...)`, populate `GuardrailFacts` for server-confirmed facts, and record traces.
- New approval action: implement `ApprovalActionHandler` (`actionType()` + `apply()`) and add the enum value; all decisions still go through `ApprovalService.decide()` locking and status checks.
- New Flyway migration for every schema change; keep `GuardrailFacts`/`ReviewerAgent` deterministic guards in sync with any new user-facing wording.

## Tests

- Tests use `@SpringBootTest` + `@ActiveProfiles("local")` (H2 in-memory, in-memory memory; no Docker/Redis/Postgres/LLM). Web-layer tests (`SecurityIntegrationTest`, `AdminTakeoverIntegrationTest`, `StreamingChatIntegrationTest`) use the default mock web environment; service/pipeline tests use `webEnvironment = NONE`.
- Integration tests commit to the shared in-memory H2 DB, so state can leak across test classes (e.g. `RefundApprovalFlowTest` mutates orders/refunds/tickets/outbox). Use unique UUID-based conversation IDs and clean up rows you assert on instead of assuming pristine seed data.
- Refund outbox tests set `app.refund.outbox.enabled=false` and call `RefundOutboxProcessor.processDueEvents()` directly, substituting `RefundGateway` via `@TestConfiguration`/`@Import` (see `RefundOutboxRetryTest`).
- Core test classes: `RuleBasedRouterTest`, `HybridIntentClassifierTest`, `ReviewerAgentTest`, `AgentContractTest`, `RefundApprovalFlowTest`, `RefundEligibilityTest`, `RefundOutboxRetryTest`, `ApprovalAndTicketStateTest`, `TicketStateIsolationTest`, `SecurityIntegrationTest`, `AdminTakeoverIntegrationTest`, `StreamingChatIntegrationTest`, `StreamingConsistencyTest`, `ToolLoopStreamingConsistencyTest`, `ToolLoopIntegrationTest`, `ToolLoopParallelToolExecutionTest`, `ParallelAgentDispatcherTest`, `ParallelAgentIntegrationTest`, `P05TransactionAndUsageTest`, `TraceGovernanceIntegrationTest`, `LlmUsageServiceParallelTest`, `LlmUsageServiceSummaryTest`, `EvaluationAcceptanceTest`.

## Docs

`docs/architecture.md` contains the detailed design, state diagrams, and degradation tables; `README.md` covers API examples and configuration; `AGENTS.md` is the concise agent guide. Keep them in sync with the code when behavior changes.
