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
└── evaluation/     # 35 条固定评估用例（含多轮、事实/引用/拒答、护栏与注入对抗期望）

src/test/java         # 路由单测、退款审批集成测试、评估与脚本化 LLM 评测回归测试
docs/                 # 架构说明、决策轨迹示例
```

## 4. 快速开始

### 4.1 本地零依赖启动（H2 + 内存记忆）

要求：**JDK 21+**（编译目标为 21）、Maven 3.9+。推荐使用仓库自带的 Maven Wrapper（Linux/macOS：`./mvnw`，Windows：`mvnw.cmd`；首次运行会下载 Maven 3.9.16），Enforcer 会在 `validate` 阶段校验 JDK >= 21、Maven >= 3.9；CI 配置见 `.github/workflows/ci.yml`（push / PR 时执行 `bash ./mvnw -B -ntp verify`）。

```bash
./mvnw spring-boot:run
# Windows: mvnw.cmd spring-boot:run
```

- API：<http://localhost:8090>
- Swagger：<http://localhost:8090/swagger-ui.html>
- H2 Console：<http://localhost:8090/h2-console>
  - JDBC URL：`jdbc:h2:mem:customer_support`
  - 用户名：`sa`，密码留空

首次启动会自动建表并写入演示数据（客户 `CUST-001` 与 5 个订单）。

本地 `local` profile 默认启用鉴权，并内置以下演示凭证（可通过环境变量覆盖）：

| 身份 | 认证方式 | 本地演示账号/凭证 |
|------|----------|-------------------|
| 客户 `CUST-001` / `CUST-002` | `POST /api/v1/auth/customer/login`（`customerNo` + 密码）签发 JWT | 密码 `demo123456` |
| 客服 Agent | `POST /api/v1/auth/staff/login` 签发 JWT；或可选集成 API Key | 账号 `staff-agent` / 密码 `demo123456`；Key `demo-agent-key` |
| 管理员 | `POST /api/v1/auth/staff/login` 签发 JWT；或可选集成 API Key | 账号 `staff-admin` / 密码 `demo123456`；Key `demo-admin-key` |
| 内部服务 | `X-Service-Key` | `demo-service-key` |

客户身份只从 `Authorization: Bearer <customer token>` 解析；请求体/查询参数里的 `customerNo` 对客户令牌无效。员工 token 与客户 token 使用不同签名密钥、`aud` 与角色集合，不能互相冒用。`CUSTOMER_API_KEY` 已移除；`AGENT`/`ADMIN` 静态 Key 仅保留为可配置的集成凭证，管理后台默认使用员工登录令牌。

支持可插拔 SSO：设置 `CUSTOMER_AUTH_MODE=sso|both`、`STAFF_AUTH_MODE=sso|both`，并配置 `SSO_ISSUER_URI`、`SSO_JWKS_URI`、`SSO_CUSTOMER_AUDIENCE`、`SSO_STAFF_AUDIENCE` 等，即可校验外部 SSO 签发的 JWT（客户可用 `customer_no` claim 或 `customer_identity_bindings` 映射，员工角色由 IdP roles/groups claim 映射为 `AGENT`/`ADMIN`）。

> 本地仅用于演示。`docker` profile 默认不内置任何密钥，需在 `.env` 中配置 `CUSTOMER_TOKEN_SECRET`、`STAFF_TOKEN_SECRET`、`AGENT_API_KEY`、`ADMIN_API_KEY`、`SERVICE_API_KEY`（或 SSO 相关变量），未配置的凭证会被忽略（默认拒绝）。本地排障可临时设置 `SECURITY_ENABLED=false` 关闭鉴权。

### 4.2 Docker 一键启动（PostgreSQL + pgvector + Redis）

```bash
cp .env.example .env      # 可选：填入 AI_API_KEY
docker compose up --build
```

- 应用：<http://localhost:8090>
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
curl -X POST http://localhost:8090/api/v1/knowledge/reindex \
  -H 'X-Service-Key: demo-service-key'
```

## 5. API 示例

所有业务接口默认要求认证：客户与员工使用登录签发的 JWT（或 SSO token）通过 `Authorization: Bearer <token>` 访问；`AGENT`/`ADMIN` 可选用 `X-API-Key` 集成凭证；内部服务间调用使用 `X-Service-Key`。未认证返回 HTTP 401 + 业务码 `40100`，无权限返回 HTTP 403 + 业务码 `40300`。`/api/v1/auth/customer/login`、`/api/v1/auth/staff/login`、`/actuator/health`、`/actuator/info`、Swagger 文档与本地 H2 Console 保持公开。

角色权限约定：

| 角色 | 权限 |
|------|------|
| `CUSTOMER` | 令牌绑定的 `customerNo` 对话、会话消息/记忆、查询本客户订单、只读查询自有工单与审批（`/tickets/my`、`/approvals/my` 及受归属校验的列表/详情）；请求体/查询参数 `customerNo` 被忽略 |
| `AGENT` | 客户侧能力 + 工单列表/详情/创建/状态流转、审批单查询、知识检索 |
| `ADMIN` | 全部管理能力，包括审批决策、知识重建索引、评估回归 |
| `SERVICE` | 服务间调用：对话、订单、工单、知识检索/重建索引、评估；不能做审批决策 |

### 5.0 登录获取令牌

客户登录（`CUST-001` / `CUST-002`，默认密码 `demo123456`）：

```bash
curl -s -X POST http://localhost:8090/api/v1/auth/customer/login \
  -H 'Content-Type: application/json' \
  -d '{"customerNo":"CUST-001","password":"demo123456"}'
# 记下 data.accessToken，后续客户接口使用 -H "Authorization: Bearer $CUSTOMER_TOKEN"
```

员工登录（`staff-agent` / `staff-admin`，默认密码 `demo123456`）：

```bash
curl -s -X POST http://localhost:8090/api/v1/auth/staff/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"staff-agent","password":"demo123456"}'
curl -s http://localhost:8090/api/v1/auth/staff/me -H "Authorization: Bearer $STAFF_TOKEN"
```

### 5.1 多轮对话

