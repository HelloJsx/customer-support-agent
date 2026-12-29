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
