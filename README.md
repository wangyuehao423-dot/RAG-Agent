# RAG Agent

企业知识库智能问答 Agent —— 基于 Spring Boot 3 + LangChain4j 的**深度 RAG** 实现：混合检索、精排、ReAct 工具调用、引用溯源、效果评测。

## 核心特性

| 能力 | 说明 |
| --- | --- |
| **混合检索** | 向量检索（pgvector + HNSW）与 PostgreSQL 全文检索（tsvector / ts_rank）并行，用 RRF（Reciprocal Rank Fusion，倒数排名融合）合并两路结果 |
| **四段流水线** | 两路各召回 30 条 → RRF 融合截到 20 → 交叉编码器精排 → 取前 5 送模型 |
| **两段式拒答** | 向量相似度与词法命中强度双阈值判定，任一达标即放行；阈值为背景分布的 P90 分位数，由标定接口按当前语料自动算出 |
| **ReAct Agent** | LangGraph4j 驱动的推理-行动循环，把知识库检索封装成工具由模型自主调用 |
| **引用溯源** | 答案逐条标注来源文档与原文片段，可点开核对 |
| **SSE 流式输出** | 前端逐字渲染，末帧返回 token 用量用于成本核算 |
| **短期记忆** | 按会话维护最近 N 轮对话上下文，落库可恢复；每轮答完异步摘要压缩 |
| **离线评测** | 187 条有解用例，抽 60 条跑 RAGAS 四指标：忠实度 0.78 / 答案相关性 0.88 / 上下文精确率 0.84 / 召回 0.92；另抽 50 条人工校准裁判，一致率 93.8% |
| **中文分词** | 自实现 ChineseTokenizer，重叠二元组切分，喂给 PG 的 tsvector；查询端用虚词停用表过滤噪声二元组 |

## 技术栈

- Java 17 / Spring Boot 3.5
- LangChain4j 1.20（对话模型 OpenAI 兼容协议）
- LangGraph4j 1.9（Agent 编排）
- PostgreSQL 16 + pgvector（向量库）
- PDFBox 3.0 / Apache POI 5.2（PDF、Word 解析）
- RabbitMQ（异步入库：文档级拆段 + 段级入库 + 摘要队列）
- Python + RAGAS（离线评测）

## 这个项目在解决什么

企业内部文档散落在 PDF、Word、Wiki 里，直接拿大模型回答会踩三个坑：**该找到的没找到**（纯向量检索压不住型号、编号这类精确词）、**找到了却答偏**（无关片段被硬塞进上下文）、**库里没有还硬答**（编造完还配一个假出处）。

这三件事被拆成三道互相独立的关：

1. **召回** —— 向量与中文 bigram 词法两路各取 30 条，RRF 按名次融合压到 20 条，再用 gte-rerank 交叉编码器收敛到 5 条送模型；
2. **相关性** —— 答完之后由独立裁判模型裁决，判为拒答就清空引用，不给"编造 + 出处"同时出现的机会；
3. **拒答** —— 调模型之前先过一道阈值闸门，判据是"任一通道达标即放行"而不是"两路都要达标"，毫秒级返回、不花模型调用。

三道关之外是完整的工程闭环：上传即异步入库（25 条/批向量化、SHA-256 指纹防重复上传）、SSE 流式输出带行级引用溯源、12 条窗口的会话记忆落 PostgreSQL 重启不丢，以及一套可复现的离线评测（187 条用例 + RAGAS 四指标 + 人工校准）。

## 快速开始

### 1. 启动向量库

```bash
docker compose up -d
```

拉起 `pgvector/pgvector:pg16`，映射到本机 `5433` 端口。建表脚本由 Spring Boot 启动时自动执行（`schema.sql`，幂等可重复运行）。

### 2. 填入密钥（只存本地）

密钥**不写进任何配置文件**，只在启动瞬间以环境变量注入：

```bash
copy .env.example .env        # Windows
cp .env.example .env          # macOS / Linux
```

然后编辑 `.env`：

```bash
DEEPSEEK_API_KEY=sk-xxx       # 对话模型
DASHSCOPE_API_KEY=sk-xxx      # 向量化模型与精排模型（通义千问百炼 text-embedding-v3 / gte-rerank）
```

`.env` 已被 `.gitignore` 排除，不会进入仓库。

### 3. 启动应用

```bash
run.cmd        # Windows：读取 .env → 注入环境变量 → 启动
./run.sh       # macOS / Linux
```

脚本只做两件事：把 `.env` 里的键值导出成环境变量，再执行项目自带的 `mvnw`（Maven Wrapper，首次运行会自动下载 Maven，**不要求本机装过 Maven**）。启动日志里会打印 `[INFO] API keys injected from .env`。

不用脚本时（例如在 IDEA 里启动），把这两个变量填进「运行配置 → 环境变量」即可。

打开 http://localhost:8080 使用内置前端页面。

> `application.yml` 里写的是 `${DEEPSEEK_API_KEY}`，**没有默认值**。密钥没注入会直接启动失败并指向缺失的变量名——这是刻意设计，比拿占位符跑出 401 好排查得多。