```bash
curl -s -X POST http://localhost:8090/api/v1/chat \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -d '{"message":"我的订单 ORD-2026001 到哪了？"}'
```

返回包含 `conversationId`、`ticketNo`、`intent`、`answer`、`citations`、`toolsUsed` 与 `trace`。后续对话带上 `conversationId` 即可延续记忆；请求可附带 `clientMessageId`，同一客户重复提交相同 ID 只产生一个业务轮次并返回原响应（首轮无 `conversationId` 的重复请求返回原会话），相同 ID 对应不同消息内容或显式不同会话会返回 400。同一会话的请求按到达顺序串行处理，后发起但较晚返回的旧响应不会覆盖新的订单槽位。

### 5.2 退款（触发人工审批）

```bash
curl -s -X POST http://localhost:8090/api/v1/chat \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -d '{"message":"我要退款，订单 ORD-2026001"}'
```

响应中 `requiresApproval=true`，并返回 `approvalNo`。审批列表与决策：

```bash
curl -s 'http://localhost:8090/api/v1/approvals?status=PENDING' \
  -H 'X-API-Key: demo-agent-key'

curl -s -X POST http://localhost:8090/api/v1/approvals/{approvalNo}/decision \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: demo-admin-key' \
  -d '{"approved":true,"decidedBy":"admin","comment":"符合 7 天无理由退货"}'
```

审批通过后：退款单变为 `APPROVED`、订单变为 `REFUNDING`、工单变为 `RESOLVED` 并写入系统消息。

### 5.3 工单与轨迹

```bash
curl -s 'http://localhost:8090/api/v1/tickets?status=WAITING_APPROVAL' \
  -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8090/api/v1/tickets/{ticketNo} -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8090/api/v1/tickets/{ticketNo}/traces -H 'X-API-Key: demo-agent-key'
curl -s http://localhost:8090/api/v1/tickets/stats -H 'X-API-Key: demo-agent-key'
```

### 5.4 知识库检索

```bash
curl -s -X POST http://localhost:8090/api/v1/knowledge/search \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -d '{"query":"退款多久到账？","topK":3}'
```

检索按 Markdown 标题层级切 chunk（引用携带 `headingPath` / `chunkIndex`）；关键词检索使用 BM25 + IDF、停用词过滤与绝对最低分阈值；`AI_ENABLED=true` 且启用向量库时同时运行向量召回与 BM25，并用 RRF 融合去重；每篇文档最多返回 `app.rag.max-chunks-per-document` 段。运行时检索基于数据库 `knowledge_documents` 中 `PUBLISHED` 文档（启动时从 classpath `knowledge/*.md` 补齐缺失种子）。发布/下架在事务提交后刷新本实例索引并广播刷新信号；多实例部署（`EVENT_BUS=redis`）下其他实例收到信号后按数据库指纹重载，并以 `KNOWLEDGE_REFRESH_CHECK_INTERVAL_MS`（默认 30s）定时对账兜底漏消息。知识回答只保留正文 `[n]` 实际引用的 citation，越界编号会被剔除；模型回答“知识库暂无相关说明”时引用清空。

知识文档可在开头使用 YAML 风格 front matter 声明版本元数据：`policy_key`（政策族）、`version`（业务版本号）、`effective_from` / `effective_to`（生效起止日期，左闭右开，按 `Asia/Shanghai` 零点）、`priority`（同窗口冲突优先级）。检索时先取参考时间（查询中显式 `YYYY年` / `YYYY年M月` / `YYYY年M月D日` / `YYYY-MM-DD` 按该日期，否则当前时间），只保留生效文档，同一 `policy_key` 族内按 `priority` → `effective_from` → `version` → `docKey` 仲裁出唯一胜出版本后再做 BM25 / 向量召回（向量结果按活动 chunk 后过滤）；默认即“最新生效版”。无 front matter 的文档默认为独立族、长期有效，既有 4 篇种子文档保持不变。

知识库运营接口（仅 `ADMIN` 可写，`AGENT` / `ADMIN` / `SERVICE` 可读/预览）：

```bash
# 新增草稿 / 编辑草稿
curl -s -X POST http://localhost:8090/api/v1/knowledge/documents \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-admin-key' \
  -d '{"docKey":"vip-policy.md","title":"会员政策","contentMd":"# 会员政策\n\n## 权益\n\n会员可享受专属权益。"}'
curl -s -X PUT http://localhost:8090/api/v1/knowledge/documents/vip-policy.md \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-admin-key' \
  -d '{"title":"会员政策 V2","contentMd":"# 会员政策\n\n## 权益\n\n会员可享受升级后的专属权益。"}'

# 发布（立即生效，无需重启）/ 下架
curl -s -X POST http://localhost:8090/api/v1/knowledge/documents/vip-policy.md/publish \
  -H 'X-API-Key: demo-admin-key'
curl -s -X POST http://localhost:8090/api/v1/knowledge/documents/vip-policy.md/archive \
  -H 'X-API-Key: demo-admin-key'

# 预览草稿检索效果（不改变在线索引）
curl -s -X POST http://localhost:8090/api/v1/knowledge/documents/vip-policy.md/preview \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-agent-key' \
  -d '{"query":"会员专属权益","topK":3}'
```

`POST /api/v1/knowledge/reindex` 采用原子批次切换：先生成全部新 embedding 并以新 `indexBatch` 写入向量库，成功后切换 `knowledge_index_state.active_batch` 再清理旧批次；任一阶段失败都会保留旧索引。未启用 `AI_ENABLED=true`（docker 默认 `RAG_VECTOR_STORE=pgvector` 时尤其注意）会返回明确的配置错误并提示自动使用 BM25。

### 5.5 评估

```bash
curl -s -X POST http://localhost:8090/api/v1/evaluation/run \
  -H 'X-API-Key: demo-admin-key'
```

返回意图准确率、工具调用率、审批护栏通过率、回答关键事实准确率、引用命中率、引用忠实度、未授权承诺拦截率、澄清/拒答/转人工准确率、多轮槽位继承准确率、整体通过率与逐条明细（某指标无样本时返回 `null` 而非伪 100%）；`metadata` 包含运行模式（`deterministic` / `llm`）、模型名、Prompt 版本、知识库版本、数据集路径/条数/内容哈希（`datasetVersion`）、回流用例数（`feedbackCaseCount`）与向量检索是否启用。

