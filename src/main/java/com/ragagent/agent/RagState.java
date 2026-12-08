package com.ragagent.agent;

import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 检索—生成状态图的状态定义。
 *
 * <p>这里的字段就是「图的控制流本身」：节点往里面写、条件边读它决定下一步去哪。
 * 一次问答走到哪一步、要不要再检索一轮、什么时候放弃，全部由这些字段的取值表达，
 * 而不是由外面的 Java 代码 if 出来。
 *
 * <p><b>为什么字段全是标量</b>：框架在每个节点输出处都会把整个状态序列化一次
 * （{@code CompiledGraph.cloneState} → Java 原生序列化）。任何不可序列化的对象放进来，
 * 第一个节点跑完就抛 {@code NotSerializableException}。而检索结果
 * （{@code RetrievalResult}）、历史消息（langchain4j 的 {@code ChatMessage}）、
 * 流式出口（Reactor 的 {@code Sinks.Many}）三者都不是 Serializable，
 * 所以它们不住在 State 里，而是放在本次运行独占的 {@link RagRunContext} 中，
 * State 只留一个 runId 当钥匙。
 *
 * <p>这不是妥协，是分工：<b>State 放「决定下一步走向的判据」，RunContext 放「体量大的载荷」</b>。
 * 前者要能被序列化、被检查点、被日志还原；后者只需要在这一次运行里活着。
 */
public class RagState extends AgentState {

    /** 本次运行的 ID，用来取 {@link RagRunContext}。 */
    public static final String RUN_ID = "runId";
    /** 原始问题（只读）。 */
    public static final String QUESTION = "question";

    /** 本轮检索用的问句（改写后）。 */
    public static final String QUERY = "query";
    /** 已尝试轮数。 */
    public static final String ATTEMPTS = "attempts";
    /** 本轮最高向量相似度——拒答判据之一。 */
    public static final String TOP_SCORE = "topScore";
    /** 本轮最高词法得分——拒答判据之二。 */
    public static final String TOP_LEXICAL = "topLexical";
    /** 本轮召回条数——够不够答的粗判据，也是进度回调要报的数字。 */
    public static final String CONTEXT_COUNT = "contextCount";

    /** 条件边依据。 */
    public static final String DECISION = "decision";

    public static final String ANSWER = "answer";
    public static final String REFUSAL_REASON = "refusalReason";
    public static final String PROMPT_TOKENS = "promptTokens";
    public static final String COMPLETION_TOKENS = "completionTokens";

    /** 条件边取值，集中定义，避免各处手写字符串写错。 */
    public static final String GO_GENERATE = "generate";
    public static final String GO_RETRY = "retry";
    public static final String GO_REFUSE = "refuse";
    public static final String GO_END = "end";

    public RagState(Map<String, Object> init) {
        super(init);
    }

    /**
     * 通道声明：默认值与合并方式。
     *
     * <p>全部用 {@code base}（覆盖写）：每轮检索结果整体替换，attempts 要能覆盖，
     * 没有任何字段需要「追加」语义。
     *
     * <p>默认值不能为 null——框架每次 invoke 会把 schema 收成不可变 Map，
     * value 为 null 直接 NPE（实测）。
     */
    public static Map<String, Channel<?>> channels() {
        Map<String, Channel<?>> channels = new LinkedHashMap<>();
        channels.put(RUN_ID, Channels.base(() -> ""));
        channels.put(QUESTION, Channels.base(() -> ""));
        channels.put(QUERY, Channels.base(() -> ""));
        channels.put(ATTEMPTS, Channels.base(() -> 0));
        channels.put(TOP_SCORE, Channels.base(() -> 0.0));
        channels.put(TOP_LEXICAL, Channels.base(() -> 0.0));
        channels.put(CONTEXT_COUNT, Channels.base(() -> 0));
        channels.put(DECISION, Channels.base(() -> ""));
        channels.put(ANSWER, Channels.base(() -> ""));
        channels.put(REFUSAL_REASON, Channels.base(() -> ""));
        channels.put(PROMPT_TOKENS, Channels.base(() -> 0));
        channels.put(COMPLETION_TOKENS, Channels.base(() -> 0));
        return channels;
    }

    public String runId() {
        return value(RUN_ID, "");
    }

    public String question() {
        return value(QUESTION, "");
    }

    public String query() {
        return value(QUERY, "");
    }

    public int attempts() {
        return value(ATTEMPTS, 0);
    }

    public double topScore() {
        return value(TOP_SCORE, 0.0);
    }

    public double topLexical() {
        return value(TOP_LEXICAL, 0.0);
    }

    public int contextCount() {
        return value(CONTEXT_COUNT, 0);
    }

    public String decision() {
        return value(DECISION, "");
    }

    public String answer() {
        return value(ANSWER, "");
    }

    public String refusalReason() {
        return value(REFUSAL_REASON, "");
    }

    public int promptTokens() {
        return value(PROMPT_TOKENS, 0);
    }

    public int completionTokens() {
        return value(COMPLETION_TOKENS, 0);
    }
}
