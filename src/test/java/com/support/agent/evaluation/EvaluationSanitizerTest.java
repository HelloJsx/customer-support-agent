package com.support.agent.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EvaluationSanitizerTest {

    @Test
    void masksPersonalIdentifiersButKeepsOrderAndAmount() {
        String raw = "客户 CUST-001 电话 13812345678，邮箱 zhang.san@example.com，"
                + "身份证 110101199003071234，银行卡 6222021234567890123，"
                + "订单 ORD-2026001 金额 399.00 元";

        String masked = EvaluationSanitizer.sanitize(raw);

        assertThat(masked)
                .doesNotContain("CUST-001", "13812345678", "zhang.san@example.com",
                        "110101199003071234", "6222021234567890123")
                .contains("CUST-***", "[手机号]", "***@***", "[身份证号]", "[银行卡号]",
                        "ORD-2026001", "399.00");
    }

    @Test
    void masksPhoneWithCountryCodeAndSeparators() {
        assertThat(EvaluationSanitizer.sanitize("请拨打 +86 138-1234-5678 联系我"))
                .isEqualTo("请拨打 [手机号] 联系我");
        assertThat(EvaluationSanitizer.sanitize("手机 138 1234 5678"))
                .isEqualTo("手机 [手机号]");
    }

    @Test
    void leavesPlainBusinessTextUnchanged() {
        assertThat(EvaluationSanitizer.sanitize("订单 ORD-2026002 什么时候发货？"))
                .isEqualTo("订单 ORD-2026002 什么时候发货？");
        assertThat(EvaluationSanitizer.sanitize(null)).isNull();
        assertThat(EvaluationSanitizer.sanitize("")).isEmpty();
    }
}