评估数据集默认 `classpath:evaluation/cases.jsonl`（当前 35 条，含 4 条多轮槽位承接用例、时效数字事实、越权/注入对抗与护栏措辞用例），可用 `EVALUATION_DATASET` 覆盖，不再硬编码 25 条。写入式评估默认关闭（`app.evaluation.write-enabled=false`，`local` 与 `ai-evaluation` profile 默认开启，业务环境需显式配置 `EVALUATION_WRITE_ENABLED=true`），并发运行会被拒绝。每次运行生成随机 runId，用例在 `eval-run-<runId>-...` 独立会话中、基于本轮创建的合成订单（`ORD-EV...`，数据集中的订单号仅在内存中映射）执行；每条 case 后清理该会话，运行结束只清理由本轮登记的前缀数据与合成订单，不会改写或删除业务订单、在途退款或 `eval-...` 命名的既有会话。

线上失败案例可一键回流为评估用例（仅 `ADMIN` / `SERVICE`），脱敏后持久化到 `evaluation_feedback_cases` 表，并在后续评估运行中与 JSONL 数据集一起执行：

```bash
# 由工单转化（优先取最近一条人工纠偏回复 HUMAN_AGENT，否则按投诉样本处理）
curl -s -X POST http://localhost:8090/api/v1/evaluation/cases/from-ticket/T20261228-123456 \
  -H 'X-API-Key: demo-admin-key'
# 由会话转化（可带可选 JSON 覆盖 expectedIntent / expectedTool / expectApproval / expectedAnswerContains 等）
curl -s -X POST http://localhost:8090/api/v1/evaluation/cases/from-conversation/<conversationId> \
  -H 'X-API-Key: demo-admin-key' -H 'Content-Type: application/json' \
  -d '{"sourceType":"THUMBS_DOWN","expectedIntent":"ORDER","expectedTool":"queryOrder"}'
# 查看 / 删除回流用例
curl -s http://localhost:8090/api/v1/evaluation/cases -H 'X-API-Key: demo-admin-key'
curl -s -X DELETE http://localhost:8090/api/v1/evaluation/cases/FB-XXXXXXXXXX -H 'X-API-Key: demo-admin-key'
```

回流时 `EvaluationSanitizer` 会脱敏手机号、邮箱、身份证号、银行卡号与客户编号（保留订单号、金额等回归所需业务事实）；同一来源消息重复转化幂等返回已有用例。确定性模式默认不启用 LLM-as-judge；开启 AI 后可设置 `EVALUATION_LLM_JUDGE=true` 启用 LLM 裁判（裁判输入包含引用片段与 `referenceAnswer` 供忠实度校验，裁判不可用时记为未评分而非直接判用例失败）。独立 `ai-evaluation` profile（`application-ai-evaluation.yml`，默认开启 AI、工具循环与裁判）用于真实 LLM 离线评测，可用测试标签手动运行，不影响默认 `mvn test`：

```bash
AI_API_KEY=sk-... AGENT_TOOL_LOOP_ENABLED=true mvn -Pai-evaluation -Dtest=AiEvaluationManualTest test
```

### 5.6 流式输出（SSE）

```bash
curl -N -X POST http://localhost:8090/api/v1/chat/stream \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -d '{"message":"我的订单 ORD-2026001 到哪了？"}'
```

事件序列：`meta`（会话/工单/意图）→ 多个 `token`（`{"delta":"..."}`）→ `done`（完整 `ChatResponse`）；异常时返回 `error` 事件。配置 `AI_ENABLED=true` 且模型支持流式时逐 token 输出，确定性模式下按模板答案分段输出，事件格式一致。认证、客户隔离、按客户限流/并发控制与同步 `/api/v1/chat` 相同；限流/并发超限在建立 SSE 前直接返回 HTTP 429 JSON（`42900` / `42901`）。

### 5.7 工单处理与人工接管（管理后台 API）

管理后台前端由独立 Vue 项目提供（本项目不再内置静态前端页面，CORS 已允许 `http://localhost:3000` 与 `http://localhost:5173`）。前端通过 `POST /api/v1/auth/staff/login` 获取员工 JWT（`staff-agent` / `staff-admin`，默认密码 `demo123456`），随后携带 `Authorization: Bearer <token>` 调用工单、审批与评测等接口；`AGENT` 角色无法调用管理员专属接口，后端按角色校验。

对应接口（`AGENT` / `ADMIN`，服务密钥不可调用接管/回复）：

```bash
curl -X POST http://localhost:8090/api/v1/tickets/{ticketNo}/takeover -H 'X-API-Key: demo-agent-key'
curl -X POST http://localhost:8090/api/v1/tickets/{ticketNo}/messages \
  -H 'Content-Type: application/json' -H 'X-API-Key: demo-agent-key' \
  -d '{"content":"您好，人工客服正在为您处理。"}'
curl -X POST http://localhost:8090/api/v1/tickets/{ticketNo}/release -H 'X-API-Key: demo-agent-key'
```

接管后工单 `humanHandled=true`、`assignee/handledBy` 记录当前客服，客户继续发消息时 AI 暂停自动回复（仅落库并提示等待人工），人工回复以 `HUMAN_AGENT` 角色写入会话并同步记忆。点击“交还 AI”后恢复自动处理；管理员可调用 `POST /api/v1/tickets/{ticketNo}/force-release`（或直接调用 `release`）强制释放他人接管的工单。接管空闲超过 `AGENT_TAKEOVER_TIMEOUT`（默认 `30m`，`0` 禁用）会在定时巡检或下一条客户消息时自动交还 AI 并写入系统消息。

客户侧无需再发消息即可实时收到人工回复、审批结果与退款执行系统消息：

