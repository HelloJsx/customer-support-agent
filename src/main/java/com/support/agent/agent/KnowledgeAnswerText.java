package com.support.agent.agent;

import java.util.regex.Pattern;

public final class KnowledgeAnswerText {

    private static final Pattern NO_KNOWLEDGE_PATTERN = Pattern.compile(
            "(?:暂无|没有|未找到|未检索到)[^。！？\\n]{0,15}(?:相关.{0,3}(?:资料|说明|信息)|资料|说明)"
                    + "|知识库(?:暂|暂时)?(?:无|没有)"
                    + "|没有在知识库");

    private KnowledgeAnswerText() {
    }

    public static boolean claimsNoKnowledge(String content) {
        return content != null && NO_KNOWLEDGE_PATTERN.matcher(content).find();
    }
}
