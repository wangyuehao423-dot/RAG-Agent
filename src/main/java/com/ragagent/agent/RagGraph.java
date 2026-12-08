package com.ragagent.agent;

import com.ragagent.dto.Source;
import com.ragagent.observability.TraceLogger;
import com.ragagent.retrieval.HybridRetriever;
import com.ragagent.retrieval.QueryRewriter;
import com.ragagent.retrieval.RetrievalDriftMonitor;
import com.ragagent.retrieval.RetrievalResult;
import com.ragagent.retrieval.ThresholdService;
import com.ragagent.util.ModelCallGuard;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.action.NodeAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.bsc.langgraph4j.GraphDefinition.END;
import static org.bsc.langgraph4j.GraphDefinition.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

/**
 * 检索—生成状态图。
 *
 * <p>五个节点、四条边（含两条回边）都是按这个业务画的，不是框架模板：
 *
 * <pre>
 * START → rewrite → retrieve → gate ─┬─(有把握)→ generate → selfCheck ─┬─(合格)→ END
 *          ↑                         ├─(没把握，还有轮次)→ rewrite       ├─(没引用，还有轮次)→ rewrite
 *          └─────────────────────────┘                                  └─(模型自己拒答)→ refuse → END
 *                                    └─(轮次用尽)→ refuse
 * </pre>
 *
 * <p>两条回边是这张图真正的价值，也是手写顺序代码最容易写丢的部分：
 * <ul>
 *   <li><b>gate → rewrite</b>：检索没把握时<b>换一种问句</b>重检索，而不是把问题直接丢给模型硬答；</li>
 *   <li><b>selfCheck → rewrite</b>：答案没带来源标记，说明模型没吃上资料，回去换个问句再来。</li>
 * </ul>
 *
 * <p><b>为什么没上检查点（checkpoint）</b>：检查点解决的是「图执行到一半中断、之后从断点续跑」。
 * 这个图没有 interrupt 节点、请求也不跨进程续跑，实测 {@code MemorySaver} + 同一 threadId
 * 重复 invoke 依然会把节点全部重跑一遍，挂上去只是配置装饰。等真出现「长流程可中断」的需求再引入。
 *
 * <p><b>为什么 sink / 检索结果不进 State</b>：框架每个节点输出都会把 State 序列化一次，
 * 不可序列化的对象放进去必炸（见 {@link RagState} 类注释）。它们放在 {@link RagRunContext}。
 */
@Component
public class RagGraph {

    private static final Logger log = LoggerFactory.getLogger(RagGraph.class);

    /** 最多检索几轮（含首轮）。再多就不是检索的问题了，是知识库没有。 */
    private static final int MAX_ATTEMPTS = 3;

    private static final String REFUSAL_TEXT = RefusalArbiter.REFUSAL_TEXT;

    /** 等流式结束信号的上限。正常一次生成 10~40 秒，留到 180 秒只兜「上游不出声」这一种情况。 */
    private static final int STREAM_TIMEOUT_SECONDS = 180;

    private static final String SYSTEM_PROMPT = """
            你是一个严谨的企业知识库问答助手。请严格遵守以下规则：
            1. 只依据下方提供的检索内容作答，并在句末用 [来源: 文档名] 标注引用。
            2. 若检索内容与问题确实无关或不足以回答，只输出这一句、不要输出任何其他内容：
               %s
            3. 若检索内容足以回答，必须直接给出答案，不要拒答，也不要输出"本该回答"之类的元说明。
            4. 回答简洁、准确，使用中文。
            """.formatted(REFUSAL_TEXT);

    private final QueryRewriter queryRewriter;
    private final HybridRetriever retriever;
    private final ThresholdService thresholds;
    private final RefusalArbiter refusalArbiter;
    private final RetrievalDriftMonitor driftMonitor;
    private final TraceLogger traceLogger;

    /** 运行中请求的载荷表：runId → 上下文。请求结束即移除，不留常驻数据。 */
    private final ConcurrentHashMap<String, RagRunContext> runs = new ConcurrentHashMap<>();

    private final CompiledGraph<RagState> syncGraph;
    private final CompiledGraph<RagState> streamGraph;

