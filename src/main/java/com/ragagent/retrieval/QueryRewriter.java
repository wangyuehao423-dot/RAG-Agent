package com.ragagent.retrieval;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class QueryRewriter {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QueryRewriter.class);
    private static final String SYSTEM_PROMPT = """
            你是检索问句改写器。用户会给你一段对话历史和本轮问题。
            请把本轮问题改写成一个「不依赖上下文也能独立成立」的完整问句，
            专门用于在知识库中做检索。
            规则：
            1. 只输出改写后的问句，不要解释、不要加引号、不要换行；
            2. 保留原问题中的关键实体、数字、时间、限定词；
            3. 如果本轮问题本身已经完整、不含指代或省略，原样返回。
            """;

    private final ChatModel chatModel;

    private static final String RETRY_PROMPT = """
            你是检索关键词提取器。上一轮用完整问句检索没有召回到足够内容，
            这一轮要换成更容易被词法索引命中的短查询。
            规则：
            1. %s；
            2. 只输出查询串，不要解释、不要加引号、不要换行；
            3. 保留原问题里的专有名词、型号、数字。
            """;

    public QueryRewriter(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    /**
     * 重试轮改写：换一种检索策略。
     *
     * <p>为什么不能沿用第一轮的改写：同一句话再改一遍，得到的还是同一个问句，
     * 检索结果也不会变——那不叫重试，叫重跑。重试要换的是<b>检索粒度</b>：
     * 从"完整问句"退到"短关键词"，让词法一路（bigram）能命中原文里的术语。
     */
    public String rewriteForRetry(String question, int attempt) {
        String hint = attempt <= 1
                ? "把问题压缩成 3~6 个关键词，去掉疑问词和客套话，只要实体与术语"
                : "只保留问题里最核心的 1~2 个名词，宁可短也不要长";
        try {
            long t0 = System.currentTimeMillis();
            String rewritten = chatModel.chat(List.of(
                    SystemMessage.from(RETRY_PROMPT.formatted(hint)),
                    UserMessage.from(question))).aiMessage().text();
            if (rewritten == null || rewritten.isBlank()) {
                log.warn("重试改写返回空，退回原问题：attempt={}", attempt);
                return question;
            }
            String out = rewritten.strip().replace("\n", " ");
            // 这条日志是「回边到底有没有换查询」的唯一证据：改写结果与原问题相同时，
            // 重试等于把同一次检索再跑一遍，只能白等一次模型延迟。
            log.info("重试改写 attempt={} 耗时={}ms 原句=[{}] 改写=[{}]",
                    attempt, System.currentTimeMillis() - t0, question, out);
            return out;
        } catch (Exception e) {
            // 改写失败就退回原问题：检索还得继续，不能因为改写器挂了整轮问答失败。
            log.warn("重试改写失败，退回原问题：attempt={} {}", attempt, e.toString());
            return question;
        }
    }

    public String rewrite(String question, List<ChatMessage> history)
    {
        if(history == null || history.isEmpty())
        return question;
        try
        {
            long t0 = System.currentTimeMillis();
            List<ChatMessage> messages = new ArrayList<>(history.size() + 2);
            messages.add(SystemMessage.from(SYSTEM_PROMPT));
            messages.addAll(history);
            messages.add(UserMessage.from(question));
            String rewritten = chatModel.chat(messages).aiMessage().text();
            if (rewritten == null) {
                log.warn("首轮改写返回空，用原问题检索：{}", question);
                return question;
            }
            String trimmed = rewritten.strip();
            if (trimmed.isEmpty()) {
                return question;
            }
            log.info("首轮改写 耗时={}ms 原句=[{}] 改写=[{}]",
                    System.currentTimeMillis() - t0, question, trimmed);
            return trimmed;
        }
        catch(Exception e)
        {
            log.warn("首轮改写失败，用原问题检索：{}", e.toString());
            return question;
        }
    }
}
