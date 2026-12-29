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