    public RagGraph(QueryRewriter queryRewriter,
                    HybridRetriever retriever,
                    ThresholdService thresholds,
                    RefusalArbiter refusalArbiter,
                    RetrievalDriftMonitor driftMonitor,
                    TraceLogger traceLogger,
                    ChatModel chatModel,
                    StreamingChatModel streamingChatModel) {
        this.queryRewriter = queryRewriter;
        this.retriever = retriever;
        this.thresholds = thresholds;
        this.refusalArbiter = refusalArbiter;
        this.driftMonitor = driftMonitor;
        this.traceLogger = traceLogger;
        // 同步与流式各编译一张：生成节点用的模型不同，其余节点完全共用。
        // 编译一次、之后每次请求复用同一张图。
        this.syncGraph = build(chatModel, null);
        this.streamGraph = build(null, streamingChatModel);
    }

    // ------------------------------------------------------------ 三个入口

    /** 一次运行的产出：终态（含答案、轮数、用量）+ 本轮检索的原始片段。 */
    public record RagOutcome(RagState state, List<RetrievalResult> contexts) {
    }

    /** 同步问答。 */
    public RagOutcome answer(String question, List<ChatMessage> history) {
        return run(syncGraph, question, history, null, null);
    }

    /** 流式问答：token 边生成边推给 sink，检索完成的进度走 progress 回调。 */
    public RagOutcome stream(String question,
                             List<ChatMessage> history,
                             Sinks.Many<String> sink,
                             BiConsumer<Integer, Boolean> progress) {
        return run(streamGraph, question, history, sink, progress);
    }

    /**
     * 跑一次图。
     *
     * <p>runId 是 State 与 RunContext 之间唯一的纽带；运行结束（无论成败）立刻从表里摘掉，
     * 避免把一次问答的检索结果和历史留在内存里。
     */
    private RagOutcome run(CompiledGraph<RagState> graph,
                           String question,
                           List<ChatMessage> history,
                           Sinks.Many<String> sink,
                           BiConsumer<Integer, Boolean> progress) {
        String runId = UUID.randomUUID().toString();
        RagRunContext context = new RagRunContext(runId, history, sink, progress);
        runs.put(runId, context);
        try {
            Map<String, Object> init = new HashMap<>();
            init.put(RagState.RUN_ID, runId);
            init.put(RagState.QUESTION, question);

            RagState finalState = graph
                    .invoke(init, RunnableConfig.builder().threadId(runId).build())
                    .orElseThrow(() -> new IllegalStateException("状态图未产出终态"));
            return new RagOutcome(finalState, context.contexts());
        } finally {
            runs.remove(runId);
        }
    }

    // ------------------------------------------------------------ 建图

    private CompiledGraph<RagState> build(ChatModel chatModel, StreamingChatModel streamingChatModel) {
        try {
            StateGraph<RagState> graph = new StateGraph<>(RagState.channels(), RagState::new)
                    .addNode("rewrite", node_async(rewriteNode()))
                    .addNode("retrieve", node_async(retrieveNode()))
                    .addNode("gate", node_async(gateNode()))
                    .addNode("generate", node_async(generateNode(chatModel, streamingChatModel)))
                    .addNode("selfCheck", node_async(selfCheckNode()))
                    .addNode("refuse", node_async(refuseNode()))
                    .addEdge(START, "rewrite")
                    .addEdge("rewrite", "retrieve")
                    .addEdge("retrieve", "gate")
                    .addConditionalEdges("gate", edge_async(RagState::decision), Map.of(
                            RagState.GO_GENERATE, "generate",
                            RagState.GO_RETRY, "rewrite",
                            RagState.GO_REFUSE, "refuse"))
                    .addEdge("generate", "selfCheck")
                    .addConditionalEdges("selfCheck", edge_async(RagState::decision), Map.of(
                            RagState.GO_END, END,
                            RagState.GO_RETRY, "rewrite",
                            RagState.GO_REFUSE, "refuse"))
                    .addEdge("refuse", END);

            return graph.compile(CompileConfig.builder()
                    // 递归上限按「最坏路径」算，不是拍脑袋给个大数：
                    // 每轮检索 3 个节点（rewrite/retrieve/gate），最多 3 轮 = 9；
                    // 每轮若走到生成则是 5 个节点（+generate/selfCheck），3 轮 = 15；
                    // 再加 refuse 收尾 1 个。取 25 留出余量，同时仍能拦住真死循环。
                    // 注意框架把边推进也算作一次迭代，实测 12 会在「3 轮检索后拒答」这条路上直接抛
                    // Maximum number of iterations reached——所以不能按节点数刚好卡。
                    .recursionLimit(25)
                    .build());
        } catch (GraphStateException e) {
            throw new IllegalStateException("构建检索—生成状态图失败", e);
        }
    }

