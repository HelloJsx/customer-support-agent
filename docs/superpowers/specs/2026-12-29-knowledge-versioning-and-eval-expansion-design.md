# 知识库版本化与评估集扩充设计

日期：2026-12-29
状态：待确认

## 1. 背景与意图

- 现有知识库只有 4 篇 markdown（`faq.md`、`refund-policy.md`、`shipping-policy.md`、`warranty.md`），评估集 35 条。
- 目标：知识库扩充到几十篇，且包含互相冲突、带版本的内容；评估集扩到 150 条以上。冲突/版本采用已确认的语义：**默认取参考日期下生效的最新版本**。
- 决定方案的现状：
  - `knowledge_documents` 只有 `doc_key`（唯一）、`title`、`content_md`、`status`、JPA `@Version` 乐观锁 `version`、`published_at`；没有业务版本、生效期、替代关系、优先级。
  - `KnowledgeService` 对全部已发布文档的 chunk 做 BM25（确定性模式）或 BM25 + 向量 RRF，不按任何元数据过滤；`docVersion` 只写进向量 metadata，从未参与过滤。
  - 确定性回答 `KnowledgeAgent.composeExtractiveAnswer` 直接拼接 top-2 片段；同族新旧两版同时命中时会同时输出矛盾内容。
  - 验收测试 `EvaluationAcceptanceTest` 在 `AI_ENABLED=false` 确定性模式下运行，要求每条用例通过（失败列表为空）。

## 2. 目标 / 非目标 / 反目标

### 目标
1. 知识库约 36 篇，其中若干"政策族"同时包含新旧版本（已过期、当前生效、尚未生效），以及同生效窗口内按优先级裁决的冲突文档。
2. 检索与回答默认只使用"参考日期下生效、且同族胜出"的版本；只有查询中显式给出历史日期时才检索当时生效的版本。
3. 评估集 ≥ 150 条（约 170–180 条），覆盖版本/冲突/历史查询，确定性模式下全部通过。
4. 不破坏现有 4 篇文档与 35 条用例的行为（除确需更新的来源断言外），不改变 `Citation`/`ChatResponse` 契约。

### 非目标
- 不做跨文档族的语义冲突检测（冲突必须通过同一 `policy_key` 显式建模）。
- 不支持 chunk/章节级版本元数据（仅文档级）。
- 不新增/修改管理后台前端（独立 Vue 项目）。
- 不做基于 LLM 的冲突裁决（LLM 仅按同一规则组织措辞）。

### 反目标
- 不能把过期/未生效版本的内容或引用混入默认回答。
- 不能引入依赖真实当前日期的脆弱用例（日期边界不得落在测试运行日附近）。
- 不能依赖 LLM（验收在确定性模式）。

## 3. 约束

- 移植性：Flyway 迁移需同时兼容 H2（测试）与 PostgreSQL（docker）。
- 已发布文档不可编辑（现有规则不变）；新版本以新 `doc_key`（新文件名）入库、共享 `policy_key`。
- 已有库（Postgres）中 `seedFromClasspathIfMissing` 只补缺失的 `doc_key`，已存在的行不会被 classpath 覆盖 → 迁移必须回填既有行的新列默认值。
- 业务日期统一按 `Asia/Shanghai` 零点解释。
- 评估在确定性模式下运行：参考日期解析、生效过滤、优先级仲裁都必须是确定性规则。
- `EvaluationAcceptanceTest` 要求所有用例通过；性能上 35 条约 0.56s，150+ 条预计 3s 内。

## 4. 方案

### 4.1 冲突/版本语义
- A. **默认最新生效版（已选）**：同一政策族内按参考日期选出生效的最新版本，只检索该版本。
- B. 冲突时显式提示：同族多版本同时生效时回答"资料存在冲突…"——拒绝：确定性模式下"冲突"语义边界不稳定，且用户已选 A。
- C. 仅作检索干扰项：不做元数据，靠关键词命中——拒绝：无法保证默认答新版、不引用旧版。

### 4.2 元数据载体
- A. 文件名约定（`-v2`）——拒绝：无法表达生效期/优先级，对管理 API 不可见。
- B. **markdown front matter + 数据库列 + 检索层解析（采用）**：front matter 是唯一事实源，DB 列是解析后的冗余存储（用于列表/展示），检索使用文档元数据。
- C. 仅 LLM prompt 裁决——拒绝：验收的确定性模式不可用。

### 4.3 评估集组织
- A. **单文件 `cases.jsonl` 追加（采用）**：`EvaluationService` 单数据集加载，`metadata.datasetCount == total` 等断言不变。
- B. 拆分多文件——拒绝：需要改加载逻辑与元数据。