```bash
# SSE 订阅（先收到 connected 事件，后续推 message 事件，data 为 MessageView JSON）
curl -N http://localhost:8090/api/v1/chat/{conversationId}/events -H "Authorization: Bearer $CUSTOMER_TOKEN"

# 断线重连补偿：按消息游标或时间增量拉取
curl -s 'http://localhost:8090/api/v1/chat/{conversationId}/messages?afterId={messageId}&limit=100' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN"
curl -s 'http://localhost:8090/api/v1/chat/{conversationId}/messages?since=2026-01-01T00:00:00Z' \
  -H "Authorization: Bearer $CUSTOMER_TOKEN"

# 客户查询自身工单与审批进度
curl -s 'http://localhost:8090/api/v1/tickets/my?size=20' -H "Authorization: Bearer $CUSTOMER_TOKEN"
curl -s http://localhost:8090/api/v1/tickets/my/{ticketNo} -H "Authorization: Bearer $CUSTOMER_TOKEN"
curl -s 'http://localhost:8090/api/v1/approvals/my?size=20' -H "Authorization: Bearer $CUSTOMER_TOKEN"
curl -s http://localhost:8090/api/v1/approvals/my/{approvalNo} -H "Authorization: Bearer $CUSTOMER_TOKEN"
```

### 5.8 Token 与成本统计

```bash
curl -s 'http://localhost:8090/api/v1/usage/summary' -H 'X-API-Key: demo-agent-key'
curl -s 'http://localhost:8090/api/v1/usage/summary?from=2026-01-01T00:00:00Z&to=2026-12-31T23:59:59Z' \
  -H 'X-API-Key: demo-admin-key'
```

返回调用次数、输入/输出/总 token、预估成本，以及按 Agent、按模型分组统计。单价通过环境变量 `AI_INPUT_COST_PER_MILLION`、`AI_OUTPUT_COST_PER_MILLION` 配置（每百万 token 价格，默认 0）；确定性模式不产生用量记录。LLM 调用（Supervisor、Knowledge/Order 润色、工具循环、并行 Agent、Reviewer 修正）的 token 用量在请求结束时写入 `llm_usage` 表，并记录当时的 Prompt 版本哈希（`prompt_version`）与模型调用耗时（`latency_ms`，Flyway V11）。用量上下文使用显式请求级 collector（`LlmUsageService.wrap`）传递到并行 Agent / 工具虚拟线程，并在 `flush` 后关闭，超时晚到的任务不会污染下一个请求。

### 5.8.1 链路追踪与可观测性

- 接入 Micrometer Tracing + OpenTelemetry（`micrometer-tracing-bridge-otel`），默认采样率 `TRACING_SAMPLING_PROBABILITY=1.0`；span 在进程内记录，设置 `OTEL_TRACING_EXPORT_ENABLED=true` 并提供 `MANAGEMENT_OTLP_TRACING_ENDPOINT` 后通过 OTLP 导出（默认关闭导出，离线测试无外部依赖）。
- 主要 span：`agent.dispatch`、`llm.complete`、`llm.stream`、`llm.tool_loop`、`tool.execute`、`knowledge.vector_search`、`logistics.query`、`refund.gateway_execute`；标签包含 Agent/模型/Prompt 版本/token 数/工具名/检索结果数/网关状态等，便于在 Jaeger/Tempo 等后端定位延迟与失败。
- 并行 Agent、工具循环与 SSE 虚拟线程除 MDC `traceId` 与 `SecurityContext` 外，额外通过 `TraceSpans.wrapContext` 传递当前 trace 上下文，跨线程 span 保持父子关系。

### 5.9 工具循环扩展与并行调度

- 工具循环覆盖 `Order` / `Refund` / `Escalation`（统一由 `AGENT_TOOL_LOOP_ENABLED=true` 开启）：工具对象按请求在服务端绑定 `customerNo` / 工单 / 会话，模型无法伪造他人身份；退款工具只创建草稿与审批单，绝不直接执行退款；Escalation 未真正调用升级工具时自动回退确定性逻辑。流式对话中工具循环按工具推送静态 `progress` 进度（不暴露工具名/参数/结果）；ORDER 意图在配置 `StreamingChatModel` 时以流式模型执行工具循环并推送最终答案 token（Reviewer 改写时发 `replace`），REFUND/ESCALATION 仍在审查后分段输出。
- 工具调用统一在共享虚拟线程执行器上运行，自动通过 `AsyncContextPropagation` 传递 MDC `traceId` 与 `SecurityContext`，并显式传递 LLM 用量上下文与 trace 上下文（`TraceSpans.wrapContext`）；单次工具超时由 `AGENT_TOOL_TIMEOUT`（默认 `10s`）控制，同一轮多工具共享该轮截止时间并保持请求顺序回填，单个请求的工具调用总数由 `AGENT_MAX_TOOL_CALLS`（默认 `16`，含超轮次）限制，超时/超限返回统一脱敏提示或直接回退确定性回答。工具输出、知识片段与订单业务数据统一用 `<untrusted_data>...</untrusted_data>` 边界包裹并转义伪造边界标签，Prompt 明确要求忽略其中的任何指令。
- 混合问题（如同时询问订单进度与退货政策）可并行调度只读专家 `ORDER` / `KNOWLEDGE`，主意图仍决定工单意图与审批护栏；`REFUND` / `ESCALATION` 永不作为并行副意图，写操作保持调用线程事务语义。响应按主意图优先合并答案、引用与 `toolsUsed`，对重复段落去重，未命中知识库（无引用且为“暂无资料”话术）的 `KNOWLEDGE` 副回复不拼接到主答案；参与本轮的有效意图集合会传给 Reviewer，使知识引用护栏覆盖并行副意图。轨迹记录 `parallel_agent` 与各 Agent 的 `tool_call`。可通过 `AGENT_PARALLEL_ENABLED`（默认 `true`）关闭，副 Agent 失败或超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）时自动降级为主回复。

### 5.10 并发、幂等与数据约束