    // ---------------------------------------------------------------- 节点

    /**
     * 改写节点：决定本轮用哪个问句去检索。
     *
     * <p>第一轮按「指代消解」改写（把"它/这个"补全成完整问句）；
     * 重试轮改成另一种策略——用更短的关键词，而不是把同一句话再改一遍。
     * 同一句改写重试等于什么也没换，这是重试最常见的假动作。
     */
    private NodeAction<RagState> rewriteNode() {
        return state -> {
            RagRunContext context = contextOf(state);
            String query = state.attempts() == 0
                    ? queryRewriter.rewrite(state.question(), context.history())
                    : queryRewriter.rewriteForRetry(state.question(), state.attempts());
            return Map.of(RagState.QUERY, query == null ? state.question() : query);
        };
    }

    /** 检索节点：双路召回 + RRF + 精排。片段进运行上下文，State 只留判据需要的两个分数。 */
    private NodeAction<RagState> retrieveNode() {
        return state -> {
            long t0 = System.currentTimeMillis();
            List<RetrievalResult> results = retriever.search(state.query());
            contextOf(state).setContexts(results);

            RetrievalResult top = results.isEmpty() ? null : results.get(0);
            // 检索是回边里最贵的一步（向量 + 词法 + 精排三次远程调用），
            // 打一条含耗时与命中分的日志，才能判断「重试是换到了新结果，还是白跑一轮」。
            log.info("检索 attempt={} query=[{}] 耗时={}ms hits={} top={} lexical={}",
                    state.attempts() + 1, state.query(), System.currentTimeMillis() - t0,
                    results.size(), top == null ? 0.0 : top.similarity(),
                    top == null ? 0.0 : top.lexicalScore());
            Map<String, Object> update = new LinkedHashMap<>();
            update.put(RagState.TOP_SCORE, top == null ? 0.0 : top.similarity());
            update.put(RagState.TOP_LEXICAL, top == null ? 0.0 : top.lexicalScore());
            update.put(RagState.CONTEXT_COUNT, results.size());
            update.put(RagState.ATTEMPTS, state.attempts() + 1);
            return update;
        };
    }

    /**
     * 闸门节点：只负责「下一步去哪」，不改答案。
     *
     * <p>判据放在状态里（topScore / topLexical 与阈值比），由条件边读 decision 决定走向——
     * 这就是「控制流写在图里」与「控制流写在 Java if 里」的差别。
     */
    private NodeAction<RagState> gateNode() {
        return state -> {
            boolean exhausted = state.attempts() >= MAX_ATTEMPTS;
            boolean noHit = state.contextCount() == 0;
            // 两路都低于阈值才算没把握：只看向量会把「型号/参数」这类词法命中漏掉，
            // 只看词法又会把「换个说法问同一件事」漏掉。
            boolean lowConfidence = state.topScore() < thresholds.similarity()
                    && state.topLexical() < thresholds.lexical();

            String decision;
            if (noHit || lowConfidence) {
                decision = exhausted ? RagState.GO_REFUSE : RagState.GO_RETRY;
            } else {
                decision = RagState.GO_GENERATE;
            }

            driftMonitor.record(state.topScore(), RagState.GO_REFUSE.equals(decision));
            log.info("闸门判定 attempts={} top={} lexical={} hits={} decision={}",
                    state.attempts(), state.topScore(), state.topLexical(),
                    state.contextCount(), decision);

            // 只在「定下来」的那一轮回报进度：重试轮报出去，前端会收到两条 stage，
            // 看起来像检索了两遍还没开始生成。
            if (!RagState.GO_RETRY.equals(decision)) {
                contextOf(state).publishProgress(state.contextCount(),
                        RagState.GO_REFUSE.equals(decision));
            }
            return Map.of(RagState.DECISION, decision);
        };
    }

