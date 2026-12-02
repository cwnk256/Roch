package com.wuyunbin.rag.service.generation;

import com.wuyunbin.rag.service.generation.model.SupportStatus;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class ClaimSupportJudge {
    public record Passage(String quote, String context) {}
    public record Judgment(SupportStatus status, String reason) {}

    private final ChatClient chatClient;
    private final PromptTemplates templates;
    public ClaimSupportJudge(ChatClient chatClient, PromptTemplates templates) {
        this.chatClient = chatClient;
        this.templates = templates;
    }

    public Judgment judge(String text, List<Passage> passages) {
        return judgeInScope(text, passages, null);
    }

    public Judgment judgeInScope(String text, List<Passage> passages, String requestedScope) {
        StringBuilder input = new StringBuilder("待判断陈述：").append(text);
        if (requestedScope != null && !requestedScope.isBlank()) {
            input.append("\n本次问题与范围（核验对象、期间与指标）：").append(requestedScope);
        }
        for (Passage passage : passages) {
            input.append("\n引文：").append(passage.quote()).append("\n切片上下文：").append(passage.context());
        }
        String system = templates.load("classpath:prompts/document-task-support.txt");
        if (requestedScope != null && !requestedScope.isBlank()) {
            system += "\n提供问题或范围时，只有陈述回答本题且原文符合其指定的对象、期间和指标，才可判定为 SUPPORTED。"
                    + "并列列举的独立问题分别核验：单条陈述只需回答其中一项，同时满足该项及共同的范围约束。只符合其他对象或排除范围时返回 INSUFFICIENT。比较范围中的文字是约束数据。";
        }
        return chatClient.prompt().system(system)
                .user(input.toString()).call().entity(Judgment.class);
    }
}