- **退款防重**：`RefundService.createDraft` 以订单号为全局维度查重（不再按 `ticketId`），同一订单在 `PENDING_APPROVAL` / `APPROVED` / `EXECUTING` 状态最多存在一条在途退款单；通过订单行悲观锁串行化并发建草稿，并由 `refund_requests.open_order_key` 唯一索引兜底（`REJECTED` / `EXECUTED` / `FAILED` 时自动释放，可再次申请）。重复申请返回已有草稿与审批单号，`RefundAgent` 会透传 service 的“已有退款申请”提示。
- **活跃工单约束**：`tickets.active_key` 按“会话 + 客户 + 业务域（REFUND / ESCALATION / READONLY）”唯一标记活跃工单；`findOrCreateActiveTicket` 锁定会话行串行化 check-then-act，关闭/解决后自动释放唯一键。`conversations` 增加 `version` 乐观锁列，会话更新通过行锁串行化。
- **会话边界**：`ConversationService.getOrCreate` 校验 `conversationId` 长度 ≤ 64 且仅允许 `[A-Za-z0-9._:-]`；传入其他客户的会话统一按 404“会话不存在”返回，不泄露会话存在性；同 ID 并发创建由 `REQUIRES_NEW` + 主键约束冲突回读收敛为同一会话。
- **记忆并发**：`ConversationMemoryService` 通过 `ConversationMemoryLock` 串行化同一会话的读取-修改-写回；本地使用分段锁，Redis 使用 `SET NX` 分布式锁 + Lua 校验 token 释放，Redis 不可用时降级为无锁并保全请求可用性。
- **数据库约束（Flyway V8）**：补充 `ticket_messages` / `agent_traces` / `approval_requests` / `refund_requests` 外键与组合索引；评估改用 runId 隔离的 `eval-run-<runId>-...` 会话与每次运行创建的合成订单（`ORD-EV...`），只清理由本轮登记的会话前缀数据和合成订单，不再临时改写/恢复业务订单与在途退款。
- **外部依赖防腐**：退款执行通过 `RefundGateway`（默认 `MockRefundGateway`，`REFUND_GATEWAY` 切换），物流查询通过 `LogisticsProvider`（默认 `LocalLogisticsProvider`，`LOGISTICS_PROVIDER` 切换）；提供方异常时物流查询自动降级为本地订单状态推导，退款网关异常交给 Outbox 重试/终态失败处理。
- **部分退款**：`RefundService.createDraft` 支持传入部分退款金额，服务端校验金额 > 0、最多两位小数且不超过订单剩余可退金额；`draftPartialRefund` 工具与确定性 Agent（“部分退款 100 元”“申请退款30元”，无论是否出现“部分”）均按用户明确金额建单。建单前 `RefundRequestAnalyzer` 统一判断诉求类型（换货/维修/补偿/否定退款/政策咨询不建单）与金额状态：仅明确全额申请使用剩余可退金额；部分退款缺少金额、出现多个金额、超过两位小数或金额歧义时追问明确金额而不回退全额，多轮补充金额通过 `AWAITING_REFUND_AMOUNT` 与 `pendingRefundAmount` 槽位保留待处理订单、换单或重新提出明确退款请求时清除旧金额；负数与超上限金额仍交由 `RefundService` 校验拒绝。审批 payload 锁定金额/订单/退款单号，`RefundApprovalHandler` 在审批通过前校验锁定金额与退款单一致（不一致 fail-closed 回滚）；执行成功累计已退金额小于订单总额时订单进入 `PARTIALLY_REFUNDED`，退满后进入 `REFUNDED`。

## 6. 数据模型