    /** 生成节点：把历史 + 本轮检索结果 + 问题交给模型；流式路径边收边推。 */
    private NodeAction<RagState> generateNode(ChatModel chatModel, StreamingChatModel streamingChatModel) {
        return state -> {
            RagRunContext context = contextOf(state);
            List<ChatMessage> messages = buildMessages(context.history(), context.contexts(), state.question());

            if (streamingChatModel == null) {
                ChatResponse response = ModelCallGuard.call("chat", () -> chatModel.chat(messages));
                String answer = response.aiMessage() == null ? "" : response.aiMessage().text();
                return answerState(answer, usageIn(response), usageOut(response));
            }

            Sinks.Many<String> sink = context.sink();
            StringBuilder buffer = new StringBuilder();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicReference<ChatResponse> last = new AtomicReference<>();
            // 等结束信号：这个模型的流式 chat() 会在「订阅完就开始回调」后立刻返回，
            // 不等的话本节点拿到的是空 buffer——自检把空答案判成上游异常，回边重生成，
            // 几轮生成同时往同一个 sink 里写，前端看到的就是两版答案拼在一起。
            CountDownLatch finished = new CountDownLatch(1);
            streamingChatModel.chat(messages, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String token) {
                    if (token == null || token.isEmpty()) {
                        return;
                    }
                    buffer.append(token);
                    if (sink != null) {
                        sink.tryEmitNext(token);
                    }
                    context.markEmitted();
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    last.set(response);
                    finished.countDown();
                }

                @Override
                public void onError(Throwable error) {
                    failure.set(error);
                    finished.countDown();
                }
            });
            boolean done;
            try {
                done = finished.await(STREAM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("流式生成被中断", e);
            }
            if (!done) {
                throw new IllegalStateException("流式生成超时：" + STREAM_TIMEOUT_SECONDS + " 秒未收到结束信号");
            }
            Throwable error = failure.get();
            if (error != null) {
                // 抛出去让图走到错误出口，Controller 把 SSE 打成 error 事件，而不是静默返回空答案。
                throw new IllegalStateException("流式生成失败", error);
            }
            ChatResponse response = last.get();
            if (buffer.length() == 0) {
                // 等到结束信号却是空的：上游确实吐了空 delta。
                log.warn("流式生成未产出任何 token：question={}", state.question());
            }
            return answerState(buffer.toString(), usageIn(response), usageOut(response));
        };
    }

    /**
     * 自检节点：判断这份答案能不能就这么发出去。
     *
     * <p>四步，从便宜到贵：
     * <ol>
     *   <li>空答案 = 上游异常，回去重来；</li>
     *   <li>原样命中拒答句 = 模型自己拒答，直接收尾，不再花一次模型调用；</li>
     *   <li>没有 [来源: ] 标记 = 模型没用上资料，还有轮次就换问句重来；</li>
     *   <li>其余情况才走 RefusalArbiter 复核（这一步会多调一次模型，所以放在最后，
     *       正常情况下走不到）。</li>
     * </ol>
     */
    private NodeAction<RagState> selfCheckNode() {
        return state -> {
            String answer = state.answer() == null ? "" : state.answer().strip();
            boolean exhausted = state.attempts() >= MAX_ATTEMPTS;
            // 流式下已经吐给前端的字收不回来。这时候再回边重生成，
            // 用户看到的是上一版的残句直接接上新一版开头（实测：一份答案里出现两段对不上的流程描述）。
            // 所以流已开就只认这一次，宁可带瑕疵收尾，也不给前端拼接两版答案。
            boolean alreadyStreamed = contextOf(state).emittedTokens() > 0;

            if (answer.isEmpty()) {
                return Map.of(RagState.DECISION, exhausted || alreadyStreamed ? RagState.GO_REFUSE : RagState.GO_RETRY);
            }
            if (answer.contains(REFUSAL_TEXT)) {
                // 同样是「已经吐出去就收不回」：拒答出口会把 ANSWER 覆写成规定话术，
                // 前端却已经看到了正文——两边对不上，观感是「答完又说不认识」。
                return Map.of(RagState.DECISION, alreadyStreamed ? RagState.GO_END : RagState.GO_REFUSE);
            }
            if (!answer.contains("[来源")) {
                return Map.of(RagState.DECISION,
                        exhausted || alreadyStreamed ? RagState.GO_END : RagState.GO_RETRY);
            }
            boolean refusedByModel;
            try {
                refusedByModel = refusalArbiter.isRefused(state.question(), answer);
            } catch (RuntimeException e) {
                // 复核失败不该把一条带引用的好答案丢掉，按未拒答处理。
                log.warn("拒答复核调用失败，按未拒答处理：{}", e.getMessage());
                refusedByModel = false;
            }
            if (refusedByModel && alreadyStreamed) {
                // 复核判「拒答」，但正文已经流给前端了。这时走拒答出口只会把状态改成
                // refused=true、引用清零，用户看到的是「有答案 + 无来源 + 拒答标记」。
                // 以已经发出去的那份为准，改为正常收尾，引用照常带出。
                log.warn("复核判拒答但正文已流式发出，按正常结束处理：question={}", state.question());
                return Map.of(RagState.DECISION, RagState.GO_END);
            }
            return Map.of(RagState.DECISION, refusedByModel ? RagState.GO_REFUSE : RagState.GO_END);
        };
    }

    /** 收尾节点：统一写拒答文案，并记下拒答原因（无命中 / 命中但置信不足）。 */
    private NodeAction<RagState> refuseNode() {
        return state -> Map.of(
                RagState.ANSWER, REFUSAL_TEXT,
                RagState.REFUSAL_REASON, state.contextCount() == 0 ? "no-hit" : "low-confidence",
                RagState.DECISION, RagState.GO_END);
    }

    // ---------------------------------------------------------------- 辅助

    /**
     * 取本次运行的上下文。
     *
     * <p>取不到只可能是「图被别的入口直接 invoke、没经过 run()」，属于编程错误，
     * 直接抛而不是返回空对象——空对象会让一次本该报错的运行静默答错。
     */
    private RagRunContext contextOf(RagState state) {
        RagRunContext context = runs.get(state.runId());
        if (context == null) {
            throw new IllegalStateException("运行上下文缺失：runId=" + state.runId()
                    + "（图必须经 RagGraph 的入口方法调用）");
        }
        return context;
    }

    private static Map<String, Object> answerState(String answer, int promptTokens, int completionTokens) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put(RagState.ANSWER, answer == null ? "" : answer);
        update.put(RagState.PROMPT_TOKENS, promptTokens);
        update.put(RagState.COMPLETION_TOKENS, completionTokens);
        return update;
    }

    private static int usageIn(ChatResponse response) {
        if (response == null || response.metadata() == null || response.metadata().tokenUsage() == null) {
            return 0;
        }
        Integer count = response.metadata().tokenUsage().inputTokenCount();
        return count == null ? 0 : count;
    }

    private static int usageOut(ChatResponse response) {
        if (response == null || response.metadata() == null || response.metadata().tokenUsage() == null) {
            return 0;
        }
        Integer count = response.metadata().tokenUsage().outputTokenCount();
        return count == null ? 0 : count;
    }

    /**
     * 拼给模型的输入。
     *
     * <p>顺序是【检索结果】在前、【问题】在后：让模型生成时"离得最近的输入是问题"，
     * 反过来（先问题后资料）时，模型读完资料偶尔会忘记问题是什么。
     */
    private List<ChatMessage> buildMessages(List<ChatMessage> history,
                                            List<RetrievalResult> results,
                                            String question) {
        List<ChatMessage> messages = new ArrayList<>((history == null ? 0 : history.size()) + 2);
        messages.add(SystemMessage.from(SYSTEM_PROMPT));
        if (history != null && !history.isEmpty()) {
            messages.addAll(history);
        }
        messages.add(UserMessage.from("【知识库检索结果】\n" + buildContext(results)
                + "\n【用户问题】\n" + question));
        return messages;
    }

    private String buildContext(List<RetrievalResult> results) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            RetrievalResult r = results.get(i);
            sb.append('[').append(i + 1).append("] 来源：").append(r.sourceName()).append('\n')
                    .append(r.content()).append("\n\n");
        }
        return sb.toString();
    }

    /** 检索结果转对外引用：完整片段不暴露给前端，截 120 字摘要。 */
    public static List<Source> toSources(List<RetrievalResult> results) {
        return results.stream()
                .map(r -> new Source(r.sourceName(), r.similarity(), r.lexicalScore(), snippet(r.content()),
                        r.documentId(), r.chunkIndex(), r.startLine(), r.endLine()))
                .toList();
    }

    private static String snippet(String content) {
        if (content == null) {
            return "";
        }
        return content.length() > 120 ? content.substring(0, 120) + "…" : content;
    }

    public void trace(String conversationId, String step, String question, String answer,
                      int promptTokens, int completionTokens, long latencyMs) {
        traceLogger.record(conversationId, step, question, answer, promptTokens, completionTokens, latencyMs);
    }
}