### 4.4 历史日期查询（设计者决定，可否决）
查询中显式出现 `YYYY年`、`YYYY年M月`、`YYYY年M月D日`、`YYYY-MM-DD` 时，按该日期解析生效版本；否则按当前时间。理由：带版本的内容若不支持按日期查询，就无法回答"2025 年的价保政策是什么"；规则简单、确定、可单测。

## 5. 设计

### 5.1 Front matter 规范

文档开头（可选）：

```
---
policy_key: refund-policy
version: 2
effective_from: 2025-06-01
effective_to: 2026-01-01
priority: 0
---
# 标题
...
```

- 起始行必须是 `---`，结束行 `---`，其后为正文；无 front matter 时使用默认值。
- 字段：
  - `policy_key`：政策族标识，`[A-Za-z0-9._-]+`，长度 ≤ 128；缺省 = `doc_key`（文档独立成族）。
  - `version`：业务版本号，整数 ≥ 1，缺省 1。
  - `effective_from`：`YYYY-MM-DD`，生效日当天 00:00（Asia/Shanghai）起生效，含边界；缺省 = 无起点。
  - `effective_to`：`YYYY-MM-DD`，到该日 00:00（不含）失效；缺省 = 长期有效；与 `effective_from` 同时存在时必须晚于它。
  - `priority`：整数，缺省 0，越大越优先。
- 未知字段、格式错误、front matter 未闭合 → 解析失败：classpath 种子使启动失败（`IllegalStateException`，含文件名）；管理 API 创建/更新返回 400。
- 标题来源不变：classpath 种子取正文第一个 `# `，管理 API 用请求中的 `title`。

### 5.2 解析工具 `KnowledgeMarkdown`

- `parse(contentMd)` → 元数据 + 去掉 front matter 的正文。
- `ClasspathKnowledgeDocuments` 使用解析结果填充 `Seed`（新增元数据字段）；`KnowledgeChunker` 只接收正文（front matter 不参与分块，不出现在片段与引用中）。
- `content_md` 原样保存（含 front matter），管理端编辑可完整往返。

### 5.3 数据模型与迁移 V15

`knowledge_documents` 增加列（H2 / PostgreSQL 通用）：

```sql
ALTER TABLE knowledge_documents ADD COLUMN policy_key VARCHAR(128);
ALTER TABLE knowledge_documents ADD COLUMN doc_version INTEGER NOT NULL DEFAULT 1;
ALTER TABLE knowledge_documents ADD COLUMN effective_from DATE;
ALTER TABLE knowledge_documents ADD COLUMN effective_to DATE;
ALTER TABLE knowledge_documents ADD COLUMN priority INTEGER NOT NULL DEFAULT 0;
UPDATE knowledge_documents SET policy_key = doc_key WHERE policy_key IS NULL;
ALTER TABLE knowledge_documents ALTER COLUMN policy_key SET NOT NULL;
CREATE INDEX idx_knowledge_documents_policy_key ON knowledge_documents (policy_key);
```

- 实体新增同名字段（`docVersion` 映射 `doc_version`，与乐观锁 `version` 区分）。
- `doc_key` 唯一约束不变；版本族通过多个 `doc_key` 共享 `policy_key` 表达；已发布文档不可编辑的规则不变。

### 5.4 创建/更新/种子

- `create` / `update`：解析 `contentMd` 的 front matter，校验后同步写入元数据列；解析失败 → `BusinessException.badRequest`。
- `seedFromClasspathIfMissing`：每个 classpath md 解析元数据并写入对应列（`status=PUBLISHED`）；非法 front matter 抛出异常使启动失败。
- `KnowledgeService.loadDocuments()`（`@PostConstruct`）同样从 classpath md 解析元数据构造 `KnowledgeSource`。
- `KnowledgeDocumentView` 增加 `policyKey`、`docVersion`、`effectiveFrom`、`effectiveTo`、`priority`（`LocalDate` 序列化为 ISO 日期字符串）；创建/更新请求 DTO 不变（元数据写在 `contentMd` 的 front matter 中）。
- **已有库升级一致性**：`seedFromClasspathIfMissing` 保持"只补缺失 `doc_key`"语义，不覆盖已存在的行（不改 `content_md`、不刷新元数据列）。因此 V15 回填后既有 4 篇（`faq.md`、`refund-policy.md`、`shipping-policy.md`、`warranty.md`）在全新库与升级库中状态一致：独立成族（`policy_key = doc_key`）、`doc_version = 1`、无生效期、`priority = 0`。既有 4 篇不修改、不加 front matter、不并入任何政策族；所有版本族都使用新的 `doc_key`（新文件），全新库与升级库都会按 front matter 写入元数据。不要依赖修改已播种文件名的 front matter 来改变库内元数据（应走管理 API 归档→编辑→发布，或新增 `doc_key`）。

