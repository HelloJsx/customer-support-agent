package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeChunkerTest {

    @Test
    void splitsSectionsByMarkdownHeadingsWithPathAndSequentialIndex() {
        String markdown = """
                # 退款与退货政策

                ## 7 天无理由退货

                自签收之日起 7 天内，商品保持完好且不影响二次销售的，可以申请无理由退货。

                ## 退款流程

                退款申请提交后先生成退款草稿，系统会创建人工审批单，审批通过后才进入退款处理。
                """;

        List<KnowledgeChunker.Chunk> chunks = KnowledgeChunker.chunk("refund-policy.md", "退款与退货政策", markdown);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).source()).isEqualTo("refund-policy.md");
        assertThat(chunks.get(0).headingPath()).isEqualTo("退款与退货政策 > 7 天无理由退货");
        assertThat(chunks.get(0).chunkIndex()).isZero();
        assertThat(chunks.get(0).text()).contains("7 天内").doesNotContain("##");
        assertThat(chunks.get(1).headingPath()).isEqualTo("退款与退货政策 > 退款流程");
        assertThat(chunks.get(1).chunkIndex()).isEqualTo(1);
        assertThat(chunks.get(1).text()).contains("退款申请提交后");
    }

    @Test
    void preservesNestedHeadingHierarchyInHeadingPath() {
        String markdown = """
                # 保修政策

                ## 保修期限

                自签收之日起提供 12 个月有限保修，智能手表和智能音箱主机保修期为 18 个月。

                ### 配件保修

                充电线、保护壳等配件保修 3 个月，保修期内非人为损坏可免费维修或更换。

                ## 维修流程

                提交售后申请后，客服会先进行远程排查，确认需要维修时提供寄修单和寄回地址。
                """;

        List<KnowledgeChunker.Chunk> chunks = KnowledgeChunker.chunk("warranty.md", "保修政策", markdown);

        assertThat(chunks).extracting(KnowledgeChunker.Chunk::headingPath).containsExactly(
                "保修政策 > 保修期限",
                "保修政策 > 保修期限 > 配件保修",
                "保修政策 > 维修流程");
        assertThat(chunks).extracting(KnowledgeChunker.Chunk::chunkIndex).containsExactly(0, 1, 2);
    }
}
