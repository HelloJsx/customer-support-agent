# AGENTS.md

## Stack & entry points

- Spring Boot 3.5.16 / Java 21 / Maven (`pom.xml`), Spring Security (stateless API key + service key auth), LangChain4j 1.24, JPA + Flyway, H2 (local) / PostgreSQL + pgvector (docker), Redis / in-memory chat memory.
- Chat pipeline entry point: `AgentOrchestrator.chat()` (`src/main/java/com/support/agent/agent/`). Flow: `HybridIntentClassifier` -> ticket/message persistence -> specialist agent (`Knowledge` / `Order` / `Refund` / `Escalation`) -> `ReviewerAgent` -> trace + status update.
- Default Spring profile is `local` (`application.yml`), using in-memory H2 (`jdbc:h2:mem:customer_support`) and in-memory chat memory. `DataSeeder` seeds customers `CUST-001`/`CUST-002` and orders `ORD-2026001`..`ORD-2026005` (CUST-001) + `ORD-2026010` (CUST-002) on startup.
- API base path is `/api/v1` (`/chat`, `/tickets`, `/approvals`, `/knowledge`, `/evaluation`, orders), Swagger at `/swagger-ui.html`.

## Commands

- Run app locally (no external services): `mvn spring-boot:run`
- Run all tests: `mvn test`
- Single test: `mvn -Dtest=RuleBasedRouterTest test` (or `-Dtest=RefundApprovalFlowTest`)
- Docker stack: `docker compose up --build` (PostgreSQL+pgvector, Redis, app on `SPRING_PROFILES_ACTIVE=docker`; `.env` is read by Docker Compose, not Spring)
- Manual vector reindex (requires PostgreSQL + `AI_ENABLED=true` + `RAG_VECTOR_STORE=pgvector`): `POST /api/v1/knowledge/reindex`

There is no Maven wrapper, lint config, formatter, or CI workflow in this repo.

## Critical invariants

- **Sensitive operations never execute directly from an agent.** `RefundAgent`/`RefundService` only create a `RefundRequest` draft + `ApprovalRequest` (`PENDING_APPROVAL` / `PENDING`). Status changes (`refund=APPROVED`, `order=REFUNDING`, `ticket=RESOLVED`) happen only in `ApprovalService.decide()` on explicit approval; execution only advances later via the outbox/`RefundGateway`. Rejection sets refund `REJECTED` and ticket `IN_PROGRESS`. Preserve this when changing refund/order behavior. There is at most one open refund per order globally (`PENDING_APPROVAL` / `APPROVED` / `EXECUTING`), enforced by order row locking + the `refund_requests.open_order_key` unique index; duplicate drafts reuse the existing draft/approval and must surface its `message`. Partial refunds are allowed: `RefundService` validates the requested amount server-side against the remaining refundable amount, the approval payload locks amount/order/refundNo and `RefundApprovalHandler` fails closed on mismatch, and completed partial refunds move the order to `PARTIALLY_REFUNDED` until fully refunded.
- All customer-facing order/refund lookups must filter by `customerNo`; cross-customer access must return the same "not found" message (see `OrderService.requireOwnedOrder`, `RefundService.checkEligibility`).
- Spring Security is enabled by default (`SecurityConfig`, `app.security.*`). External API calls use `X-API-Key` or `Authorization: Bearer`, internal service calls use `X-Service-Key`; roles are `CUSTOMER`/`AGENT`/`ADMIN`/`SERVICE`. `CUSTOMER` keys bind to `customerNo` and `ClientAccessGuard` enforces ownership on chat/conversation/order controllers. Local profile seeds demo keys; docker profile has none by default (fail-closed). Keep new endpoints explicitly mapped in `SecurityConfig` and use `@PreAuthorize` for sensitive operations.
- Knowledge answers must include citations from `src/main/resources/knowledge/*.md`; `ReviewerAgent` appends a "transfer to human" notice when citations are empty and rewrites refund wording that claims execution ("已退款" etc.). Keep reviewer deterministic guards in sync with any new wording.
- Every pipeline step is recorded in `agent_traces` via `AgentTraceService`; preserve trace steps when adding agents/actions.

## AI is deterministic by default

- `AI_ENABLED=false` by default: no `ChatModel`/`EmbeddingModel` beans are created (`AiConfig` conditional on property), routing uses `RuleBasedRouter`, answers use templates, and knowledge search falls back to keyword/bigram scoring over markdown files. Tests and evaluation rely on this deterministic mode.
- Do not enable `AI_ENABLED=true` when running tests/evaluation unless intended: `EvaluationAcceptanceTest` asserts deterministic thresholds (intent >= 0.90, tools >= 0.90, approval guardrail == 1.0, facts/citation hit/clarification/multi-turn >= 0.90, citation faithfulness and unauthorized-commitment interception == 1.0, pass >= 0.90) over a dynamically loaded dataset; `ScriptedLlmEvaluationTest` covers LLM-mode evaluation with scripted models. Real LLM evaluation is isolated behind the `ai-evaluation` JUnit tag/profile and excluded from default `mvn test`.
- LLM failures fall back to templates (`LlmClient` returns `Optional.empty()`); Redis failures degrade memory to empty without failing requests (`RedisChatMemoryStore`). Vector search failures fall back to keyword search.

