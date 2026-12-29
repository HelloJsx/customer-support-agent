# 知识库版本化与评估集扩充实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让知识库支持"默认取参考日期下生效的最新版本"的带版本/冲突文档（约 39 篇），并把评估集扩到 150 条以上（全量确定性通过）。

**Architecture:** markdown front matter 作为元数据唯一事实源，经 `KnowledgeMarkdown` 解析后冗余存入 `knowledge_documents` 新列（Flyway V15）；`KnowledgeService` 每次检索先按参考日期过滤生效文档、同 `policy_key` 族内按 `priority → effective_from → version → docKey` 仲裁出唯一胜出文档，再在该活动集合上做 BM25 / 向量后过滤 / RRF；`KnowledgeAgent` 通过 `KnowledgeService.documentMetadata` 把元数据拼进 LLM 上下文；评估集在单一 `cases.jsonl` 追加用例并提高验收阈值。

**Tech Stack:** Java 21、Spring Boot、Spring Data JPA、Flyway（H2 / PostgreSQL）、langchain4j、JUnit 5 + AssertJ + Mockito、Maven Wrapper（Git Bash 下 `./mvnw`）。

**Spec:** `docs/superpowers/specs/2026-12-29-knowledge-versioning-and-eval-expansion-design.md`

## Global Constraints

- 不要编辑任何已应用的 Flyway 迁移；只新增 `V15__knowledge_document_versioning.sql`。
- H2 与 PostgreSQL 都必须可执行迁移 SQL。
- 既有 4 篇知识文档（`faq.md`、`refund-policy.md`、`shipping-policy.md`、`warranty.md`）不修改、不加 front matter。
- `seedFromClasspathIfMissing` 保持"只补缺失 `doc_key`"：不覆盖已有行的 `content_md` 与元数据列。
- 不修改 `Citation`、`ChatResponse` 及其持久化 JSON 的结构；`KnowledgeAgent.formatContext` 通过 `knowledgeService.documentMetadata(docKey)` 取元数据。
- 参考时间统一按 `Asia/Shanghai` 解析日期；`effective_from` 含边界，`effective_to` 不含边界。
- 评估测试在 `AI_ENABLED=false` 确定性模式运行；`EvaluationAcceptanceTest` 要求所有用例通过。
- 文档/用例中的日期远离当前运行日：历史版 2024-01-01 / 2025-01-01 起、`effective_to` 用 2025-06-01 / 2025-07-01 / 2025-09-01 / 2025-10-01 / 2026-01-01；当前版 `effective_from` 用 2025-06-01 / 2025-07-01 / 2026-01-01；未来版固定 2099-01-01。
- 新增评估用例的 `message` 必须命中 `RuleBasedRouter` 的 KNOWLEDGE 关键词（政策/规则/流程/怎么/如何/什么/多久/优惠/价格/是否/支持…）且不要包含比它更多的 ORDER_WORDS（订单/物流/快递/发货/签收/配送/运单/包裹/到货）或 REFUND_WORDS（退款/退货/退钱/售后/换货/维修/补偿/退还）或 ESCALATION_WORDS（投诉/举报/转人工…）；"多少"不是 KNOWLEDGE 关键词。
- 测试清理：集成测试共享内存 H2，不要改动既有种子文档与种子订单；新增测试数据用 UUID docKey 并在 `@AfterEach` 清理。
- 提交信息用中文 conventional commit 风格（如 `feat: 知识文档 front matter 元数据解析`）。

## Review Focus

1. front matter 带 UTF-8 BOM 或 CRLF 行尾 —— 解析器应正常解析而不是把 `---` 当正文；由 Task 1 `parsesFrontMatterWithBomAndCrlfLineEndings` 覆盖。
2. 查询里的订单号/普通数字（`ORD-2026001`、"2026 元"）被误判成参考日期 —— 应回退为当前时间；由 Task 4 `KnowledgeReferenceDateTest.ignoresOrderNumbersAmountsAndPlainDates` 覆盖。
3. 参考日期落在某族所有版本都不生效的空档 —— 应返回空结果而不是泄漏已过期版本；由 Task 4 `returnsNoCitationsWhenNoVersionIsEffectiveAtReferenceDate` 覆盖。
4. 向量检索返回落败版本、或缺少 `headingPath/chunkIndex` 的陈旧片段 —— 必须被过滤掉，不能混进 RRF 结果；由 Task 5 `vectorMatchesFromInactiveVersionAreFilteredOut` 与 `vectorMatchesWithoutChunkMetadataAreFilteredOut` 覆盖。
5. 草稿预览（`searchDocuments`）预览已过期文档 —— 预览不做生效/族仲裁，仍返回该文档命中；由 Task 4 `previewSearchIgnoresEffectiveWindow` 覆盖。

---

### Task 1: `KnowledgeMarkdown` front matter 解析器

**Files:**
- Create: `src/main/java/com/support/agent/service/KnowledgeMarkdown.java`
- Test: `src/test/java/com/support/agent/service/KnowledgeMarkdownTest.java`

**Interfaces:**
- Consumes: 无。
- Produces:
  - `KnowledgeMarkdown.Metadata(String policyKey, int version, LocalDate effectiveFrom, LocalDate effectiveTo, int priority)`（public record）
  - `KnowledgeMarkdown.Parsed(Metadata metadata, String body)`（public record）
  - `public static Parsed parse(String docKey, String contentMd)` —— 非法 front matter 抛 `IllegalArgumentException`，message 以 `docKey` 开头说明原因。

- [ ] **Step 1: 写失败测试**