## API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/documents` | 上传文档（multipart，支持 PDF/Word/TXT/Markdown），自动解析、切块、向量化入库 |
| GET | `/api/documents` | 文档列表 |
| GET | `/api/documents/{id}/content` | 查看文档原文 |
| DELETE | `/api/documents/{id}` | 删除文档及其分块 |
| POST | `/api/chat` | 同步问答，返回答案 + 引用来源 |
| POST | `/api/chat/stream` | SSE 流式问答 |
| GET | `/api/conversations` | 会话列表 |
| GET | `/api/conversations/{id}/messages` | 历史消息 |
| DELETE | `/api/conversations/{id}` | 删除会话 |
| POST | `/api/retrieval/calibrate` | 用已知无关查询跑全库，取背景分布 P90 标定拒答阈值 |
| POST | `/api/eval/export` | 导出评测集四列 JSONL 供 RAGAS 计算 |
| GET | `/api/eval/report` | 读最近一次评测结果与基线差异 |

## 关键参数

在 `src/main/resources/application.yml` 的 `app` 段下可调：

```yaml
app:
  retrieval:
    vector-top-k: 30        # 向量通道召回条数
    bm25-top-k: 30          # 词法通道召回条数
    candidate-top-k: 20     # 融合后送精排的候选数
    fusion-top-k: 5         # 精排后留给模型的条数
    rrf-k: 60               # RRF 平滑常数
    similarity-threshold: 0.45   # 兜底值；实际生效值由标定接口写入数据库
    lexical-threshold: 0.05      # 词法命中强度下限，同样是兜底值
  rerank:
    enabled: true           # 精排开关，失败自动降级回 RRF 顺序
    model: gte-rerank-v2    # 交叉编码器模型
    timeout-ms: 3000        # 精排超时，超时按失败处理
  chunking:
    max-chars: 600          # 单块目标上限
    min-chars: 120          # 累积到此长度才独立成块
  ingestion:
    segment-max-chunks: 100 # 一段最多装多少块，超了就拆成多段
  memory:
    max-messages: 12        # 短期记忆窗口
```

## 离线评测

评测集存在 `eval_cases` 表（问题 + 一句标准答案），分三步跑：

```bash
# 1. 导出四列数据（question / answer / contexts / ground_truth）
curl -X POST http://localhost:8080/api/eval/export

# 2. 交给 RAGAS 算四个指标，结果回写 eval_runs 表
python scripts/ragas_eval.py --input data/eval/eval-xxxx.jsonl

# 3. 看报告与基线差异
curl http://localhost:8080/api/eval/report
```

### 实测结果

评测集 **187 条有解用例**（每条都逐条校验过能在语料里找到依据；无关题另设一批，只用于标定阈值与验收拒答，不混进这四个指标）。每轮固定随机种子抽 60 条：

| 指标 | 值 | 在衡量什么 |
| --- | --- | --- |
| 忠实度 faithfulness | **0.78** | 答案的每句主张是否能被检索片段支持（有没有编造） |
| 答案相关性 answer_relevancy | **0.88** | 答案是否正面回答了这个问题 |
| 上下文精确率 context_precision | **0.84** | 召回的片段里有多少是真正用得上的 |
| 上下文召回 context_recall | **0.92** | 该找到的依据有没有被召回来 |

四个值来自 60 条样本的均值（faithfulness 有 2 条裁判调用失败，按 58 条算，脚本会在成功率不足时告警而不是拿残缺样本充数）。

**人工校准**：RAGAS 的分数只是"自评"，得先证明裁判本身可信。另抽 50 条，用 faithfulness ≥ 0.6（RAGAS 官方及格线）自动判对错，再与人工逐条判定比对——50 条里 2 条判不了（指标为 None），48 条可判定中 45 条一致，**一致率 93.8%**，裁判可以拿来当回归门禁。

复现方式：`python scripts/ragas_eval.py --input data/eval/eval-xxxx.jsonl --sample 60 --workers 2`。结果按 `{文件名}-n{实际条数}-{指标}.json` 落缓存，中断后 `--retry-failed` 可只补失败的那部分；抽样表与判定页分别由 `scripts/build_calib_sheet.py`、`scripts/gen_calib_result.py` 生成。

## 目录结构

```
src/main/java/com/ragagent/
├── agent/          # ReAct Agent 与知识库检索工具
├── config/         # 对话记忆、RabbitMQ 拓扑等 Bean 配置
├── controller/     # REST 接口
├── dto/            # 请求/响应模型
├── eval/           # 评测数据导出与报告
├── exception/      # 全局异常处理
├── ingestion/      # 文档解析、切块、分段入库流水线
├── memory/         # 会话记忆持久化（JDBC）与摘要
├── observability/  # 链路追踪日志
├── repository/     # 数据访问
├── retrieval/      # 混合检索、RRF 融合、精排、阈值标定
└── util/           # 中文分词、模型调用保护
```

## License

MIT
