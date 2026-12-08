package com.ragagent.agent;

import com.ragagent.retrieval.RetrievalResult;
import org.bsc.langgraph4j.CompileConfig;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.bsc.langgraph4j.GraphDefinition.END;
import static org.bsc.langgraph4j.GraphDefinition.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索—生成状态图的「形状」测试。
 *
 * <p>这张图的技术含量全在两条回边上，而回边恰恰是手写顺序代码最容易写丢的部分：
 * <ul>
 *   <li>gate → rewrite：检索没把握时换问句重检索，而不是硬着头皮交给模型；</li>
 *   <li>轮次用尽才拒答，不能第一轮没把握就直接放弃。</li>
 * </ul>
 *
 * <p>这里用替身节点（不连数据库、不调模型）把两条路径都跑一遍。
 * 图的拓扑、条件边、循环语义与节点里干了什么无关，所以替身足以验证。
 */
class RagGraphShapeTest {

    private final AtomicInteger retrieveCalls = new AtomicInteger();

    /**
     * 与真实图同构的替身：rewrite → retrieve → gate →(retry) rewrite / (generate) generate → selfCheck → END
     *
     * @param confidentAtRetry 第几轮检索开始「有把握」（1 = 首轮就够，2 = 要重检索一次）
     */
    private CompiledGraph<RagState> buildFixture(int confidentAtRetry) throws Exception {
        return new StateGraph<>(RagState.channels(), RagState::new)
                .addNode("rewrite", node_async(state ->
                        Map.of(RagState.QUERY, "q" + (state.attempts() + 1))))
                .addNode("retrieve", node_async(state -> {
                    int round = retrieveCalls.incrementAndGet();
                    // 前几轮模拟「没把握」：相似度和词法分都压到阈值下
                    boolean confident = round >= confidentAtRetry;
                    Map<String, Object> update = new java.util.LinkedHashMap<>();
                    update.put(RagState.TOP_SCORE, confident ? 0.9 : 0.2);
                    update.put(RagState.TOP_LEXICAL, confident ? 0.8 : 0.1);
                    update.put(RagState.CONTEXT_COUNT, 3);
                    update.put(RagState.ATTEMPTS, state.attempts() + 1);
                    return update;
                }))
                .addNode("gate", node_async(state -> {
                    boolean confident = state.topScore() >= 0.6 && state.topLexical() >= 0.5;
                    boolean exhausted = state.attempts() >= 3;
                    String decision;
                    if (confident) {
                        decision = RagState.GO_GENERATE;
                    } else {
                        decision = exhausted ? RagState.GO_REFUSE : RagState.GO_RETRY;
                    }
                    return Map.of(RagState.DECISION, decision);
                }))
                .addNode("generate", node_async(state ->
                        Map.of(RagState.ANSWER, "答案：" + state.query() + " [来源: a.md]")))
                .addNode("selfCheck", node_async(state ->
                        Map.of(RagState.DECISION, state.answer().contains("[来源")
                                ? RagState.GO_END : RagState.GO_RETRY)))
                .addNode("refuse", node_async(state ->
                        Map.of(RagState.ANSWER, RefusalArbiter.REFUSAL_TEXT,
                                RagState.REFUSAL_REASON, "low-confidence")))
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
                .addEdge("refuse", END)
                .compile(CompileConfig.builder().recursionLimit(25).build());
    }

    private Map<String, Object> init() {
        Map<String, Object> init = new HashMap<>();
        init.put(RagState.RUN_ID, "test-run");
        init.put(RagState.QUESTION, "怎么配置多数据源");
        return init;
    }

    @Test
    void 首轮就有把握时直接生成并结束() throws Exception {
        retrieveCalls.set(0);
        RagState result = buildFixture(1)
                .invoke(init(), RunnableConfig.builder().threadId("t-ok").build())
                .orElseThrow();

        assertEquals(1, retrieveCalls.get(), "有信心就不该重检索");
        assertTrue(result.answer().contains("[来源"), "生成的答案要带引用标记");
        assertEquals("", result.refusalReason(), "不该走拒答分支");
    }

    @Test
    void 首轮没把握会换问句重检索一轮() throws Exception {
        retrieveCalls.set(0);
        RagState result = buildFixture(2)
                .invoke(init(), RunnableConfig.builder().threadId("t-retry").build())
                .orElseThrow();

        assertEquals(2, retrieveCalls.get(), "低置信应当回到 rewrite 再来一轮");
        assertEquals("q2", result.query(), "第二轮必须换问句，不能原样重跑");
        assertTrue(result.answer().contains("[来源"));
    }

    @Test
    void 轮次用尽仍没把握才拒答() throws Exception {
        retrieveCalls.set(0);
        RagState result = buildFixture(99)
                .invoke(init(), RunnableConfig.builder().threadId("t-refuse").build())
                .orElseThrow();

        assertEquals(3, retrieveCalls.get(), "最多三轮，不能无限循环");
        assertEquals(RefusalArbiter.REFUSAL_TEXT, result.answer());
        assertEquals("low-confidence", result.refusalReason());
    }
}