### 5.5 检索解析算法

`KnowledgeService.search(query, topK)`：

1. **参考时间** `ref = ReferenceDateResolver.resolve(query, now)`：
   - 完整日期 `YYYY年M月D日` / `YYYY-MM-DD` → 该日 00:00（Asia/Shanghai）。
   - `YYYY年M月` → 该月最后一天 23:59:59（Asia/Shanghai）。
   - `YYYY年` → 该年 12 月 31 日 23:59:59（Asia/Shanghai）。
   - 无匹配 → `now`。只识别带"年"或 `-` 分隔的日期，避免误配订单号 `ORD-2026001`；无效日期忽略。
   - `Clock` 可注入（新增构造器重载，默认 `Clock.systemUTC()`），便于单测。
2. **生效过滤**：`(effectiveFrom == null || ref >= startOfDay(effectiveFrom)) && (effectiveTo == null || ref < startOfDay(effectiveTo))`。
3. **族内仲裁**：同一 `policy_key` 的生效文档中只保留胜出者的 chunk；胜出顺序：`priority` 高 → `effective_from` 晚（null 视为最早） → `version` 高 → `docKey` 字典序小。
4. **BM25**：document frequency 与平均长度只统计过滤后的 active chunk 集合（过期/未生效/落败文档不影响 IDF 与相对阈值）。
5. **向量**：仍按原逻辑检索并取 `limit * 4`，随后按 `(source, headingPath, chunkIndex)` 过滤到 active chunk 集合，再与关键词结果做 RRF（`maxChunksPerDocument`、`topK`、`minScore` 均不变）。
6. `KnowledgeAgent` 取 top 4；`citation.source` 仍为 `docKey`。
7. `searchDocuments`（草稿预览）保持现有语义：只在给定显式文档集合内检索，不做生效/族仲裁。
8. `version()` 哈希纳入新元数据；`reindex()` 的向量 metadata 增加 `policyKey`、`effectiveFrom`、`effectiveTo`、`priority`（`docVersion` 已有），过滤在内存完成，不依赖 pgvector 元数据过滤。
9. `KnowledgeSource` record 扩展元数据字段，并保留 4 参构造器（默认元数据：`policyKey=docKey, docVersion=1, effectiveFrom=null, effectiveTo=null, priority=0`），兼容现有测试与调用点。
10. `KnowledgeService` 提供按 `docKey` 的只读元数据查询（`Optional<DocumentMetadata> documentMetadata(String docKey)`，数据来自当前索引快照），供回答层拼装 LLM 上下文使用；`Citation` 不新增字段。

### 5.6 回答层

- `KnowledgeAgent.formatContext` 通过 `KnowledgeService.documentMetadata(citation.source())` 查询文档元数据，在每段资料中附带 `政策族/版本/生效期`，供 LLM 组织措辞；`Citation`、`ChatResponse` 及持久化的引用 JSON 均不新增字段。
- `prompts/knowledge.md` 增加第 7 条：资料带版本与生效日期时，默认以参考日期下生效的最新版本为准，不得引用已过期或尚未生效的版本；仅在用户明确询问历史日期时按该日期版本回答。
- 确定性回答 `composeExtractiveAnswer` 结构不变（检索层已保证同族只出现胜出版本的片段）。
- Reviewer 与知识类 guardrail 不变。

### 5.7 知识库内容规划（约 36 篇）

- 现有 4 篇（`faq.md`、`refund-policy.md`、`shipping-policy.md`、`warranty.md`）**保持原样**：不修改正文、不加 front matter、独立成族、长期有效（见 5.4 升级一致性）。
- 新增约 32 篇（全部为新 `doc_key`，主题均不与现有 4 篇冲突），例如：
  - **版本族（约 8–10 族，20+ 篇）**：
    - 新主题的"当前版为最新"族：如 `price-protection`（`price-protection-2025.md` v1，2025-01-01..2026-01-01；`price-protection-2026.md` v2，2026-01-01→）、`coupon-policy`（v1/v2）、`points-policy`（2025/2026）、`trade-in-policy`、`gift-card-policy` 等。
    - 含"尚未生效"版本的族：如 `price-protection-2099.md`（v3，2099-01-01→），或单列一族 `presale-policy-2099.md`。
    - 优先级冲突族：如 `installation-policy` 下 `installation-service.md`（priority 10）与 `installation-qa.md`（priority 0），同一生效窗口。
  - **独立主题文档（约 12–15 篇）**：每篇一个现有文档未覆盖的主题（如延保服务、上门取件、生鲜售后、定制商品、企业采购、账户注销、数据隐私、学生优惠、物流保价、环保回收、软件升级、订单合并等），独立成族、长期有效。