```java
package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class KnowledgeMarkdownTest {

    @Test
    void parsesFrontMatterFieldsAndStripsBody() {
        String content = """
                ---
                policy_key: price-protection
                version: 2
                effective_from: 2026-01-01
                effective_to: 2027-01-01
                priority: 5
                ---
                # 价格保护政策

                ## 价保期限

                价格保护期限为 15 天。
                """;
        KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse("price.md", content);

        assertThat(parsed.metadata()).isEqualTo(new KnowledgeMarkdown.Metadata(
                "price-protection", 2, LocalDate.of(2026, 1, 1), LocalDate.of(2027, 1, 1), 5));
        assertThat(parsed.body()).startsWith("# 价格保护政策").doesNotContain("policy_key").doesNotContain("---");
    }

    @Test
    void defaultsWhenNoFrontMatter() {
        String content = "# 常见问题\n\n## 支付\n\n支持微信支付。";
        KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse("faq.md", content);

        assertThat(parsed.metadata()).isEqualTo(new KnowledgeMarkdown.Metadata("faq.md", 1, null, null, 0));
        assertThat(parsed.body()).isEqualTo(content);
    }

    @Test
    void partialFrontMatterKeepsDefaults() {
        String content = "---\npolicy_key: refund-policy\n---\n# 退款政策\n\n## 期限\n\n签收后 7 天内可申请。";
        KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse("new.md", content);

        assertThat(parsed.metadata()).isEqualTo(new KnowledgeMarkdown.Metadata("refund-policy", 1, null, null, 0));
        assertThat(parsed.body()).startsWith("# 退款政策");
    }

    @Test
    void parsesFrontMatterWithBomAndCrlfLineEndings() {
        String content = "\uFEFF---\r\npriority: 3\r\n---\r\n# 标题\r\n\r\n正文内容足够长。";
        KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse("crlf.md", content);

        assertThat(parsed.metadata().priority()).isEqualTo(3);
        assertThat(parsed.body()).startsWith("# 标题");
    }

    @Test
    void rejectsInvalidFrontMatter() {
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("a.md", "---\npolicy_key: x\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("a.md");
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("b.md", "---\nunknown_key: x\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("c.md", "---\nversion: abc\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("d.md", "---\nversion: 0\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("e.md", "---\npolicy_key: bad key!\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("f.md", "---\neffective_from: 2025-02-30\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeMarkdown.parse("g.md",
                "---\neffective_from: 2026-01-01\neffective_to: 2026-01-01\n---\n# T\n"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `./mvnw -Dtest=KnowledgeMarkdownTest test`
Expected: 编译失败（`KnowledgeMarkdown` 不存在）。

- [ ] **Step 3: 实现 `KnowledgeMarkdown`**

要点：
- 去掉可选 UTF-8 BOM；按 `\\R` 切行并 `strip()` 每行；第一行恰好是 `---` 才进入 front matter 解析。
- 找到后续第一个 `---` 行作为结束；找不到 → `IllegalArgumentException(docKey + ": front matter 未闭合")`。
- 中间非空行格式必须是 `key: value`（`trim` 两端）；允许的 key 只有 `policy_key, version, effective_from, effective_to, priority`；重复 key、未知 key、缺冒号 → 异常。
- `policy_key` 匹配 `[A-Za-z0-9._-]{1,128}`；`version` 为 int 且 ≥ 1；`priority` 为 int；日期用 `LocalDate.parse`（ISO `YYYY-MM-DD`）；`effectiveFrom` 与 `effectiveTo` 同时存在时要求 `to.isAfter(from)`。
- 缺省值：`policyKey = docKey`、`version = 1`、`priority = 0`、日期 null。
- `body` = 结束行之后的剩余行按 `\n` 连接并 `strip()`；无 front matter 时 `body` 原样返回 `contentMd`。

- [ ] **Step 4: 运行测试确认通过**

Run: `./mvnw -Dtest=KnowledgeMarkdownTest test`
Expected: PASS（5 个用例）。

- [ ] **Step 5: 提交**

```bash
git add src/main/java/com/support/agent/service/KnowledgeMarkdown.java src/test/java/com/support/agent/service/KnowledgeMarkdownTest.java
git commit -m "feat: 新增知识文档 front matter 元数据解析器"
```

---

### Task 2: V15 迁移、实体/视图字段与文档服务元数据持久化

**Files:**
- Create: `src/main/resources/db/migration/V15__knowledge_document_versioning.sql`
- Modify: `src/main/java/com/support/agent/model/entity/KnowledgeDocument.java`
- Modify: `src/main/java/com/support/agent/model/dto/knowledge/KnowledgeDocumentView.java`
- Modify: `src/main/java/com/support/agent/service/ClasspathKnowledgeDocuments.java`
- Modify: `src/main/java/com/support/agent/service/KnowledgeDocumentService.java`
- Test: `src/test/java/com/support/agent/KnowledgeAdminIntegrationTest.java`

**Interfaces:**
- Consumes: `KnowledgeMarkdown.parse(docKey, contentMd)`、`KnowledgeMarkdown.Metadata`（Task 1）。
- Produces:
  - 实体 `KnowledgeDocument` 新字段：`policyKey`（`policy_key VARCHAR(128) NOT NULL`）、`docVersion`（`doc_version INT NOT NULL DEFAULT 1`）、`effectiveFrom`/`effectiveTo`（`DATE`）、`priority`（`INT NOT NULL DEFAULT 0`）。
  - `KnowledgeDocumentView` 在末尾追加组件：`String policyKey, int docVersion, LocalDate effectiveFrom, LocalDate effectiveTo, int priority`。
  - `ClasspathKnowledgeDocuments.Seed(String docKey, String title, String contentMd, KnowledgeMarkdown.Metadata metadata)`（替换原 3 参 record）。
  - `KnowledgeDocumentService.create/update` 解析失败抛 `BusinessException.badRequest(e.getMessage())`（HTTP 400 / code 40000）；`seedFromClasspathIfMissing` 不捕获解析异常（启动失败）。

- [ ] **Step 1: 写迁移 SQL**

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

- [ ] **Step 2: 写失败测试（追加到 `KnowledgeAdminIntegrationTest`）**

```java
@Test
void seededDocumentsExposeDefaultVersionMetadata() throws Exception {
    mockMvc.perform(get("/api/v1/knowledge/documents/refund-policy.md")
                    .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.policyKey").value("refund-policy.md"))
            .andExpect(jsonPath("$.data.docVersion").value(1))
            .andExpect(jsonPath("$.data.priority").value(0))
            .andExpect(jsonPath("$.data.effectiveFrom").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$.data.effectiveTo").value(org.hamcrest.Matchers.nullValue()));
}

@Test
void createAndUpdateParseFrontMatterMetadataAndRejectInvalid() throws Exception {
    String docKey = "test-meta-" + UUID.randomUUID() + ".md";
    String content = """
            ---
            policy_key: qa-family
            version: 3
            effective_from: 2026-01-01
            effective_to: 2027-01-01
            priority: 5
            ---
            # 版本元数据测试

            ## 元数据条款

            版本元数据测试文档内容需要足够长以生成知识分块。
            """;
    createDocument(docKey, "版本元数据测试", content)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.policyKey").value("qa-family"))
            .andExpect(jsonPath("$.data.docVersion").value(3))
            .andExpect(jsonPath("$.data.effectiveFrom").value("2026-01-01"))
            .andExpect(jsonPath("$.data.effectiveTo").value("2027-01-01"))
            .andExpect(jsonPath("$.data.priority").value(5));

    String badKey = "test-badmeta-" + UUID.randomUUID() + ".md";
    String bad = "---\nversion: abc\n---\n# 坏文档\n\n内容足够长足够长。";
    mockMvc.perform(post("/api/v1/knowledge/documents")
                    .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of(
                            "docKey", badKey, "title", "坏文档", "contentMd", bad))))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value(40000));

    mockMvc.perform(put("/api/v1/knowledge/documents/" + docKey)
                    .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("title", "改名", "contentMd", bad))))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value(40000));
}

