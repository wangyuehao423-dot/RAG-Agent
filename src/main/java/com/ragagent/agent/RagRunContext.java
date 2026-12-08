package com.ragagent.agent;

import com.ragagent.retrieval.RetrievalResult;
import dev.langchain4j.data.message.ChatMessage;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.function.BiConsumer;

/**
 * 一次问答运行的上下文：只活在这一次运行里，不进 State。
 *
 * <p>为什么单独拎出来：框架会在每个节点输出处把 State 序列化一次，
 * 而这些字段全都不可序列化——检索结果不是 {@code Serializable} 记录、
 * langchain4j 的 {@code ChatMessage} 也没有实现它、Reactor 的 sink 更不可能。
 * 放进 State 会在第一个节点之后直接抛 {@code NotSerializableException}（实测）。
 *
 * <p>字段按用途分三组：
 * <ul>
 *   <li><b>输入载荷</b>：history——历史消息，只有拼 prompt 和改写问句时用；</li>
 *   <li><b>过程载荷</b>：contexts——本轮检索结果，每轮整体替换；</li>
 *   <li><b>出口</b>：sink（流式 token）、progress（检索完成回调），同步路径为空实现。</li>
 * </ul>
 */
public final class RagRunContext {

    private final String runId;
    private final List<ChatMessage> history;
    private final Sinks.Many<String> sink;
    private final BiConsumer<Integer, Boolean> progress;

    /** 本轮检索结果。retrieve 节点整体替换，generate 与调用方读它。 */
    private volatile List<RetrievalResult> contexts = List.of();

    /** 已经推给前端的 token 数。流式下自检要靠它判断「还能不能重试」。 */
    private final java.util.concurrent.atomic.AtomicInteger emitted = new java.util.concurrent.atomic.AtomicInteger();

    /** stage 事件只发一次：多轮回边会让闸门重复判定，重复发同一件事前端只会以为卡住。 */
    private final java.util.concurrent.atomic.AtomicBoolean stageSent = new java.util.concurrent.atomic.AtomicBoolean();

    public RagRunContext(String runId,
                         List<ChatMessage> history,
                         Sinks.Many<String> sink,
                         BiConsumer<Integer, Boolean> progress) {
        this.runId = runId;
        this.history = history == null ? List.of() : history;
        this.sink = sink;
        this.progress = progress;
    }

    public String runId() {
        return runId;
    }

    public List<ChatMessage> history() {
        return history;
    }

    public List<RetrievalResult> contexts() {
        return contexts;
    }

    public void setContexts(List<RetrievalResult> contexts) {
        this.contexts = contexts == null ? List.of() : contexts;
    }

    /** 是否走流式：sink 给了才算。 */
    public boolean streaming() {
        return sink != null;
    }

    public Sinks.Many<String> sink() {
        return sink;
    }

    /** 检索判定完成时的回调；未注册时是空实现，直接调即可。 */
    public void publishProgress(int hits, boolean refused) {
        // 只发第一轮：回边（自检不过退回改写）会再经过一次闸门，
        // 那一次再发「已检索到 N 条」等于告诉前端「倒回去了」，纯噪音。
        if (!stageSent.compareAndSet(false, true)) {
            return;
        }
        if (progress != null) {
            progress.accept(hits, refused);
        }
    }

    /** 生成节点每吐一个 token 调一次。 */
    public void markEmitted() {
        emitted.incrementAndGet();
    }

    /**
     * 已经推给前端的 token 数。
     *
     * <p>自检必须读它：流式回答一旦推出去就收不回，此时再判「不合格→重生成」，
     * 前端看到的是 A 的残句接 B 的开头，答案直接串行。非流式恒为 0。
     */
    public int emittedTokens() {
        return emitted.get();
    }
}