## Adding/changing behavior

- New intent: update `Intent`, `AgentOrchestrator.dispatch()` switch, `RuleBasedRouter` keywords/scoring, and relevant agent + prompts.
- New specialist agent: implement `SupportAgent`, register in `AgentOrchestrator`, emit `toolsUsed` strings in the format `toolName(...)` because evaluation matches expected tool names by prefix (`cases.jsonl` `expectedTool`).
- Evaluation dataset is `src/main/resources/evaluation/cases.jsonl` (35 cases, configurable via `app.evaluation.dataset` / `EVALUATION_DATASET`); one JSON object per line with optional `followUpMessages`, `expectedTurnIntents`, `expectedAnswerContains/NotContains`, `expectedCitationSources`, `expectCitations`, `expectClarification`, `expectRefusal`, `expectedLastOrderNo`, `category`, `referenceAnswer` fields. Tests assert size dynamically instead of hardcoding 25. Each case runs in its own conversation and cleans `eval-` rows plus chat memory/slots after the case; seeded orders are snapshotted/restored. Online failure samples are converted via `POST /api/v1/evaluation/cases/from-ticket/{ticketNo}` or `/cases/from-conversation/{conversationId}` (ADMIN/SERVICE only), masked by `EvaluationSanitizer` (phone/email/ID/bank card/customerNo; order numbers and amounts kept), persisted in `evaluation_feedback_cases` (Flyway V9) and loaded into the same evaluation run; one-click idempotent per source message. `EvaluationJudge` is optional and only enabled with `EVALUATION_LLM_JUDGE=true` and an available `ChatModel`; it receives citation snippets and `referenceAnswer`, and an unavailable judge is recorded as unscored rather than failing the case. Metrics whose denominator is zero are `null`, not 100%.
- Schema changes: Hibernate `ddl-auto: none`; add a new Flyway migration under `src/main/resources/db/migration/` (never edit `V1__init_schema.sql` once applied). `knowledge_embedding` is created by `PgVectorEmbeddingStore` (`createTable(true)`), not Flyway.
- Prompts (`src/main/resources/prompts/*.md`) and knowledge docs (`src/main/resources/knowledge/*.md`) are loaded once at startup by `PromptLoader` / `KnowledgeService`; restart the app after edits. Prompt keys are filenames without `.md` (e.g. `supervisor`, `refund`).
- `RefundService` rules: 7-day return window after `deliveredAt` for `DELIVERED` orders, `CANCELLED` and `REFUNDING` orders ineligible; duplicate open refunds on the same order reuse the existing draft (global order scope, not ticket scope). Eligibility checks use `noRollbackFor = BusinessException.class` so agent-level error handling can continue the transaction.
- Concurrency / schema invariants (Flyway V8): `conversations` has an optimistic `@Version`; `tickets.active_key` is a unique active-scope key per conversation/customer/domain (REFUND / ESCALATION / READONLY) maintained by entity callbacks; `refund_requests.open_order_key` is unique only while refund is open; child tables have FKs to `tickets` (and refunds to approvals), so delete children before parents (e.g. in evaluation cleanup). Conversation memory read-modify-write must go through `ConversationMemoryService`/`ConversationMemoryLock`; new async LLM tasks must use `AsyncContextPropagation.newVirtualThreadExecutor()` and wrap callables with `LlmUsageService.wrap(...)`. and `TraceSpans.wrapContext(...)` (Micrometer spans). External integrations sit behind anti-corruption interfaces: `RefundGateway` (`REFUND_GATEWAY`, default `MockRefundGateway`) and `LogisticsProvider` (`LOGISTICS_PROVIDER`, default `LocalLogisticsProvider`). Schema migrations now include V10 `operation_logs` and V11 `llm_usage.prompt_version/latency_ms`.
- External data (tool results, knowledge chunks, order business JSON) must be wrapped with `UntrustedData.wrap(...)` before being placed in LLM prompts; keep the `<untrusted_data>` boundary rules in the prompts. Tool execution in `ToolLoopService` must keep per-tool timeout and total call budget.

## Tests

- Tests use `@SpringBootTest(webEnvironment = NONE)` with `@ActiveProfiles("local")` (H2 + in-memory). No Docker/Redis/PostgreSQL/LLM is needed for `mvn test`.
- Integration test `RefundApprovalFlowTest` mutates the shared in-memory H2 database (commits changes), so avoid assertions that assume pristine seeded state across tests. Spring test contexts disable the refund outbox scheduler (`app.refund.outbox.enabled=false`) to avoid cross-context background polling races; tests that need outbox processing invoke `RefundOutboxProcessor` manually. New refund tests should use unique order numbers rather than seeded `ORD-202600x` orders.
- Real LLM evaluation is manual only: `AI_API_KEY=... mvn -Pai-evaluation -Dtest=AiEvaluationManualTest test` (excluded from default `mvn test` by the `ai-evaluation` JUnit tag).
