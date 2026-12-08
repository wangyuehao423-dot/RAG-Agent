package com.ragagent.agent;

import com.ragagent.dto.AgentAnswer;
import com.ragagent.dto.Source;
import com.ragagent.dto.StreamOutcome;
import com.ragagent.dto.StreamedAnswer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * 问答门面：同步 / 流式 / 评测三个入口走同一张状态图。
 *
 * <p>这一层只剩四件事：取记忆、跑图、写记忆、记 trace。
 * 检索要不要重试、什么时候放弃、答案怎么自检，全部在图里（{@link RagGraph}），
 * 所以策略改一次，三个入口同时生效——不再有「改了一处忘了另一处」。
 *
 * <p>原来这里是三份平行实现（answer / answerForEval / stream 各写了一遍
 * 「改写 → 检索 → 阈值 → 调模型 → 判拒答」），其中同步路径连 token 用量都拿不到。
 * 合并之后这类分叉不可能再出现。
 */
@Service
public class ReactAgent {

    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private static final String REFUSAL_TEXT = RefusalArbiter.REFUSAL_TEXT;

    private final ChatMemoryProvider chatMemoryProvider;
    private final RagGraph ragGraph;

    public ReactAgent(ChatMemoryProvider chatMemoryProvider, RagGraph ragGraph) {
        this.chatMemoryProvider = chatMemoryProvider;
        this.ragGraph = ragGraph;
    }

    // ------------------------------------------------------------ 同步问答

    public AgentAnswer answer(String question, String conversationId) {
        long start = System.currentTimeMillis();
        ChatMemory memory = chatMemoryProvider.get(conversationId);

        RagGraph.RagOutcome outcome = ragGraph.answer(question, memory.messages());
        RagState state = outcome.state();
        String answer = state.answer();
        boolean refused = isRefused(state);
        List<Source> sources = refused ? List.of() : RagGraph.toSources(outcome.contexts());

        memory.add(List.of(UserMessage.from(question), AiMessage.from(answer)));
        ragGraph.trace(conversationId, refused ? "refuse" : "answer", question, answer,
                state.promptTokens(), state.completionTokens(),
                System.currentTimeMillis() - start);

        return new AgentAnswer(answer, sources,
                state.promptTokens(), state.completionTokens(), refused);
    }

    // ------------------------------------------------------------ 评测入口

    /** 评测用的一次问答结果：答案 + 检索原始片段 + 是否拒答 */
    public record EvalSample(String answer, List<String> contexts, boolean refused) {
    }

    /**
     * 评测专用入口：不带记忆，返回完整检索片段。
     *
     * <p>和线上走同一张图，区别只有两点：历史传空（187 条用例彼此独立，带历史会互相污染）、
     * 把 contexts 原文带出来（RAGAS 的 context_precision / context_recall 要的是喂进模型的
     * 完整片段，用 120 字摘要算召回率会让分数莫名偏低）。
     */
    public EvalSample answerForEval(String question) {
        RagGraph.RagOutcome outcome = ragGraph.answer(question, List.of());
        List<String> contexts = outcome.contexts().stream().map(r -> r.content()).toList();
        return new EvalSample(outcome.state().answer(), contexts, isRefused(outcome.state()));
    }

    // ------------------------------------------------------------ 流式问答

    public StreamedAnswer stream(String question, String conversationId) {
        StreamOutcome outcome = new StreamOutcome();
        Flux<String> tokens = Flux.create(emitter -> {
            ChatMemory memory = chatMemoryProvider.get(conversationId);
            long start = System.currentTimeMillis();

            Sinks.Many<String> tokenSink = Sinks.many().unicast().onBackpressureBuffer();
            AtomicInteger emitted = new AtomicInteger();
            tokenSink.asFlux().subscribe(
                    chunk -> {
                        emitted.incrementAndGet();
                        emitter.next(chunk);
                    },
                    emitter::error,
                    emitter::complete);

            // 检索一结束就把命中条数回报给 Controller，让它先发一条 stage 事件——
            // 否则首 token 之前有 20~40 秒空白，前端看起来像点了没反应。
            BiConsumer<Integer, Boolean> progress = (hits, refused) -> {
                outcome.setRefused(refused);
                outcome.publishStage(hits, refused);
            };

            try {
                RagGraph.RagOutcome result = ragGraph.stream(
                        question, memory.messages(), tokenSink, progress);
                RagState state = result.state();

                String answer = state.answer();
                boolean refused = isRefused(state);
                outcome.setSources(refused ? List.of() : RagGraph.toSources(result.contexts()));
                outcome.setRefused(refused);
                outcome.setUsage(state.promptTokens(), state.completionTokens());
                memory.add(List.of(UserMessage.from(question), AiMessage.from(answer)));
                ragGraph.trace(conversationId, refused ? "refuse" : "answer", question, answer,
                        state.promptTokens(), state.completionTokens(),
                        System.currentTimeMillis() - start);

                // 拒答（模型一个 token 都没吐）时流里是空的，补发一次正文，
                // 否则前端只收到 done、正文一片空白。
                if (emitted.get() == 0 && answer != null && !answer.isEmpty()) {
                    emitter.next(answer);
                }
                // 先写 outcome 再关流：Controller 在 onComplete 里读 outcome 拼 done 事件。
                tokenSink.tryEmitComplete();
            } catch (Exception e) {
                log.warn("流式问答失败：{}", e.toString());
                tokenSink.tryEmitError(e);
            }
        });
        return new StreamedAnswer(List.of(), false, tokens, outcome);
    }

    // ------------------------------------------------------------ 辅助

    private boolean isRefused(RagState state) {
        return REFUSAL_TEXT.equals(state.answer()) || !state.refusalReason().isEmpty();
    }
}