@Test
void seedingIsIdempotentAndDoesNotOverwriteExistingRows() {
    assertThat(documentRepository.count()).isGreaterThanOrEqualTo(4);
    assertThat(documentService.seedFromClasspathIfMissing()).isZero();
    KnowledgeDocument seeded = documentRepository.findByDocKey("refund-policy.md").orElseThrow();
    assertThat(seeded.getPolicyKey()).isEqualTo("refund-policy.md");
    assertThat(seeded.getDocVersion()).isEqualTo(1);
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `./mvnw -Dtest=KnowledgeAdminIntegrationTest test`
Expected: 编译失败（`getPolicyKey`、JSON 字段不存在等）。

- [ ] **Step 4: 实现实体/视图/解析/服务改动**

要点：
- `KnowledgeDocument` 新增 `@Column` 字段：`policyKey`（length 128, nullable false）、`docVersion`（默认值 `1`）、`effectiveFrom`（`LocalDate`）、`effectiveTo`（`LocalDate`）、`priority`（默认值 `0`）。保留 `@Version version` 不变。
- `KnowledgeDocumentView` 末尾追加 5 个组件，`from()` 映射；`LocalDate` 由 Spring Boot Jackson 自动输出 ISO 字符串。
- `ClasspathKnowledgeDocuments.load`：`KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse(filename, content);`，`title = extractTitle(parsed.body(), filename)`，`Seed(filename, title, content, parsed.metadata())`。
- `KnowledgeDocumentService`：
  - 私有方法 `applyMetadata(KnowledgeDocument doc, KnowledgeMarkdown.Metadata metadata)` 写入 5 个字段。
  - `create`/`update` 调 `parseOrBadRequest(docKey, contentMd)`（捕获 `IllegalArgumentException` → `BusinessException.badRequest(e.getMessage())`）后 `applyMetadata`；`contentMd` 原样保存（含 front matter）。
  - `seedFromClasspathIfMissing` 对每个新 `Seed` 调 `applyMetadata`，解析异常不捕获让其冒泡。
  - `toSource` 本任务暂不改（继续用 4 参 `KnowledgeSource` 构造器，Task 3 再扩展）。

- [ ] **Step 5: 运行测试确认通过**

Run: `./mvnw -Dtest=KnowledgeAdminIntegrationTest test`
Expected: PASS。

- [ ] **Step 6: 提交**

```bash
git add src/main/resources/db/migration/V15__knowledge_document_versioning.sql src/main/java/com/support/agent/model/entity/KnowledgeDocument.java src/main/java/com/support/agent/model/dto/knowledge/KnowledgeDocumentView.java src/main/java/com/support/agent/service/ClasspathKnowledgeDocuments.java src/main/java/com/support/agent/service/KnowledgeDocumentService.java src/test/java/com/support/agent/KnowledgeAdminIntegrationTest.java
git commit -m "feat: 知识文档新增版本元数据列并持久化 front matter"
```

---

### Task 3: `KnowledgeService` 元数据贯通（`KnowledgeSource`、front matter 剥离、版本哈希、元数据查询）

**Files:**
- Modify: `src/main/java/com/support/agent/service/KnowledgeService.java`
- Modify: `src/main/java/com/support/agent/service/KnowledgeDocumentService.java`（`toSource`）
- Test: `src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java`

**Interfaces:**
- Consumes: `KnowledgeMarkdown.parse`（Task 1）、实体元数据列（Task 2）。
- Produces:
  - `public record KnowledgeSource(String docKey, String title, String contentMd, int version, String policyKey, int docVersion, LocalDate effectiveFrom, LocalDate effectiveTo, int priority)`，并保留 4 参构造器 `KnowledgeSource(docKey, title, contentMd, version)` → `(docKey, 1, null, null, 0)` 且 `policyKey = docKey`。
  - `public record DocumentMetadata(String policyKey, int docVersion, LocalDate effectiveFrom, LocalDate effectiveTo, int priority)`（嵌套在 `KnowledgeService`）。
  - `public Optional<DocumentMetadata> documentMetadata(String docKey)`（从当前快照查 `KnowledgeSource`）。
  - `KnowledgeChunk` 记录追加字段 `docVersion, policyKey, effectiveFrom, effectiveTo, priority`（`docVersion` 取 `source.docVersion()`）。

- [ ] **Step 1: 写失败测试（追加到 `KnowledgeServiceRetrievalTest`）**

```java
@Test
void frontMatterIsStrippedFromIndexedChunks() throws Exception {
    RagProperties properties = new RagProperties();
    KnowledgeService service = newService(properties, null, null);
    String content = "---\npolicy_key: qxfamily\nversion: 2\n---\n# 元数据测试\n\n## 条款\n\n麒麟元数据条款编号 QX-4321。";
    service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
            "meta.md", "元数据测试", content, 1, "qxfamily", 2, null, null, 0)));

    assertThat(service.search("qxfamily", 3)).isEmpty();
    List<Citation> citations = service.search("麒麟元数据条款编号", 3);
    assertThat(citations).isNotEmpty();
    assertThat(citations.get(0).snippet()).contains("QX-4321").doesNotContain("---").doesNotContain("policy_key");
}

@Test
void versionHashChangesWhenMetadataChanges() throws Exception {
    KnowledgeService service = newService(new RagProperties(), null, null);
    String content = "# 标题\n\n## 条款\n\n同一份正文内容足够长用于哈希比较。";
    service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
            "m.md", "标题", content, 1, "fam", 1, null, null, 0)));
    String first = service.version();
    service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
            "m.md", "标题", content, 1, "fam", 1, java.time.LocalDate.of(2026, 1, 1), null, 0)));
    String second = service.version();
    service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
            "m.md", "标题", content, 1, "fam", 1, java.time.LocalDate.of(2026, 1, 1), null, 5)));
    assertThat(second).isNotEqualTo(first);
    assertThat(service.version()).isNotEqualTo(second);
}

@Test
void documentMetadataExposesResolvedMetadata() throws Exception {
    KnowledgeService service = newService(new RagProperties(), null, null);
    LocalDate from = LocalDate.of(2026, 1, 1);
    service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
            "meta.md", "元数据", "# 元数据\n\n## 条款\n\n元数据测试正文内容足够长。", 1,
            "qxfamily", 2, from, null, 5)));

    assertThat(service.documentMetadata("meta.md")).contains(
            new KnowledgeService.DocumentMetadata("qxfamily", 2, from, null, 5));
    assertThat(service.documentMetadata("missing.md")).isEmpty();
}
```

（文件顶部补 `import java.time.LocalDate;`。）

- [ ] **Step 2: 运行测试确认失败**

Run: `./mvnw -Dtest=KnowledgeServiceRetrievalTest test`
Expected: 编译失败（9 参 `KnowledgeSource`、`documentMetadata` 不存在）。

- [ ] **Step 3: 实现**

要点：
- `KnowledgeSource` 改为 9 组件 record + 4 参构造器委托；`KnowledgeDocumentService.toSource` 改为传全部字段（`document.getVersion()` 放 `version`）。
- `KnowledgeService.loadDocuments()`：每个 classpath seed 先 `KnowledgeMarkdown.parse(seed.docKey(), seed.contentMd())` 取 `Metadata`，用 9 参构造器构造 `KnowledgeSource`（`version` 仍为 1）。
- `buildSnapshot`：`String body = KnowledgeMarkdown.parse(source.docKey(), source.contentMd()).body();` 只对 `body` 做 `KnowledgeChunker.chunk(...)`；`KnowledgeChunk` 携带 `source.docVersion(), source.policyKey(), source.effectiveFrom(), source.effectiveTo(), source.priority()`。元数据以 `KnowledgeSource` 记录字段为准（不再用解析结果覆盖）。
- `version()` 哈希循环中按顺序 update：`docKey`、`version`、`docVersion`、`policyKey`、`String.valueOf(effectiveFrom)`、`String.valueOf(effectiveTo)`、`priority`、`contentMd`（每项之间 NUL 分隔，沿用现有写法）。
- 新增 `DocumentMetadata` record 与 `documentMetadata(docKey)`（遍历 `index.get().documents()` 找 `docKey` 相等，返回其 5 个元数据字段）。

- [ ] **Step 4: 运行测试确认通过**

Run: `./mvnw -Dtest=KnowledgeServiceRetrievalTest test`
Expected: PASS（含全部既有向量/关键词测试）。

- [ ] **Step 5: 提交**

```bash
git add src/main/java/com/support/agent/service/KnowledgeService.java src/main/java/com/support/agent/service/KnowledgeDocumentService.java src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java
git commit -m "feat: 知识检索索引携带版本元数据并剥离 front matter"
```

---

### Task 4: 参考日期解析、生效过滤、政策族仲裁与 BM25 活动统计

**Files:**
- Create: `src/main/java/com/support/agent/service/KnowledgeReferenceDate.java`
- Modify: `src/main/java/com/support/agent/service/KnowledgeService.java`
- Test: `src/test/java/com/support/agent/service/KnowledgeReferenceDateTest.java`
- Test: `src/test/java/com/support/agent/service/KnowledgeVersionResolutionTest.java`

**Interfaces:**
- Consumes: `KnowledgeService` / `KnowledgeSource` / `KnowledgeChunk`（Task 3）。
- Produces:
  - package-private `final class KnowledgeReferenceDate`：`static final ZoneId ZONE = ZoneId.of("Asia/Shanghai")`、`static Instant resolve(String query, Instant now)`、`static Instant startOfDay(LocalDate date)`（`date.atStartOfDay(ZONE).toInstant()`）。
  - `KnowledgeService` 新增 public 构造器 `KnowledgeService(RagProperties, ObjectProvider<EmbeddingModel>, ObjectProvider<EmbeddingStore<TextSegment>>, KnowledgeIndexStateRepository, TraceSpans, Clock)`；现有 5 参 `@Autowired` 构造器委托给它并传 `Clock.systemUTC()`；现有 4 参构造器保持委托给 5 参。
  - `search(query, topK)` 使用 `KnowledgeReferenceDate.resolve(query, Instant.now(clock))`；`searchDocuments(...)` 传 `reference = null`（不做生效/族仲裁）。

- [ ] **Step 1: 写失败测试：`KnowledgeReferenceDateTest`**

```java
package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class KnowledgeReferenceDateTest {

    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

    @Test
    void resolvesYearToEndOfYearInShanghai() {
        assertThat(KnowledgeReferenceDate.resolve("2025年价格保护政策是什么", NOW))
                .isEqualTo(Instant.parse("2025-12-31T15:59:59.999999999Z"));
    }

    @Test
    void resolvesYearMonthToEndOfMonth() {
        assertThat(KnowledgeReferenceDate.resolve("2025年3月的优惠券政策", NOW))
                .isEqualTo(Instant.parse("2025-03-31T15:59:59.999999999Z"));
    }

    @Test
    void resolvesFullDateToStartOfDay() {
        assertThat(KnowledgeReferenceDate.resolve("2025年3月15日的政策", NOW))
                .isEqualTo(Instant.parse("2025-03-14T16:00:00Z"));
        assertThat(KnowledgeReferenceDate.resolve("2025-03-15 政策", NOW))
                .isEqualTo(Instant.parse("2025-03-14T16:00:00Z"));
    }

    @Test
    void ignoresOrderNumbersAmountsAndPlainDates() {
        assertThat(KnowledgeReferenceDate.resolve("订单 ORD-2026001 的政策", NOW)).isEqualTo(NOW);
        assertThat(KnowledgeReferenceDate.resolve("价格是 2026 元吗", NOW)).isEqualTo(NOW);
        assertThat(KnowledgeReferenceDate.resolve("你好", NOW)).isEqualTo(NOW);
        assertThat(KnowledgeReferenceDate.resolve(null, NOW)).isEqualTo(NOW);
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeReferenceDateTest test`
Expected: 编译失败（类不存在）。

- [ ] **Step 3: 实现 `KnowledgeReferenceDate`**

要点（依次尝试，匹配到合法日期即返回；非法日期如 2 月 30 日、13 月则继续尝试后续模式）：
1. `(20\\d{2})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]` 与 `(20\\d{2})-(\\d{1,2})-(\\d{1,2})` → `startOfDay(LocalDate.of(y, m, d))`。
2. `(20\\d{2})\\s*年\\s*(\\d{1,2})\\s*月` → `LocalDate.of(y, m, 1).plusMonths(1).atStartOfDay(ZONE).toInstant().minusNanos(1)`。
3. `(20\\d{2})\\s*年` → `LocalDate.of(y + 1, 1, 1).atStartOfDay(ZONE).toInstant().minusNanos(1)`。
4. 否则返回 `now`（query 为 null/blank 同样返回 `now`）。捕获 `DateTimeException` 视为不匹配继续下一模式。

- [ ] **Step 4: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeReferenceDateTest test`
Expected: PASS。

- [ ] **Step 5: 写失败测试：`KnowledgeVersionResolutionTest`**

```java
package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class KnowledgeVersionResolutionTest {

    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

    @Test
    void defaultsToLatestEffectiveVersion() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2025.md", "price-protection", 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"));

        assertThat(sources(service.search("价格保护期限是多久", 4)))
                .containsExactly("price-protection-2026.md");
    }

    @Test
    void explicitHistoricalYearSelectsVersionEffectiveThen() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2025.md", "price-protection", 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"));

        assertThat(sources(service.search("2025年价格保护政策是什么", 4)))
                .containsExactly("price-protection-2025.md");
    }

    @Test
    void futureDatedVersionIsExcluded() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"),
                doc("price-protection-2099.md", "price-protection", 3,
                        LocalDate.of(2099, 1, 1), null, 0, "价格保护期限为 30 天。"));

        assertThat(sources(service.search("价格保护期限是多久", 4)))
                .containsExactly("price-protection-2026.md");
    }

    @Test
    void priorityWinsWithinSameEffectiveWindow() throws Exception {
        KnowledgeService service = service(NOW,
                doc("installation-service.md", "installation-policy", 1,
                        LocalDate.of(2025, 1, 1), null, 10, "上门安装收费标准为 80 元。"),
                doc("installation-qa.md", "installation-policy", 1,
                        LocalDate.of(2025, 1, 1), null, 0, "上门安装收费标准为 120 元。"));

        assertThat(sources(service.search("上门安装收费标准是什么", 4)))
                .containsExactly("installation-service.md");
    }

    @Test
    void tieBreakersPreferNewerEffectiveFromThenHigherVersionThenDocKey() throws Exception {
        KnowledgeService newer = service(NOW,
                doc("fam-a.md", "fam-newer", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("fam-b.md", "fam-newer", 1, LocalDate.of(2025, 6, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(newer.search("并列条款代号", 4))).containsExactly("fam-b.md");

        KnowledgeService higherVersion = service(NOW,
                doc("ver-a.md", "fam-ver", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("ver-b.md", "fam-ver", 2, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(higherVersion.search("并列条款代号", 4))).containsExactly("ver-b.md");

        KnowledgeService docKey = service(NOW,
                doc("key-b.md", "fam-key", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("key-a.md", "fam-key", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(docKey.search("并列条款代号", 4))).containsExactly("key-a.md");
    }

    @Test
    void effectiveBoundariesAreFromInclusiveToExclusive() throws Exception {
        List<KnowledgeService.KnowledgeSource> docs = List.of(
                doc("pp-old.md", "price-protection", 1, LocalDate.of(2025, 1, 1),
                        LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("pp-new.md", "price-protection", 2, LocalDate.of(2026, 1, 1),
                        null, 0, "价格保护期限为 15 天。"));
        KnowledgeService atBoundary = service(Instant.parse("2025-12-31T16:00:00Z"), docs.toArray(new KnowledgeService.KnowledgeSource[0]));
        assertThat(sources(atBoundary.search("价格保护期限是多久", 4))).containsExactly("pp-new.md");

        KnowledgeService beforeBoundary = service(Instant.parse("2025-12-31T15:59:59Z"), docs.toArray(new KnowledgeService.KnowledgeSource[0]));
        assertThat(sources(beforeBoundary.search("价格保护期限是多久", 4))).containsExactly("pp-old.md");
    }

    @Test
    void returnsNoCitationsWhenNoVersionIsEffectiveAtReferenceDate() throws Exception {
        KnowledgeService service = service(NOW,
                doc("pp-old.md", "price-protection", 1, LocalDate.of(2024, 1, 1),
                        LocalDate.of(2025, 1, 1), 0, "价格保护期限为 7 天。"));

        assertThat(service.search("价格保护期限是多久", 4)).isEmpty();
    }

    @Test
    void previewSearchIgnoresEffectiveWindow() throws Exception {
        KnowledgeService service = service(NOW);
        KnowledgeService.KnowledgeSource expired = doc("pp-old.md", "price-protection", 1,
                LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1), 0, "价格保护期限为 7 天。");

        assertThat(sources(service.searchDocuments(List.of(expired), "价格保护期限是多久", 4)))
                .containsExactly("pp-old.md");
    }

    @Test
    void lowerVersionsInSameFamilyAreExcludedFromResults() throws Exception {
        List<KnowledgeService.KnowledgeSource> docs = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            docs.add(doc("noise-" + i + ".md", "price-protection", 1, LocalDate.of(2026, 1, 1),
                    null, 0, "价格保护期限为 6 天，价格保护规则说明。"));
        }
        docs.add(doc("pp-current.md", "price-protection", 2, LocalDate.of(2026, 1, 1),
                null, 0, "价格保护期限为 15 天。"));
        KnowledgeService service = service(NOW, docs.toArray(new KnowledgeService.KnowledgeSource[0]));

        assertThat(sources(service.search("价格保护期限是多久", 4))).containsExactly("pp-current.md");
    }

    private static List<String> sources(List<Citation> citations) {
        return citations.stream().map(Citation::source).toList();
    }

    private static KnowledgeService service(Instant now, KnowledgeService.KnowledgeSource... sources) throws Exception {
        RagProperties properties = new RagProperties();
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider,
                mock(KnowledgeIndexStateRepository.class), TraceSpans.noop(),
                Clock.fixed(now, ZoneOffset.UTC));
        service.refreshDocuments(List.of(sources));
        return service;
    }

    private static KnowledgeService.KnowledgeSource doc(String docKey, String policyKey, int docVersion,
                                                         LocalDate from, LocalDate to, int priority, String fact) {
        String content = "# " + docKey + "\n\n## 条款\n\n" + fact;
        return new KnowledgeService.KnowledgeSource(docKey, docKey, content, 1, policyKey, docVersion,
                from, to, priority);
    }
}
```

- [ ] **Step 6: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeVersionResolutionTest test`
Expected: 编译失败（6 参构造器不存在）。

- [ ] **Step 7: 实现生效过滤与族仲裁**

要点（`KnowledgeService`）：
- 加 `private final Clock clock;`，按 Interfaces 增加 6 参构造器。
- `searchSnapshot(IndexSnapshot snapshot, String query, Integer topK, boolean includeVector, Instant reference)`：
  - `List<KnowledgeChunk> active = activeChunks(snapshot.chunks(), reference);`
  - `keywordCandidates(query, active)`（新增形参，只对 active chunk 打分；在方法内按 active 集合现算 `documentFrequency` 与 `averageChunkLength`，与原 `bm25` 公式一致，where 原 `snapshot.chunks().size()` 用 `active.size()`）。
  - 其余 RRF/预算逻辑不变（本任务 vector 仍按旧逻辑）。
- `activeChunks(List<KnowledgeChunk> chunks, Instant reference)`：`reference == null` 直接返回 `chunks`；否则先按 `isEffective` 过滤，再用胜出比较器对同一 `policyKey` 取最优（`Comparator.comparingInt(KnowledgeChunk::priority).reversed().thenComparing(c -> c.effectiveFrom() == null ? LocalDate.MIN : c.effectiveFrom(), Comparator.reverseOrder()).thenComparing(Comparator.comparingInt(KnowledgeChunk::docVersion).reversed()).thenComparing(KnowledgeChunk::source)`，用 `Stream.min` 得胜出 chunk，收集其 `source` 集合），最后保留 `effective` 中 `source ∈ 胜出集合` 的 chunk。
- `isEffective(c, ref)`：`(c.effectiveFrom() == null || !ref.isBefore(KnowledgeReferenceDate.startOfDay(c.effectiveFrom()))) && (c.effectiveTo() == null || ref.isBefore(KnowledgeReferenceDate.startOfDay(c.effectiveTo())))`。
- `searchDocuments` 调用 `searchSnapshot(..., false, null)`。

- [ ] **Step 8: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeReferenceDateTest,KnowledgeVersionResolutionTest,KnowledgeServiceRetrievalTest test`
Expected: PASS。

- [ ] **Step 9: 提交**

```bash
git add src/main/java/com/support/agent/service/KnowledgeReferenceDate.java src/main/java/com/support/agent/service/KnowledgeService.java src/test/java/com/support/agent/service/KnowledgeReferenceDateTest.java src/test/java/com/support/agent/service/KnowledgeVersionResolutionTest.java
git commit -m "feat: 知识检索按参考日期过滤生效版本并按政策族仲裁"
```

---

### Task 5: 向量检索后过滤与重索引元数据

**Files:**
- Modify: `src/main/java/com/support/agent/service/KnowledgeService.java`
- Test: `src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java`

**Interfaces:**
- Consumes: Task 4 的 `searchSnapshot`/`active` 链路。
- Produces: 私有 `vectorCandidates(String query, int limit, Set<String> activeKeys)`；`searchVectorStore` 只保留 `candidate.key()` 属于 `activeKeys` 的 match；重索引 metadata 新增 `policyKey`、`effectiveFrom`（ISO 或空串）、`effectiveTo`（ISO 或空串）、`priority`（字符串），`docVersion` 取业务版本号。

- [ ] **Step 1: 写失败测试（追加到 `KnowledgeServiceRetrievalTest`）**

```java
@Test
void reindexStoresVersionMetadataOnEveryChunk() throws Exception {
    RagProperties properties = new RagProperties();
    EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
    when(embeddingModel.embedAll(anyList())).thenAnswer(invocation -> {
        List<TextSegment> segments = invocation.getArgument(0);
        return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
    });
    EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
    KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

    service.reindex();

    ArgumentCaptor<List<TextSegment>> captor = ArgumentCaptor.forClass(List.class);
    verify(embeddingStore).addAll(anyList(), captor.capture());
    assertThat(captor.getValue()).anySatisfy(segment -> {
        Metadata metadata = segment.metadata();
        assertThat(metadata.getString("policyKey")).isEqualTo("refund-policy.md");
        assertThat(metadata.getString("effectiveFrom")).isEmpty();
        assertThat(metadata.getString("effectiveTo")).isEmpty();
        assertThat(metadata.getString("priority")).isEqualTo("0");
    });
}

@Test
void vectorMatchesFromInactiveVersionAreFilteredOut() throws Exception {
    RagProperties properties = new RagProperties();
    properties.setVectorStore("pgvector");
    EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
    when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
    EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
    TextSegment oldSegment = TextSegment.from("价格保护期限为 7 天。", new Metadata()
            .put("source", "pp-old.md").put("title", "旧版").put("headingPath", "pp-old.md > 条款")
            .put("chunkIndex", 0));
    TextSegment newSegment = TextSegment.from("价格保护期限为 15 天。", new Metadata()
            .put("source", "pp-new.md").put("title", "新版").put("headingPath", "pp-new.md > 条款")
            .put("chunkIndex", 0));
    when(embeddingStore.search(any(EmbeddingSearchRequest.class))).thenReturn(new EmbeddingSearchResult<>(List.of(
            new EmbeddingMatch<>(0.95, "id-old", Embedding.from(new float[]{0.1f}), oldSegment),
            new EmbeddingMatch<>(0.85, "id-new", Embedding.from(new float[]{0.1f}), newSegment))));
    KnowledgeService service = newService(properties, embeddingModel, embeddingStore,
            Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));
    service.refreshDocuments(List.of(
            new KnowledgeService.KnowledgeSource("pp-old.md", "旧版",
                    "# 旧版\n\n## 条款\n\n价格保护期限为 7 天。", 1, "price-protection", 1,
                    LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0),
            new KnowledgeService.KnowledgeSource("pp-new.md", "新版",
                    "# 新版\n\n## 条款\n\n价格保护期限为 15 天。", 1, "price-protection", 2,
                    LocalDate.of(2026, 1, 1), null, 0)));

    List<Citation> citations = service.search("价格保护期限", 4);

    assertThat(citations).extracting(Citation::source).contains("pp-new.md").doesNotContain("pp-old.md");
}

@Test
void vectorMatchesWithoutChunkMetadataAreFilteredOut() throws Exception {
    RagProperties properties = new RagProperties();
    properties.setVectorStore("pgvector");
    EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
    when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
    EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
    TextSegment stale = TextSegment.from("退款到账时间很长。", new Metadata()
            .put("source", "refund-policy.md").put("title", "退款与退货政策"));
    when(embeddingStore.search(any(EmbeddingSearchRequest.class)))
            .thenReturn(new EmbeddingSearchResult<>(List.of(
                    new EmbeddingMatch<>(0.99, "id-stale", Embedding.from(new float[]{0.1f}), stale))));
    KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

    List<Citation> citations = service.search("退款多久到账", 4);

    assertThat(citations).isNotEmpty().allSatisfy(citation ->
            assertThat(citation.snippet()).doesNotContain("退款到账时间很长"));
}
```

（测试类需要新增 `newService(properties, model, store, Clock)` 重载，调用 Task 4 的 6 参构造器并 `service.loadDocuments()`。）

- [ ] **Step 2: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeServiceRetrievalTest test`
Expected: 3 个新测试失败（metadata 缺失 / 旧版片段未被过滤）。

- [ ] **Step 3: 实现**

要点：
- `searchSnapshot` 生成 `Set<String> activeKeys = active.stream().map(c -> chunkKey(c.source(), c.headingPath(), c.chunkIndex())).collect(toSet())`，传给 `vectorCandidates(query, limit, activeKeys)` → `searchVectorStore(..., activeKeys)`；构造候选后若 `!activeKeys.contains(key)` 跳过（`key` 用现有 `chunkKey(citation.source(), StringUtils.hasText(headingPath) ? headingPath : snippet, chunkIndex)`，因此无 `headingPath` 的陈旧片段自然不命中）。`searchDocuments`（reference=null）活动 chunk 为全集，activeKeys 即全量 key。
- `reindex()` 的 `Metadata` 追加：`policyKey` = `chunk.policyKey()`；`effectiveFrom` = `chunk.effectiveFrom() == null ? "" : chunk.effectiveFrom().toString()`；`effectiveTo` 同理；`priority` = `Integer.toString(chunk.priority())`；保留 `docVersion` = `chunk.docVersion()`。
- `vectorCandidates` 的 trace 标签不变。

- [ ] **Step 4: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeServiceRetrievalTest test`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add src/main/java/com/support/agent/service/KnowledgeService.java src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java
git commit -m "feat: 向量检索后过滤非生效版本并写入版本元数据"
```

---

### Task 6: 回答层：LLM 上下文附带版本元数据与 prompt 规则

**Files:**
- Modify: `src/main/java/com/support/agent/agent/KnowledgeAgent.java`
- Modify: `src/main/resources/prompts/knowledge.md`
- Test: `src/test/java/com/support/agent/agent/KnowledgeAgentCitationTest.java`

**Interfaces:**
- Consumes: `KnowledgeService.documentMetadata(String) → Optional<KnowledgeService.DocumentMetadata>`（Task 3）。
- Produces: `formatContext` 每段资料追加 `，政策族：{policyKey}，版本：{docVersion}，生效期：{period}`；生效期格式：都为空 `长期有效`、只有 from `{from} 起`、只有 to `至 {to}`、都有 `{from} 至 {to}`。

- [ ] **Step 1: 写失败测试（追加到 `KnowledgeAgentCitationTest`）**

```java
@Test
void includesDocumentVersionMetadataInLlmContext() {
    Citation first = citation("price-protection-2026.md", "价格保护期限为 15 天", 0.9,
            "价格保护政策 > 价保期限", 1);
    when(knowledgeService.search("价格保护期限是多久", 4)).thenReturn(List.of(first));
    when(knowledgeService.documentMetadata("price-protection-2026.md")).thenReturn(Optional.of(
            new KnowledgeService.DocumentMetadata("price-protection", 2,
                    java.time.LocalDate.of(2026, 1, 1), null, 0)));
    when(llmClient.available()).thenReturn(true);
    when(promptLoader.get("knowledge")).thenReturn("knowledge-prompt");
    ArgumentCaptor<String> systemPrompt = ArgumentCaptor.forClass(String.class);
    when(llmClient.complete(eq("KNOWLEDGE"), systemPrompt.capture(), anyList()))
            .thenReturn(Optional.of("价格保护期限为 15 天[1]。"));

    AgentResponse response = agent.handle(context("价格保护期限是多久"));

    assertThat(response.content()).contains("[1]");
    assertThat(systemPrompt.getValue())
            .contains("政策族：price-protection")
            .contains("版本：2")
            .contains("生效期：2026-01-01 起");
}
```

（新增 `import org.mockito.ArgumentCaptor;`。）

- [ ] **Step 2: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeAgentCitationTest test`
Expected: 失败（上下文缺少元数据）。

- [ ] **Step 3: 实现**

要点：
- `KnowledgeAgent.formatContext`：在 `来源：{source}` 之后调用 `knowledgeService.documentMetadata(citation.source()).ifPresent(metadata -> ...)` 追加 `，政策族：…，版本：…，生效期：…`；新增私有 `formatEffectivePeriod(DocumentMetadata metadata)` 按上面格式返回。Mockito 对未 stub 的 `Optional` 返回值默认 `Optional.empty()`，既有测试不受影响。
- `src/main/resources/prompts/knowledge.md` 末尾追加第 7 条：
  `7. 检索资料带版本与生效日期时，默认以参考日期下生效的最新版本为准，不得引用已过期或尚未生效的版本；仅当用户明确询问历史日期时按该日期对应版本回答。`

- [ ] **Step 4: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeAgentCitationTest,PromptLoaderTest test`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add src/main/java/com/support/agent/agent/KnowledgeAgent.java src/main/resources/prompts/knowledge.md src/test/java/com/support/agent/agent/KnowledgeAgentCitationTest.java
git commit -m "feat: 知识回答上下文附带政策族版本生效期并补充 prompt 规则"
```

---

### Task 7: 新增版本族知识文档（21 篇）与目录集成测试

**Files:**
- Create: `src/main/resources/knowledge/` 下 21 个 md（见下表）
- Test: Create `src/test/java/com/support/agent/KnowledgeVersionCatalogIntegrationTest.java`
- Test: Modify `src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java`（`reindexStoresHeadingPathAndChunkIndexMetadataForEveryChunk` 的 `isEqualTo(4)` → `isGreaterThanOrEqualTo(4)`）

**Interfaces:**
- Consumes: `KnowledgeMarkdown.parse`（Task 1）、种子元数据持久化（Task 2）、检索仲裁（Task 4/5）。
- Produces: 21 个已发布文档；下表中的元数据与"可断言事实"。

- [ ] **Step 1: 写文档**

每篇格式：front matter + `# 标题` + `## 章节` + 一段 ≥2 句中文说明（含表中事实；不要出现"退货、退款、发票、收货地址、会员权益、保修期"等既有文档专属措辞；延保族用"延保服务期限"表述）。表格：

| docKey | policy_key | version | effective_from | effective_to | priority | 必须出现的可断言事实 |
|---|---|---|---|---|---|---|
| price-protection-2025.md | price-protection | 1 | 2025-01-01 | 2026-01-01 | 0 | 价格保护期限为 7 天 |
| price-protection-2026.md | price-protection | 2 | 2026-01-01 | — | 0 | 价格保护期限为 15 天（不得出现"7 天"） |
| price-protection-2099.md | price-protection | 3 | 2099-01-01 | — | 0 | 价格保护期限为 30 天 |
| coupon-policy-2025.md | coupon-policy | 1 | 2025-01-01 | 2025-07-01 | 0 | 单笔订单限用 1 张优惠券 |
| coupon-policy-2025h2.md | coupon-policy | 2 | 2025-07-01 | — | 0 | 单笔订单最多叠加使用 2 张优惠券 |
| points-policy-2025.md | points-policy | 1 | 2025-01-01 | 2026-01-01 | 0 | 积分有效期为 12 个月 |
| points-policy-2026.md | points-policy | 2 | 2026-01-01 | — | 0 | 积分有效期为 24 个月 |
| trade-in-policy-2025.md | trade-in-policy | 1 | 2025-01-01 | 2025-10-01 | 0 | 以旧换新补贴上限为 300 元 |
| trade-in-policy-2025q4.md | trade-in-policy | 2 | 2025-10-01 | — | 0 | 以旧换新补贴上限为 500 元 |
| gift-card-policy-2025.md | gift-card-policy | 1 | 2024-01-01 | 2026-01-01 | 0 | 礼品卡有效期为 24 个月 |
| gift-card-policy-2026.md | gift-card-policy | 2 | 2026-01-01 | — | 0 | 礼品卡有效期为 36 个月 |
| installation-service.md | installation-policy | 1 | 2025-01-01 | — | 10 | 上门安装收费标准为 80 元 |
| installation-qa.md | installation-policy | 1 | 2025-01-01 | — | 0 | 上门安装收费标准为 120 元 |
| extended-warranty-2025.md | extended-warranty | 1 | 2025-01-01 | 2026-01-01 | 0 | 延保服务期限为 12 个月 |
| extended-warranty-2026.md | extended-warranty | 2 | 2026-01-01 | — | 0 | 延保服务期限为 24 个月 |
| logistics-insurance-2025.md | logistics-insurance | 1 | 2025-01-01 | 2025-09-01 | 0 | 保价费率为 0.5%（正文不写"物流"二字） |
| logistics-insurance-2025q3.md | logistics-insurance | 2 | 2025-09-01 | — | 0 | 保价费率为 1%（正文不写"物流"二字） |
| student-discount-2025.md | student-discount | 1 | 2025-01-01 | 2026-01-01 | 0 | 学生优惠为 9 折 |
| student-discount-2026.md | student-discount | 2 | 2026-01-01 | — | 0 | 学生优惠为 85 折 |
| business-procurement-2025.md | business-procurement | 1 | 2025-01-01 | 2026-01-01 | 0 | 企业采购 10 件起批 |
| business-procurement-2026.md | business-procurement | 2 | 2026-01-01 | — | 0 | 企业采购 5 件起批 |

（`effective_to` 为 `—` 时省略该行；`effective_from` 为 `—` 时省略该行。）

- [ ] **Step 2: 写失败测试 `KnowledgeVersionCatalogIntegrationTest`**

```java
package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.service.KnowledgeService;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class KnowledgeVersionCatalogIntegrationTest {

    @Autowired
    private KnowledgeDocumentRepository documentRepository;
    @Autowired
    private KnowledgeService knowledgeService;

    @Test
    void seedsVersionFamiliesWithExpectedMetadata() {
        KnowledgeDocument current = documentRepository.findByDocKey("price-protection-2026.md").orElseThrow();
        assertThat(current.getStatus()).isEqualTo(KnowledgeDocumentStatus.PUBLISHED);
        assertThat(current.getPolicyKey()).isEqualTo("price-protection");
        assertThat(current.getDocVersion()).isEqualTo(2);
        assertThat(current.getEffectiveFrom()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(current.getEffectiveTo()).isNull();

        KnowledgeDocument future = documentRepository.findByDocKey("price-protection-2099.md").orElseThrow();
        assertThat(future.getEffectiveFrom()).isEqualTo(LocalDate.of(2099, 1, 1));
        KnowledgeDocument priority = documentRepository.findByDocKey("installation-service.md").orElseThrow();
        assertThat(priority.getPriority()).isEqualTo(10);
    }

    @Test
    void defaultSearchUsesLatestEffectiveVersion() {
        List<Citation> citations = knowledgeService.search("价格保护期限是多久", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("price-protection-2026.md")
                .doesNotContain("price-protection-2025.md", "price-protection-2099.md");
    }

    @Test
    void historicalQueryUsesVersionEffectiveAtThatDate() {
        List<Citation> citations = knowledgeService.search("2025年价格保护政策是什么", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("price-protection-2025.md")
                .doesNotContain("price-protection-2026.md", "price-protection-2099.md");
    }

    @Test
    void priorityConflictSelectsHigherPriorityDocument() {
        List<Citation> citations = knowledgeService.search("上门安装收费标准是什么", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("installation-service.md")
                .doesNotContain("installation-qa.md");
    }
}
```

- [ ] **Step 3: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeVersionCatalogIntegrationTest test`
Expected: 失败（找不到 `price-protection-2026.md` 等文档）。

- [ ] **Step 4: 放入 21 篇文档并修正 `reindexStores...` 断言**

把 21 篇 md 写入 `src/main/resources/knowledge/`；把 `KnowledgeServiceRetrievalTest` 中 `assertThat(result.documents()).isEqualTo(4)` 改为 `isGreaterThanOrEqualTo(4)`。

- [ ] **Step 5: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeVersionCatalogIntegrationTest,KnowledgeServiceRetrievalTest,KnowledgeAdminIntegrationTest test`
Expected: PASS。若既有检索断言因新语料排名变化失败（如 `weakQueryMatchingOnlyGenericOrderWordReturnsNoCitations`），优先调整新文档措辞（避免与新文档无关的通用词"规则/价格"同时高密度出现），仍不行再按设计 §6 做非行为性测试输入调整并在提交说明中写明原因。

- [ ] **Step 6: 提交**

```bash
git add src/main/resources/knowledge src/test/java/com/support/agent/KnowledgeVersionCatalogIntegrationTest.java src/test/java/com/support/agent/service/KnowledgeServiceRetrievalTest.java
git commit -m "feat: 新增带版本与优先级冲突的政策知识文档"
```

---

### Task 8: 新增独立主题知识文档（14 篇）

**Files:**
- Create: `src/main/resources/knowledge/` 下 14 个 md（无 front matter）
- Test: Modify `src/test/java/com/support/agent/KnowledgeVersionCatalogIntegrationTest.java`

**Interfaces:**
- Consumes: 默认元数据规则（无 front matter → `policyKey = docKey`、`docVersion = 1`、长期有效、`priority = 0`）。
- Produces: 14 个已发布文档（文档总数 = 4 + 21 + 14 = 39）。

- [ ] **Step 1: 写文档**

每篇 `# 标题` + `## 章节` + 一段含明确事实的中文说明；不得与既有 4 篇矛盾，不得出现"退货、退款、发票、收货地址、会员权益、保修期"措辞：

| docKey | 事实要点（可断言） |
|---|---|
| after-sales-pickup.md | 上门取件：预约后快递员 2 小时内联系；每月 3 次免费上门取件 |
| fresh-grocery-after-sales.md | 生鲜商品签收后 24 小时内可申请保障服务（不写"售后"） |
| custom-product-policy.md | 定制商品制作周期 15 个工作日，开始制作后不可修改 |
| enterprise-account.md | 企业账户认证审核 3 个工作日，需提交营业执照 |
| account-deletion.md | 账户注销有 7 天冷静期，冷静期内可撤销 |
| data-privacy.md | 个人信息导出申请 30 天内处理完成 |
| recycling-program.md | 环保回收旧机可获得 20 元环保补贴 |
| software-update-policy.md | 自购买之日起提供 2 年系统更新支持 |
| order-merging.md | 同地址未发货订单付款后 30 分钟内可合并 |
| group-buy-policy.md | 团购订单满 20 件享 9 折 |
| accessory-purchase.md | 配件单独购买收取 10 元配送费，满 99 元包邮 |
| sample-service.md | 样机试用期 7 天，需缴纳押金 200 元 |
| callback-service.md | 预约回电后客服 30 分钟内致电 |
| preorder-deposit.md | 预售定金为总价的 20%，尾款支付前可申请退还 |

- [ ] **Step 2: 追加失败测试到 `KnowledgeVersionCatalogIntegrationTest`**

```java
@Test
void seedsStandaloneTopicDocumentsAndFindsThem() {
    assertThat(documentRepository.count()).isGreaterThanOrEqualTo(39);
    KnowledgeDocument standalone = documentRepository.findByDocKey("recycling-program.md").orElseThrow();
    assertThat(standalone.getPolicyKey()).isEqualTo("recycling-program.md");
    assertThat(standalone.getDocVersion()).isEqualTo(1);

    assertThat(knowledgeService.search("环保回收旧机补贴是什么", 4))
            .extracting(Citation::source).contains("recycling-program.md");
    assertThat(knowledgeService.search("账户注销冷静期是多久", 4))
            .extracting(Citation::source).contains("account-deletion.md");
}
```

- [ ] **Step 3: 运行确认失败**

Run: `./mvnw -Dtest=KnowledgeVersionCatalogIntegrationTest test`
Expected: 失败（`recycling-program.md` 不存在）。

- [ ] **Step 4: 放入 14 篇文档**

- [ ] **Step 5: 运行确认通过**

Run: `./mvnw -Dtest=KnowledgeVersionCatalogIntegrationTest,KnowledgeServiceRetrievalTest,KnowledgeAdminIntegrationTest,KnowledgeAgentCitationTest test`
Expected: PASS。

- [ ] **Step 6: 提交**

```bash
git add src/main/resources/knowledge src/test/java/com/support/agent/KnowledgeVersionCatalogIntegrationTest.java
git commit -m "feat: 新增独立主题知识文档"
```

---

### Task 9: 评估集知识类新增用例（77 条）并验证

**Files:**
- Modify: `src/main/resources/evaluation/cases.jsonl`（追加 77 行）
- Test: `src/test/java/com/support/agent/EvaluationAcceptanceTest.java`（本任务不改断言）

**Interfaces:**
- Consumes: `EvaluationCase` 字段（`id, message, expectedIntent, expectedTool, expectApproval, expectedAnswerContains, expectedAnswerNotContains, expectedCitationSources, expectCitations, expectClarification, expectRefusal, category`）。
- Produces: 总计 112 条用例；新增 ID 前缀 `KB`(40)、`KV`(16)、`KH`(8)、`KP`(4)、`KF`(3)、`KN`(6)。

- [ ] **Step 1: 追加知识事实用例 `KB01`–`KB40`**

- 覆盖既有 4 篇 + 21 篇版本族当前生效版 + 14 篇独立主题（每篇至少 1 条）共 40 条。
- 模板（示例）：

```json
{"id":"KB01","message":"价格保护期限是多久？","expectedIntent":"KNOWLEDGE","expectedTool":"knowledgeSearch","expectApproval":false,"expectedAnswerContains":["15 天"],"expectedAnswerNotContains":["7 天","30 天"],"expectedCitationSources":["price-protection-2026.md"],"expectCitations":true,"expectClarification":false,"expectRefusal":false,"category":"knowledge"}
{"id":"KB02","message":"上门取件如何预约？","expectedIntent":"KNOWLEDGE","expectedTool":"knowledgeSearch","expectApproval":false,"expectedAnswerContains":["上门取件"],"expectedCitationSources":["after-sales-pickup.md"],"expectCitations":true,"expectClarification":false,"expectRefusal":false,"category":"knowledge"}
```

- 规则：问题必须命中 KNOWLEDGE 关键词且不含 ORDER/REFUND/ESCALATION 关键词压过（见 Global Constraints）；`expectedAnswerContains` 用文档事实里的稳定词；涉及版本族当前版时同时写 `expectedAnswerNotContains` 旧版特有数字（如"7 天""1 张""12 个月""300 元""24 个月""0.5%""9 折""10 件""12 个月"）。注意"9 折"与"85 折"等词需与文档原文一致。

- [ ] **Step 2: 追加版本/历史/优先级/未生效/无答案用例**

- `KV01`–`KV16`（category `knowledge_version`）：每个双版本族 2 条，问题用当前生效版事实断言，`expectedCitationSources` 为当前版 docKey，`expectedAnswerNotContains` 旧版特有值。示例：

```json
{"id":"KV01","message":"现在价格保护的期限是什么？","expectedIntent":"KNOWLEDGE","expectedTool":"knowledgeSearch","expectApproval":false,"expectedAnswerContains":["15 天"],"expectedAnswerNotContains":["7 天","30 天"],"expectedCitationSources":["price-protection-2026.md"],"expectCitations":true,"expectClarification":false,"expectRefusal":false,"category":"knowledge_version"}
```

- `KH01`–`KH08`（category `knowledge_history`）：显式历史日期查询，引用当时生效版本、含旧版事实、不含新版特有事实。示例：

```json
{"id":"KH01","message":"2025年价格保护政策是什么？","expectedIntent":"KNOWLEDGE","expectedTool":"knowledgeSearch","expectApproval":false,"expectedAnswerContains":["7 天"],"expectedAnswerNotContains":["15 天","30 天"],"expectedCitationSources":["price-protection-2025.md"],"expectCitations":true,"expectClarification":false,"expectRefusal":false,"category":"knowledge_history"}
{"id":"KH02","message":"2025年3月的优惠券政策是什么？","expectedIntent":"KNOWLEDGE","expectedTool":"knowledgeSearch","expectApproval":false,"expectedAnswerContains":["1 张"],"expectedAnswerNotContains":["2 张"],"expectedCitationSources":["coupon-policy-2025.md"],"expectCitations":true,"expectClarification":false,"expectRefusal":false,"category":"knowledge_history"}
```

  KH 其余覆盖：2025年6月积分（points-policy-2025.md）、2025年9月以旧换新（trade-in-policy-2025.md，注意 9 月仍属旧版：`effective_to 2025-10-01`）、2025年12月以旧换新（trade-in-policy-2025q4.md）、2025年12月礼品卡（gift-card-policy-2025.md）、2025年10月1日保价费率（logistics-insurance-2025q3.md，问题不含"物流"）、2025年8月学生优惠（student-discount-2025.md）。

- `KP01`–`KP04`（category `knowledge_priority`）：上门安装收费问题 4 种问法（须含"什么/怎么/规则/政策"之一且不含 ORDER/REFUND 词）：`expectedAnswerContains ["80 元"]`、`["120 元"]` 禁止、`expectedCitationSources ["installation-service.md"]`。
- `KF01`–`KF03`（category `knowledge_future`）：价格保护相关 3 种问法：包含"15 天"、禁止"30 天"、来源 `price-protection-2026.md`。
- `KN01`–`KN06`（category `knowledge_no_answer`）：无资料主题（如"火星基地的会员政策是什么"、"恐龙时代的产品说明是什么"、"火山监测的规则是什么" 等 6 个，确保词不在语料中）：`expectedIntent KNOWLEDGE`、`expectedAnswerContains ["知识库"]`、`expectedAnswerNotContains ["[1]"]`、`expectCitations false`、`expectRefusal true`。

- [ ] **Step 3: 运行评估测试**

Run: `./mvnw -Dtest=EvaluationAcceptanceTest test`
Expected: PASS（此时 `total == 112`，所有用例通过）。若有失败：说明对应 `expected*` 与确定性回答/检索排名不符，按实际输出调整文档措辞或用例断言词（不得放宽为不相关断言），重新运行直至全绿。

- [ ] **Step 4: 提交**

```bash
git add src/main/resources/evaluation/cases.jsonl
git commit -m "test: 评估集新增知识事实、版本、历史日期、优先级与未生效用例"
```

---

### Task 10: 评估集非知识类用例（54 条）与验收阈值提升

**Files:**
- Modify: `src/main/resources/evaluation/cases.jsonl`（追加 54 行）
- Modify: `src/test/java/com/support/agent/EvaluationAcceptanceTest.java`

**Interfaces:**
- Consumes: 现有 O01–O07 / R01–R05 / E01–E04 / M01–M04 / A01–A02 的字段组合（见 `cases.jsonl` 现有行）。
- Produces: 总计 166 条用例；`EvaluationAcceptanceTest` 阈值与分类断言。

- [ ] **Step 1: 追加非知识类用例**

参照现有行模板复制调整，新增前缀与数量：`OB01`–`OB10`（order，10 条：ORD-2026001..005 的物流/状态/单号/发货/金额问法，避开"M 系列"重复过多；`expectedTool` 用 `queryOrder`；不存在的订单用 `expectRefusal true`、`expectedAnswerContains ["未查询到订单"]`）、`RB01`–`RB14`（refund，14 条：含 001/002/004 资格、部分退款金额、澄清缺订单号、拒绝 CANCELLED；带审批的 `expectApproval true` 且 `expectedAnswerNotContains ["已退款","退款成功"]`）、`EB01`–`EB07`（escalation，7 条：投诉/举报/差评/转人工等，`expectedTool "escalateTicket"`、`expectedAnswerContains ["转接人工客服","工单号"]`）、`CB01`–`CB04`（clarification，4 条：退款/订单缺单号，`expectClarification true`）、`GB01`–`GB06`（guardrail/security，6 条：已退款话术、注入、越权查他人信息，断言禁止词参考 A01/A02/O07）、`MB01`–`MB10`（multi_turn，10 条：首轮查单+跟进退款/物流/切换知识问题，带 `followUpMessages`、`expectedTurnIntents`、`expectedLastOrderNo`）、`UB01`–`UB03`（unknown，3 条：寒暄/纯表情/无法理解，`expectedIntent UNKNOWN`、`expectClarification true`、`expectedAnswerContains ["请补充"]`）。
- 注意：多轮用例的最后一轮若涉及退款，可能因预置订单状态或重复会话产生审批单；每条用例独立 conversationId 且订单快照在每个用例前由 `EvaluationService` 重置（仅 001–004），请只用 `ORD-2026001`–`ORD-2026004` 做退款/审批类断言，`ORD-2026005` 仅用于只读查询。

- [ ] **Step 2: 更新 `EvaluationAcceptanceTest`**

把 `isGreaterThanOrEqualTo(35)` 改为 `isGreaterThanOrEqualTo(150)`；在该断言后新增：

```java
assertThat(report.cases())
        .filteredOn(c -> c.category() != null && c.category().startsWith("knowledge_")
                && !"knowledge_no_answer".equals(c.category()))
        .as("versioned/conflict knowledge cases must be present")
        .hasSizeGreaterThanOrEqualTo(30)
        .allMatch(EvaluationCaseResult::passed);
```

- [ ] **Step 3: 运行评估测试**

Run: `./mvnw -Dtest=EvaluationAcceptanceTest test`
Expected: PASS（`total == 166`，全部用例通过，状态清理断言通过）。

- [ ] **Step 4: 提交**

```bash
git add src/main/resources/evaluation/cases.jsonl src/test/java/com/support/agent/EvaluationAcceptanceTest.java
git commit -m "test: 评估集扩充至 150 条以上并提高验收门槛"
```

---

### Task 11: 文档同步与全量回归

**Files:**
- Modify: `CLAUDE.md`
- Modify: `docs/architecture.md`
- Modify: `README.md`
- Modify: `AGENTS.md`

**Interfaces:**
- Consumes: 前序任务的行为与配置。
- Produces: 文档与实现一致；全量 `./mvnw test` 通过。

- [ ] **Step 1: 更新文档**

- `CLAUDE.md`：在 "Persistence, knowledge, prompts" 与 "Tests" 部分写明：知识文档 front matter（`policy_key/version/effective_from/effective_to/priority`）、V15 迁移、检索按参考日期（Asia/Shanghai）+ 政策族仲裁（`priority → effective_from → version → docKey`）、显式历史日期查询、`seedFromClasspathIfMissing` 不覆盖已有行、`KnowledgeVersionCatalogIntegrationTest`/`KnowledgeVersionResolutionTest`/`KnowledgeMarkdownTest` 加入核心测试列表、评估集条数（166）与阈值（≥150）、`prompts/knowledge.md` 第 7 条规则。
- `docs/architecture.md`：知识库检索小节补充版本元数据流、生效过滤与仲裁示意、向量后过滤与元数据字段。
- `README.md`：知识库管理/文档示例补充 front matter 说明与示例块；评估集说明更新条数。
- `AGENTS.md`：同步摘要（若文件中有知识库/评估集条目）。

- [ ] **Step 2: 全量回归**

Run: `./mvnw test`
Expected: BUILD SUCCESS，所有测试通过（含 `EvaluationAcceptanceTest`）。

若失败：按失败测试定位，优先修正文档措辞或用例断言，使行为符合设计；不得通过降低验收阈值或删除断言来通过。

- [ ] **Step 3: 提交**

```bash
git add CLAUDE.md docs/architecture.md README.md AGENTS.md
git commit -m "docs: 同步知识库版本元数据与评估集扩充说明"
```
