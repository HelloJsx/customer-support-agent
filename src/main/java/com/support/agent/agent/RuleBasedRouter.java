package com.support.agent.agent;

import com.support.agent.common.util.OrderNumbers;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Deterministic intent router used when no LLM is configured and as a fallback when the LLM output
 * cannot be parsed. Keeping this path deterministic makes the evaluation suite reproducible.
 */
@Component
public class RuleBasedRouter {

    private static final List<String> ESCALATION_WORDS = List.of(
            "投诉", "举报", "起诉", "律师", "欺诈", "骗子", "差评", "曝光", "监管",
            "转人工", "人工客服", "人工服务", "人工坐席", "找人工", "接人工");
    private static final List<String> REFUND_WORDS = List.of(
            "退款", "退货", "退钱", "售后", "换货", "维修", "补偿", "退还",
            "退了吧", "退掉", "不想要");
    private static final List<String> ORDER_WORDS = List.of(
            "订单", "物流", "快递", "发货", "签收", "配送", "运单", "包裹", "到货", "order", "tracking");
    private static final List<String> KNOWLEDGE_WORDS = List.of(
            "政策", "规则", "流程", "怎么", "如何", "什么", "多久", "什么时候", "多长时间", "是否",
            "支持", "保修", "发票", "会员", "权益", "价格", "支付", "地址", "电话", "密码", "账号",
            "优惠", "活动", "产品", "功能", "使用", "说明");
    private static final List<String> REFUND_ACTION_WORDS = List.of(
            "我要", "我想", "帮我", "申请", "办理", "发起", "提交", "要求", "退掉", "退一下");
    private static final List<String> HOW_TO_WORDS = List.of(
            "怎么", "如何", "政策", "规则", "流程", "什么时候", "多久", "多长时间");

    public RoutingDecision route(String message) {
        return route(message, ConversationContextState.empty());
    }

    public RoutingDecision route(String message, ConversationContextState state) {
        ConversationContextState context = state == null ? ConversationContextState.empty() : state;
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        boolean hasOrderNo = OrderNumbers.extract(message).isPresent();

        int escalation = matches(text, ESCALATION_WORDS);
        int refund = matches(text, REFUND_WORDS);
        int orderKeywords = matches(text, ORDER_WORDS);
        int order = orderKeywords + (hasOrderNo ? 2 : 0);
        int knowledge = matches(text, KNOWLEDGE_WORDS);

        if (refund > 0 && matches(text, REFUND_ACTION_WORDS) > 0) {
            refund += 3;
        }
        // "怎么退款 / 怎么申请退款 / 退款政策 / 退款多久到账" are knowledge questions, not
        // refund actions unless the customer explicitly asks to act on their own behalf.
        if (refund > 0 && matches(text, HOW_TO_WORDS) > 0
                && !containsAny(text, "帮我", "我要", "我想", "给我")) {
            knowledge += 3;
            refund = Math.max(0, refund - 4);
        }

        // A weak sentence (e.g. only the order number the agent asked for) keeps the pending
        // clarification's business intent instead of falling through to a fresh classification.
        // Any explicit order keyword signals the customer switched to an order enquiry.
        if (escalation == 0) {
            if (context.pendingClarification() == PendingClarification.AWAITING_REFUND_ORDER_NO
                    && refund == 0 && knowledge == 0 && orderKeywords == 0) {
                return contextDecision(Intent.REFUND, "pending_refund_order_no",
                        escalation, refund, order, knowledge);
            }
            if (context.pendingClarification() == PendingClarification.AWAITING_REFUND_AMOUNT
                    && refund == 0 && knowledge == 0 && orderKeywords == 0) {
                return contextDecision(Intent.REFUND, "pending_refund_amount",
                        escalation, refund, order, knowledge);
            }
            if (context.pendingClarification() == PendingClarification.AWAITING_ORDER_NO
                    && refund == 0 && knowledge == 0 && orderKeywords == 0) {
                return contextDecision(Intent.ORDER, "pending_order_no",
                        escalation, refund, order, knowledge);
            }
        }

        Intent intent;
        int max;
        if (escalation > 0) {
            intent = Intent.ESCALATION;
            max = escalation;
        } else if (refund > 0 && refund >= order) {
            intent = Intent.REFUND;
            max = refund;
        } else if (order > 0) {
            intent = Intent.ORDER;
            max = order;
        } else if (knowledge > 0) {
            intent = Intent.KNOWLEDGE;
            max = knowledge;
        } else {
            return new RoutingDecision(Intent.UNKNOWN, 0.3, "rule:fallback", List.of(),
                    RoutingDecision.DomainScores.none(), false, RoutingDecision.Source.RULE);
        }

        int total = escalation + refund + order + knowledge;
        double confidence = Math.min(0.95, 0.5 + (double) max / Math.max(1, total));
        String reason = String.format(
                "rule:escalation=%d,refund=%d,order=%d,knowledge=%d", escalation, refund, order, knowledge);
        // Mixed read-only asks can run concurrently with the primary specialist. Sensitive intents
        // (REFUND / ESCALATION) only ever run as the primary intent.
        List<Intent> parallel = parallelFor(intent, order, knowledge);
        if (!parallel.isEmpty()) {
            reason = reason + parallelSuffix(parallel);
        }
        return new RoutingDecision(intent, round(confidence), reason, parallel,
                new RoutingDecision.DomainScores(escalation, refund, order, knowledge),
                false, RoutingDecision.Source.RULE);
    }

    private RoutingDecision contextDecision(Intent intent, String clarificationTag,
                                            int escalation, int refund, int order, int knowledge) {
        String reason = String.format("rule:context=%s,escalation=%d,refund=%d,order=%d,knowledge=%d",
                clarificationTag, escalation, refund, order, knowledge);
        List<Intent> parallel = parallelFor(intent, order, knowledge);
        if (!parallel.isEmpty()) {
            reason = reason + parallelSuffix(parallel);
        }
        // Kept below the high-confidence direct-rule threshold so an LLM supervisor (when
        // available) can still weigh in on follow-up turns.
        return new RoutingDecision(intent, 0.85, reason, parallel,
                new RoutingDecision.DomainScores(escalation, refund, order, knowledge),
                true, RoutingDecision.Source.RULE);
    }

    private List<Intent> parallelFor(Intent intent, int order, int knowledge) {
        List<Intent> parallel = new ArrayList<>();
        if (intent != Intent.ESCALATION && intent != Intent.UNKNOWN) {
            if (intent != Intent.ORDER && order > 0) {
                parallel.add(Intent.ORDER);
            }
            if (intent != Intent.KNOWLEDGE && knowledge >= 2) {
                parallel.add(Intent.KNOWLEDGE);
            }
        }
        return parallel;
    }

    private String parallelSuffix(List<Intent> parallel) {
        return ";parallel=" + parallel.stream().map(Enum::name).reduce((a, b) -> a + "," + b).orElse("");
    }

    private int matches(String text, List<String> words) {
        int count = 0;
        for (String word : words) {
            if (text.contains(word)) {
                count++;
            }
        }
        return count;
    }

    private boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