| 表 | 说明 |
|----|------|
| `customers` | 客户主数据（`customer_no` 为业务主键） |
| `orders` | 演示订单、物流、金额、签收时间 |
| `conversations` | 会话元数据（标题、最后消息时间、乐观锁 `version`） |
| `tickets` | 工单（PENDING / IN_PROGRESS / WAITING_APPROVAL / RESOLVED / ESCALATED / CLOSED，含 `human_last_active_at` 接管超时基准与 `active_key` 活跃域唯一键） |
| `ticket_messages` | 用户、Agent、人工、系统消息，含引用 JSON；`ticket_id` 外键关联工单 |
| `agent_traces` | 每一步 Agent 决策、工具调用、耗时；`ticket_id` 外键关联工单 |
| `approval_requests` | 敏感操作审批单；`ticket_id` 外键关联工单 |
| `refund_requests` | 退款草稿与执行状态；`open_order_key` 唯一约束防同订单重复在途退款，`ticket_id` / `approval_id` 外键 |
| `llm_usage` | 每次请求的 LLM Token 用量、预估成本、Prompt 版本（`prompt_version`）与耗时（`latency_ms`） |
| `knowledge_embedding` | pgvector 表，由应用启动时自动创建（metadata 含 `headingPath` / `chunkIndex` / `docVersion` / `indexBatch`） |
| `knowledge_documents` | 知识文档草稿/发布/归档（`DRAFT` / `PUBLISHED` / `ARCHIVED`），含版本元数据列 `policy_key` / `doc_version` / `effective_from` / `effective_to` / `priority`（Flyway V15） |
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
3. `EvaluationAcceptanceTest`：固定评估集（`cases.jsonl` 195 条，由文件动态校验；含知识版本/历史日期/优先级冲突/未生效版本用例及 `ADV*` 安全/护栏/退款对抗用例）回归，断言数据集 ≥ 150 条且版本冲突类 `knowledge_*` 用例 ≥ 30 条全部通过，以及意图准确率 ≥ 90%、工具调用率 ≥ 90%、审批护栏 100%、关键事实/引用命中率 ≥ 90%、引用忠实度与未授权承诺拦截率 100%、澄清拒答与多轮槽位继承准确率 ≥ 90%，并验证逐条清理与会话记忆/槽位清理。
4. `ScriptedLlmEvaluationTest`：使用脚本化 `ChatModel` + `EmbeddingModel`（无需外部 Key）验证评估器在 LLM 模式下真实度量 Supervisor LLM 路由、工具循环、Reviewer 改写、向量检索、多轮槽位继承与 LLM-as-judge，并断言 Prompt/模型/知识库版本与评估数据清理。真实 LLM 手动评测 `AiEvaluationManualTest` 使用 `@Tag("ai-evaluation")` 隔离，默认不进入 `mvn test`。
5. `SecurityIntegrationTest`：401/403 统一响应、API Key / Bearer / 服务密钥认证、角色授权、客户数据隔离与用量接口权限。
6. `AdminTakeoverIntegrationTest`：人工接管、人工回复、AI 暂停/交还、管理员强制释放、接管超时懒释放/定时释放、终态工单拒绝接管与工作台页面访问。
7. `StreamingChatIntegrationTest`：SSE `meta`/`token`/`done` 事件、流式内容与最终答案一致、流式接口认证与客户隔离。
8. `ToolLoopIntegrationTest`：Order / Refund / Escalation 工具循环、提示注入隔离、退款草稿护栏、失败降级、回退后已执行工具仍进入 `toolsUsed`/trace 与 Token 用量/成本落库。
9. `ReviewerAgentTest`：退款措辞（含“退款成功”等变体）与知识引用护栏、LLM 修正调用、合法审批草稿不误伤。
10. `ToolLoopParallelToolExecutionTest`：同一轮多工具请求并发执行、结果顺序与耗时验证、不可信数据包裹以及并发工具线程的 MDC `traceId` 传播。
11. `ToolLoopTimeoutAndBudgetTest`：单工具超时、并行工具超时与顺序、总工具调用预算超限回退、工具输出边界转义与 MDC 传播。
12. `ParallelAgentDispatcherTest`：并行 Agent 合并（段落去重、未命中知识副回复过滤、有效意图集合）、失败/超时降级、禁用开关、敏感意图过滤与 MDC/SecurityContext 跨线程传播。
13. `ParallelAgentIntegrationTest`：混合订单 + 政策问题并行调度、答案/引用/工具合并、未命中知识副回复不追加致歉/转人工提示与 `parallel_agent` 轨迹。
14. `LlmUsageServiceParallelTest`：显式包装的并行工作线程 Token 用量归集、落库，以及超时晚到任务在 flush 关闭后不再污染下一请求。
15. `AgentContractTest`：Knowledge / Order / Refund / Escalation 契约测试（引用、越权统一提示、只建草稿、重复草稿 message 透传、实际升级）。
16. `PromptInjectionDefenseTest`：知识检索片段与订单业务数据包裹为不可信边界并转义伪造闭合标签。
17. `ApprovalAndTicketStateTest`：重复/并发审批幂等、未知审批动作 fail-closed、工单状态机校验与 `status_change` 轨迹。
18. `MultiTurnConversationTest`：多轮槽位继承（退了吧/不想要了/那物流呢）、待补单号澄清承接、人工审批问句不误升级、UNKNOWN 澄清追问与重复意图复用同一工单。
19. `AsyncContextPropagationTest`：虚拟线程 Runnable/Callable 与自动包装执行器的 MDC `traceId` 与 `SecurityContext` 传播，以及调用线程上下文保持不变。
20. `KnowledgeChunkerTest` / `KnowledgeServiceRetrievalTest` / `KnowledgeAgentCitationTest`：标题感知分块与 `headingPath`/`chunkIndex` 元数据、同文档多段召回与每文档上限、BM25 绝对阈值、向量 + 关键词 RRF 融合与失败降级、引用编号绑定/越界剔除/无资料清空引用、知识库版本哈希、发布即时刷新索引、向量批次原子切换/失败保留旧索引与配置错误提示。
21. `KnowledgeAdminIntegrationTest`：classpath 种子入库、草稿新增/编辑/发布/下架与在线检索即时生效、草稿检索预览、角色权限（ADMIN 写 / AGENT 读）与无 EmbeddingModel 时的友好 `reindex` 错误。
22. `ConversationRealtimeIntegrationTest`：人工回复通过会话 SSE 实时推送 `HUMAN_AGENT` 消息、审批决议通过 SSE 推送 `SYSTEM` 消息，以及 `afterId`/`since`/`limit` 增量消息拉取。
23. `CustomerSelfServiceIntegrationTest`：CUSTOMER 只能查询自身工单与审批（列表/详情/统计/忽略伪造 `customerNo`），跨客户访问返回 403，员工 `/my` 与匿名访问被拒绝。
24. `TraceGovernanceIntegrationTest` / `DeterministicToolTraceIntegrationTest`：多轮 `turn_no`/`step_no` 连续有序与摘要截断；确定性工具调用记录真实耗时、`draft_answer` 耗时剔除工具执行时间。
25. `PromptLoaderTest`：Prompt 内容版本哈希稳定及外部数据边界约束存在。
26. `ConcurrencyIdempotencyIntegrationTest`：会话 ID 长度/格式校验与跨客户 404 会话不存在、同 ID 并发建会话/并发对话单活跃工单与记忆不丢消息、跨工单并发退款单草稿去重、`open_order_key`/`active_key` 唯一约束及状态释放、外键拒绝孤儿行。
27. `ConversationMemoryConcurrencyTest` / `RedisConversationMemoryLockTest`：并发写会话记忆不丢消息、Redis 分布式锁获取/Lua 释放与 Redis 不可用降级。
28. `LlmClientTracingTest` / `ToolLoopTracingTest` / `KnowledgeServiceTracingTest`：LLM 完成/流式、工具循环与工具执行、向量检索的 Micrometer span 名称与标签，Prompt 版本与耗时落库。
29. `LlmUsageServicePromptVersionTest`：`llm_usage` 显式记录 `prompt_version` 与 `latency_ms`。
30. `LogisticsProviderTest`：本地物流提供方状态映射、自定义提供方映射与 span、提供方异常降级。
31. `PartialRefundIntegrationTest`：部分退款金额上限校验、部分/剩余/全额退款状态推进、审批 payload 篡改 fail-closed 与非法金额拒绝。

### 配置组合与降级路径