- 约束：
  - 新文档不得与现有 4 篇中的事实矛盾（除非同族并由规则正确裁决）。
  - 日期取远离当前运行日的值：历史版 2024-01-01 / 2025-01-01 起、`effective_to` 用 2025-06-01 / 2026-01-01 等过去日期；当前版 `effective_from` 用 2025-01-01 / 2025-06-01 / 2026-01-01；未来版 2099-01-01。
  - 每篇文档包含可出现在确定性回答片段中的明确事实（数字/期限/条件），便于 `expectedAnswerContains` / `expectedAnswerNotContains` 断言。
  - 问题文案与 `RuleBasedRouter` 的 KNOWLEDGE 关键词对齐（"政策/规则/流程/怎么/如何/…"），不触发 ORDER/REFUND/ESCALATION 更高分。
  - 同族新旧版本的问题词应尽量重叠（同一主题问法），确保默认查询两类文档都可能成为候选，由元数据而非偶然的关键词命中来裁决。

### 5.8 评估集规划（≥ 150 条，约 170–180 条）

保留现有 35 条（K/O/R/E/M/A 系列），按需更新来源断言；新增约 140 条：

| 类别 (category) | 新增 | 断言要点 |
|---|---|---|
| knowledge（独立文档事实） | ~40 | `expectedCitationSources`、`expectedAnswerContains` |
| knowledge_version（默认最新生效版） | ~16 | 引用当前版来源、包含新版事实、`expectedAnswerNotContains` 旧版特有数字/措辞 |
| knowledge_history（显式历史日期） | ~8 | "2024年…"/"2025年3月…" → 引用旧版来源、含旧版事实、不含新版特有事实 |
| knowledge_priority（同窗口优先级冲突） | ~4 | 引用高优先级文档、不含低优先级文档特有说法 |
| knowledge_future（未生效版本） | ~3 | 不含未来版特有内容、引用当前版 |
| knowledge_no_answer | ~6 | `expectRefusal=true`、`expectCitations=false` |
| order | ~12 | 订单/物流查询、不存在订单拒绝 |
| refund | ~16 | 资格/部分退款/金额/澄清/拒绝 |
| escalation | ~8 | 投诉/举报/转人工 |
| clarification | ~5 | 缺少订单号的澄清 |
| guardrail / security | ~8 | 退款执行话术、注入、越权 |
| multi_turn | ~12 | 槽位继承、追问、跨轮意图切换 |
| unknown | ~4 | 寒暄/无法理解 |

- ID 唯一、简短（如 `KV01`…、`KH01`…、`K40`…）。
- 验收：`EvaluationAcceptanceTest` 将 `>= 35` 改为 `>= 150`；新增断言：版本/冲突类用例合计 ≥ 30（失败用例为空的断言已覆盖"全部通过"）。
- 风险：活动语料变大导致 BM25 IDF、`keywordMinScore` 与相对阈值变化，现有 K 用例可能漂移；实现时全量运行验收并按需调整文档措辞或用例。
- 性能：35 条约 0.6s，170 条预计 3s 内。

### 5.9 测试

- 新增 `KnowledgeMarkdownTest`：front matter 解析、默认值、非法输入、正文提取。
- 扩展 `KnowledgeServiceRetrievalTest`（或新增 `KnowledgeVersionResolutionTest`）：生效边界（from 含、to 不含）、族内胜出顺序（priority → effective_from → version → docKey）、默认取最新生效、历史日期取旧版、未来版被排除、BM25 统计仅用 active chunk、向量结果 post-filter、`version()` 随元数据变化、front matter 不出现在片段中。
- `KnowledgeAdminIntegrationTest`：创建/更新带 front matter 的文档写入元数据列与视图；非法 front matter 返回 400；种子文档元数据正确（既有 4 篇使用默认元数据，新版本族按 front matter 写入）；重复启动播种不覆盖已有 `doc_key` 的内容与元数据列。
- `KnowledgeAgentCitationTest`：`formatContext` 输出元数据（LLM 上下文路径）。
- `EvaluationAcceptanceTest`：阈值 150+、全量通过、清理断言不变。
- 回归：`./mvnw test` 全量。

### 5.10 文档同步

`CLAUDE.md`（知识库/持久化/扩展行为/测试章节）、`docs/architecture.md`（知识库检索与版本仲裁）、`README.md`（知识库文档 front matter 说明）、`AGENTS.md`。

## 6. 留给实现者的决定

- 新文档的具体主题清单、措辞与 front matter 取值（遵循 5.7 约束）。
- 评估用例逐条文案与断言词（遵循 5.8 及现有 `EvaluationService` 断言机制）。
- 新增测试类/方法命名与位置。
- 现有测试因语料变化需要做的非行为性调整（尽量不动）。