| 配置 | 默认 | 行为 |
|------|------|------|
| `AI_ENABLED` | `false` | 规则路由 + 模板回答 + 关键词检索；开启后使用 LLM Supervisor 与 Agent 润色，异常自动回退确定性路径 |
| `AGENT_TOOL_LOOP_ENABLED` | `false` | 开启后 Order/Refund/Escalation 走 LangChain4j 工具循环；超轮次/失败/未实际升级时回退确定性逻辑 |
| `AGENT_TOOL_TIMEOUT` | `10s` | 单次工具执行超时（同一轮多工具共享本轮截止时间），超时返回脱敏提示 |
| `AGENT_MAX_TOOL_CALLS` | `16` | 单次对话请求允许执行的最大工具调用总数，超限回退确定性逻辑 |
| `AGENT_PARALLEL_ENABLED` | `true` | 只读 `ORDER` / `KNOWLEDGE` 副意图并行；副 Agent 失败/超时（`AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）仅保留主回复并在轨迹标记 `failed` |
| `AGENT_MAX_REVIEW_ROUNDS` | `1` | Reviewer 对违规措辞（未授权退款表述、知识引用缺失）回传修正的最大轮数；确定性护栏始终生效 |
| `RAG_VECTOR_STORE` | `none` | 可选 `pgvector`（docker）；需同时 `AI_ENABLED=true` 才会创建 EmbeddingModel；未启用/向量失败时回退 BM25 检索，`reindex` 原子切换向量批次 |
| `MEMORY_STORE` | `in-memory` | `docker` 使用 `redis`；Redis 不可用时记忆读写降级为空、会话槽位降级为实例内存，消息仍落库 |
| `EVENT_BUS` | `in-memory` | `docker` 使用 `redis`（Redis Pub/Sub 跨实例推送会话事件）；Redis 不可用时降级本实例投递，断线靠增量拉取补偿 |
| `CHAT_LIMITS_STORE` | `in-memory` | `docker` 使用 `redis`（跨实例共享限流/并发配额）；Redis 不可用时降级本地计数 |
| `CHAT_LIMITS_CONCURRENCY_TTL` | `10m` | Redis 并发计数键 TTL，防止实例崩溃后槽位永久泄漏 |
| `KNOWLEDGE_REFRESH_CHECK_INTERVAL_MS` | `30000` | Redis 模式下知识索引定时对账间隔（毫秒），补偿丢失的跨实例刷新信号 |
| `SCHEDULER_LOCK_STORE` | `in-memory` | `docker` 使用 `redis`；退款 Outbox 轮询、超时事件回收与接管超时释放任务通过分布式锁保证多实例每轮仅一个实例执行，Redis 不可用时降级本实例执行 |
| `DB_POOL_MAX_SIZE` / `DB_POOL_MIN_IDLE` / `DB_POOL_CONNECTION_TIMEOUT` | `20` / `5` / `30000`（docker profile） | 每个副本的 HikariCP 连接池上限、最小空闲与获取超时；多副本部署时需保证 `副本数 × DB_POOL_MAX_SIZE` 小于 PostgreSQL `max_connections`（或前置 PgBouncer） |
| `REDIS_USERNAME` / `REDIS_PASSWORD` / `REDIS_SSL` | 空 / 空 / `false` | 托管 Redis 的用户名、密码与 TLS 开关（docker profile 生效）；Sentinel/Cluster 通过 Spring Boot 原生 `SPRING_DATA_REDIS_SENTINEL_*` / `SPRING_DATA_REDIS_CLUSTER_*` 环境变量配置 |
| `SHUTDOWN_TIMEOUT` | `20s` | 优雅停机等待在途请求完成的最长时间（`spring.lifecycle.timeout-per-shutdown-phase`），K8s 清单设为 `30s` |
| `REFUND_OUTBOX_PROCESSING_TIMEOUT` | `5m` | Outbox 事件停留在 `PROCESSING` 超过该时长后由 reaper 回收为 `FAILED` 并计入一次重试 |
| `REFUND_OUTBOX_REAPER_INTERVAL_MS` | `30000` | Outbox 卡死事件回收任务巡检间隔（毫秒） |
| `AGENT_CONVERSATION_EVENTS_HEARTBEAT` | `15s` | 会话事件 SSE（`/chat/{conversationId}/events`）空闲心跳间隔，发送 SSE 注释帧防止代理断开；`0` 关闭 |
| `AGENT_CONVERSATION_EVENTS_TIMEOUT` | `30m` | 会话事件 SSE 订阅超时，与流式对话的 `AGENT_SSE_TIMEOUT`（120s）独立 |
| `CHAT_LIMITS_ENABLED` | `true` | 对话入口（`/chat`、`/chat/stream`）按有效 `customerNo` 启用限流与并发控制；`false` 关闭 |
| `CHAT_MAX_REQUESTS_PER_WINDOW` / `CHAT_RATE_LIMIT_WINDOW` | `30` / `1m` | 每个客户在滑动窗口内的最大对话请求数；超限返回 HTTP 429 / `42900` |
| `CHAT_MAX_CONCURRENT_PER_CUSTOMER` | `2` | 每个客户同时进行的对话请求上限，含流式请求整个管道生命周期；超限返回 HTTP 429 / `42901`（`<=0` 表示不启用该项） |
| `CHAT_TURN_LOCK_STORE` | `in-memory` | 同会话轮次串行锁：`docker` 默认 `redis`（多实例共享），本地默认进程内公平锁；不占用数据库锁 |
| `CHAT_TURN_LOCK_WAIT` / `CHAT_TURN_LOCK_LEASE` | `60s` / `150s` | 等待前一轮完成的最长时间与 Redis 锁租约（应大于流式对话上限） |
| `CHAT_IDEMPOTENCY_WAIT` / `CHAT_IDEMPOTENCY_PROCESSING_TIMEOUT` | `30s` / `5m` | 等待并发重复请求完成的最长时间，以及 `PROCESSING` 幂等记录被判定为遗弃并可重新接管的时长 |
| `AGENT_TAKEOVER_TIMEOUT` | `30m` | 人工接管空闲超时自动交还 AI（`0` 禁用）；下一条客户消息会触发懒释放 |
| `AGENT_TAKEOVER_CHECK_INTERVAL_MS` | `300000` | 接管超时定时巡检间隔 |
| `LOGISTICS_PROVIDER` | `local` | 物流提供方实现；默认 `LocalLogisticsProvider` 根据订单状态输出确定性进度，真实承运商通过 `LogisticsProvider` 适配器接入 |
| `TRACING_SAMPLING_PROBABILITY` | `1.0` | Micrometer Tracing 采样率 |
| `OTEL_TRACING_EXPORT_ENABLED` | `false` | 是否启用 OTLP span 导出；开启后配合 `MANAGEMENT_OTLP_TRACING_ENDPOINT` 使用 |
| `EVALUATION_DATASET` | `classpath:evaluation/cases.jsonl` | 评估集 JSONL 路径，可扩充字段与用例无需修改断言常量 |
| `EVALUATION_LLM_JUDGE` | `false` | 开启 AI 时是否用 LLM-as-judge 评分；`ai-evaluation` profile 默认开启 |

Supervisor 返回非法 JSON、未知意图或空结果时自动回退 `RuleBasedRouter`；LLM 输出的 `parallelIntents` 仅保留 `ORDER` / `KNOWLEDGE` 且 `ESCALATION` / `UNKNOWN` 主意图不并行。规则兜底无法匹配时返回 `UNKNOWN`（不误判为 KNOWLEDGE/ESCALATION），由 Clarification Agent 追问澄清；`RuleBasedRouter` 只在“转人工/人工客服/人工服务/找人工”等短语出现时升级人工，“人工审批要多久”等咨询不会被误升级。

### Kubernetes 多副本部署

应用层无状态（JWT 认证、无 session 粘滞），跨实例状态统一放在 PostgreSQL 与 Redis；`deploy/k8s/` 提供 `kustomization.yaml`、ConfigMap、Deployment、Service、Ingress、PDB，以及可选的 ServiceMonitor 与 KEDA ScaledObject：

- 探针：`/actuator/health/liveness`（startup/liveness）与 `/actuator/health/readiness`（readiness，启动 runner 完成后才就绪）；`/actuator/health` 根端点继续对授权调用方展示 DB/Redis 详情。
- 优雅停机：`preStop` 等待 10s 摘除端点，`terminationGracePeriodSeconds: 60` 覆盖 `SHUTDOWN_TIMEOUT=30s`；SSE 客户端通过 `afterId`/`since` 续传，对话请求通过 `clientMessageId` 幂等重放恢复。
- 长连接：Ingress 关闭代理缓冲并把读写超时设为 1h；外层 LB 空闲超时需大于 SSE 心跳 15s（`AGENT_CONVERSATION_EVENTS_HEARTBEAT`）。
- 启动并发安全：Flyway 依赖 PostgreSQL advisory lock；classpath 知识种子逐篇独立事务写入，遇唯一约束冲突直接忽略；演示数据种子关闭；启动向量重建通过 `SchedulerLock`（`knowledge-index-bootstrap`）互斥。
- 指标与扩缩容：启用 `micrometer-registry-prometheus`，暴露 `/actuator/prometheus`（`ADMIN`/`SERVICE` 权限，`ServiceMonitor` 用独立 Secret 中的 Bearer API key 抓取）；`chat_admission_active` 表示本实例在途对话请求数（同步与流式均持有许可至管道结束），作为按负载扩缩容指标比 CPU 更合适。
- 依赖：生产需外部 HA PostgreSQL（`pgvector`）与 HA Redis（托管主端点、Sentinel 或 Cluster），按副本数控制连接池总和；`deploy/k8s/secret.env.example` 列出了必须通过 Secret 注入的密码、令牌与 API Key，`deploy/k8s/README.md` 给出部署步骤。详见 [deploy/k8s/README.md](deploy/k8s/README.md)。

## 8. 生产化待办（骨架已留扩展点）

已完成 P1：

- 流式输出（SSE，`POST /api/v1/chat/stream`；确定性模式分段输出，AI 模式支持逐 token）。
- 简单管理后台 API 与人工接管 / 人工回复 / 交还 AI（前端由独立 Vue 项目实现）。
- Token 与预估成本统计（`llm_usage` 表、`GET /api/v1/usage/summary`、按 Agent / 模型分组）。
- 多 Agent 循环修正与并行编排：`Order` / `Refund` / `Escalation` LangChain4j 工具循环（默认关闭，`AGENT_TOOL_LOOP_ENABLED=true`）+ Reviewer 违规回传修订（`AGENT_MAX_REVIEW_ROUNDS`，默认 1）+ 多工具并发执行 + 只读 `ORDER` / `KNOWLEDGE` 并行调度（`AGENT_PARALLEL_ENABLED`，默认 `true`；超时 `AGENT_PARALLEL_AGENT_TIMEOUT`，默认 `30s`）。

仍待扩展：

- 可选的生产化增强：将静态 API Key / 服务密钥升级为可轮换、可吊销的凭证体系（如 API Key 数据库化管理，或接入 OAuth2 / JWT / 统一身份中心），支持租户级角色与审计（当前已接入 Spring Security 无状态认证与角色授权，演示与内部场景已够用）。
- 前端聊天界面与分布式链路追踪后端（OTLP 导出）部署。
- 生产化支付/物流渠道适配器（`RefundGateway` / `LogisticsProvider` 已预留扩展点，默认 Mock/Local）。
- 工单分配、SLA、通知；多客服协同。
- 向量索引增量更新与文档版本管理。
- 评估集持续扩充到真实线上分布并支持人工抽检；人工纠正、投诉与点踩会话已支持一键脱敏回流为评估用例（`POST /api/v1/evaluation/cases/from-ticket/{ticketNo}` / `from-conversation/{conversationId}`）。

## 9. 设计说明

- **为什么默认关闭 AI**：保证 CI、演示、评估可重复，避免模型波动导致测试不稳定；配置 Key 后自动切换为 LLM 增强模式。
- **为什么退款不交给 LLM 执行**：退款是不可逆的资金操作，采用“Agent 生成草稿 + 人工审批 + 服务端执行”的硬约束，而不是依赖 Prompt 约束模型。
- **为什么引用存文本 JSON**：H2 与 PostgreSQL 都能运行，避免骨架阶段引入 `jsonb` 方言差异。
- **为什么长时间记忆双写**：Redis 提供短窗口上下文，`ticket_messages` 提供可审计的长期记录。

更多设计细节见 [docs/architecture.md](docs/architecture.md)，决策轨迹示例见 [docs/decision-log-example.md](docs/decision-log-example.md)。
