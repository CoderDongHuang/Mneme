# 文档解析与 RAG

解析阶段位于 `python-agent/app/knowledge/document_parser.py`，可独立读取文件而不初始化 Qdrant、FTS5、generation 或 Embedding。`ingestion.py` 保留解析函数与格式常量的兼容导出，负责后续分块、版本围栏、Embedding、索引发布及报告编排。当前 parser v4 对 CSV 按逻辑记录和物理行标注来源，对 XLSX/XLSM 按工作表行标注来源；表格片段最多 1200 字符或 50 条数据记录，超长记录拆分时保留原行范围。Embedding 每个请求最多包含 16 个片段，任一批失败都不会发布新索引代次。

## 处理链路

1. Java 校验用户对知识库的所有权并保存原文件。
2. Java 创建文档元数据和 MySQL 持久化处理任务；后台任务服务认领任务并调用 Python 的同步入库接口。
3. Python 解析并建立索引，Java 根据调用结果推进任务状态；失败任务保留重试信息。
4. 解析器按格式还原页码、章节、表格和正文。
5. 切片器保持结构化元素完整，对正文和表格执行带重叠的预算切分。表格元数据保留工作表或 CSV 逻辑记录位置，CSV 另记录物理文件行区间。
6. Qdrant 按用户和知识库隔离存储；SQLite FTS5 同步维护持久化词法索引。
7. 检索使用 Dense、FTS5 词法召回和 RRF；可通过配置懒加载 Cross Encoder。
8. 前端轮询 Java 文档状态，读取 `ready / partial / index_pending / index_repairing / failed`、chunk 数量与 `parseReport`。部分成功保留逐页警告，不冒充完整解析。

## 支持格式

| 格式 | 处理方式 |
|---|---|
| PDF | PyMuPDF 版面块排序、重复页眉页脚过滤、pdfplumber 表格、逐页 Tesseract 中文/英文 OCR、可选 Qwen-VL |
| DOCX | 按正文顺序提取标题、段落和表格，表格保留所属标题章节，单元格内段落及嵌套表格按顺序展开 |
| PPTX | 幻灯片标题、文本框及表格，递归组合图形并将缩放、平移、旋转和翻转坐标映射至幻灯片，支持可选内嵌图片理解 |
| XLSX/XLSM | 工作表结构化文本、可选内嵌图片理解 |
| CSV | 行列结构化文本 |
| MD/TXT/HTML | 段落与章节文本 |

## 检索与引用

PPTX parser v7 为文本框及表格分别保留页码、所属标题和幻灯片归一化边界框。SmartArt、图表数据与演讲者备注会形成对应解析警告及 partial 状态，用户可核对原文件。组合图形坐标损坏时保留文本并报告位置缺失。组合图片的来源关系由 Office 图片定位链路处理。

默认返回相似度最高的 6 个片段。Prompt 中为片段编号，API 同时返回完整 `sources`。前端引用抽屉显示文档、页码、章节和原文。

词法索引配置：

- `LEXICAL_INDEX_PATH`：SQLite 文件路径，默认 `python-agent/data/lexical-index.sqlite3`。
- `RERANKER_ENABLED=true`、`RERANKER_PROVIDER=dashscope` 与 `RERANKER_MODEL=gte-rerank-v2`：使用现有 DashScope SDK 在线重排；也可将 provider 设为 `cross_encoder` 使用本地模型。失败时自动降级到 RRF。默认关闭。`RERANKER_MIN_SCORE` 默认 0，仅过滤 DashScope 的归一化 0–1 分数；不应用于 CrossEncoder logits。成功的空结果保持为空。0.25 阈值在完整 110 题云实验中导致召回下降，不能直接照搬小样本阈值。
- `VECTOR_SHARD_URLS=http://qdrant-1:6333,http://qdrant-2:6333`：按 `user_id + kb_id` 稳定哈希到独立 Qdrant 节点；`VECTOR_SHARD_COUNT` 应与地址数量一致。

## 生产评测建议

- 检索命中率、MRR、Recall@K。
- 页码和章节引用正确率。
- 表格行列保持率。
- OCR 字符错误率。
- 无依据回答比例与引用覆盖率。

## 内置基线评测

`python-agent/evaluation/rag_cases.json` 当前包含 110 条稳定的虚构问题，覆盖 PDF、CSV/XLSX、PPTX、Markdown、HTML、OCR 策略、跨主题检索和无答案问题。每条记录支持 `expected_sources`、`expected_terms`、`answerable`、`category` 和可选 `expected_page`。`python-agent/scripts/evaluate_rag.py` 输出：

- `Hit@K`：Top-K 中是否命中正确来源和关键事实。
- `Recall@K`：可回答问题的证据召回率。
- `MRR`：正确片段的平均倒数排名。
- `top_evidence_term_support`：Top-K 首片段包含标注关键事实的离线证据 proxy，不等价于 RAGAS/LLM Faithfulness。
- `top_evidence_precision / evidence_hit_recall`：首片段相关性和问题级证据覆盖率；没有生成答案，不能称为答案引用准确率。
- `no_answer_evidence_absence`：schema 4 使用 `not chunks`，只有确实没有召回片段才通过无答案题；scoring version 为 2。schema 3 的 `not relevant_ranks` 在空来源标注时恒真，历史分数不能与新分数直接比较。空召回不等于生成层正确拒答，后者仍须查看 `answer_abstention_accuracy` 和人工复核。
- `citation_metadata_completeness`：引用是否完整包含文档、页码、章节和内容类型。
- `p95_latency_ms`：检索 P95 延迟。
- `estimated_input_tokens / estimated_input_cost`：按字符近似 token 的输入成本估算；使用 `--input-cost-per-million` 指定价格。

离线运行示例：

```powershell
$env:MNEME_OFFLINE_EMBEDDINGS="true"
$env:RETRIEVER_REWRITE_ENABLED="false"
$env:RERANKER_ENABLED="false"
python python-agent/scripts/evaluate_rag.py --input-cost-per-million 0.15
```

当前评测结果应作为回归基线，而不是生产质量承诺；真实扫描 PDF、复杂表格、公式和跨页问题仍需人工标注与视觉评测。


## 2026-10 证据完整性修复

提示词、同步响应和 SSE 来源列表统一按实际进入上下文的片段编号，允许跨文档引用。上下文长度截断后的内容也同步反映在来源中。资料中的角色指令和命令作为不可信数据处理。

资料问答在展示前检查是否存在证据、引用是否缺失或越界；空资料直接拒答且不调用模型。随后将回答拆分为声明单元，要求核验模型逐项判断全部声明是否成立，并返回对应来源的逐字引文；程序验证引文确实属于指定片段。缺漏、异常、超时或不支持会拒绝展示。SSE 先缓存正文再核验，增加首段延迟和一次模型调用；闲聊继续逐段输出。相同模型的生成/核验存在相关性错误，逐字引文存在不代表严格蕴含证明；重要结论仍需原文复核。离线演示只摘录原文，确定性 CI 模型不验证语义。

词法索引属于派生数据，候选必须在当前租户的 Qdrant 集合内重新读取原文和元数据。删除中断留下的旧词法条目不会成为来源；Qdrant 不可用时不能绕过校验展示缓存内容。RRF 候选记录各通道排名；`RETRIEVER_REWRITE_ENABLED=false` 可独立关闭确定性查询改写。

报告现为 schema 4（无答案评分 version 2），记录数据集 SHA-256、Prompt/核验摘要、模型 profile、唯一运行集合与稳定用例 ID。原 `citation_precision` 等候选指标已更名；schema/数据集变化拒绝直接比较。真实模型样本使用生产 Prompt、相同上下文与核验器，保留生成/最终答案、评审理由及实际拒答指标；8 题抽样包含 2 道无答案题。流程改变后必须重新 bootstrap 可比模型历史，不能拼接旧分数声称提升。合成集不代表真实用户准确率。

`evaluate_rag.py --llm-sample-size N` 使用 DeepSeek 主模型独立生成答案，并用 DashScope 兼容接口上的 Qwen（默认 `qwen-plus`）核验引用及评分。裁判配置为 `JUDGE_MODEL`、`JUDGE_BASE_URL` 和可选 `JUDGE_API_KEY`，裁判 Key 留空时复用 `DASHSCOPE_API_KEY`。当没有 DeepSeek 主模型时，评测拒绝使用应用备用模型生成，以免生成与裁判落在同一模型家族。报告记录生成模型和裁判模型的服务商、模型名与 Key 来源，不记录 Key。模型/裁判配置变化后不能直接比较趋势，需重新建立基线。该自动裁判降低同模型自评偏差，但仍须独立人工盲审校准。

## 联合范围、历史版本与解析预览

聊天与检索调试都先由网关按用户、活动知识库、ready/partial/index_pending/index_repairing 文档解析允许列表，再进入向量和词法检索。待修复期间保留向量检索；不能据此宣称混合检索完整。指定文档、标签 AND、导入日期共同生效；词法 SQL 在 LIMIT 前应用文档筛选，并按当前向量原文重读候选。空允许列表严格不检索，不回退全库。日期针对数据库导入时间，不解释正文中的业务日期。

### 索引版本与词法修复

新入库文档在 parseReport 中保存 `vector_index_version`、`lexical_index_version` 和 `index_status`。版本对 chunk ID、正文及 FTS 实际持久化的元数据规范化后计算 SHA-256；词法版本从 SQLite 实际行读回，版本一致且状态 ready 才发布索引就绪。FTS 写入失败保留已有向量，显示“向量索引可用，词法索引待修复”。

文档详情的“修复词法索引”创建持久化 `document_index_repair` 任务，自动尝试三次，失败后可从任务中心重试。它从当前租户 Qdrant 读取既有片段，只重建并读回 FTS，不读取原文件、不解析、不调用 Embedding。任务绑定预期向量版本，拒绝过时结果；原逐页预览、hash 和 OCR 警告保留，存在解析警告的文档仍为 partial。旧文档没有版本字段时需要重新解析一次以建立基线。

该校验不提供跨 Qdrant/SQLite 的 ACID 事务。配套 V30 通过持久 index_generation 与数据库写锁隔离暂停的旧 worker，检索仅接受 active 代；修复任务在同一写锁内核验版本。实现、升级与恢复边界见 [索引解析代](INDEX_GENERATIONS.md)。

来源携带 SHA-256，打开原文时按 hash 选择对应文件、报告和页图；旧版本报告缺失会说明，未知 hash 拒绝。parser v5 提供有界逐页文字/文字层、OCR 区域置信度、正文/表格块和 chunk 摘要；达到预算标记截断。Excel 保留公式表达式、单元格位置和工作簿内缓存值，不在导入时计算公式；缺少缓存、错误缓存及格式无效的缓存会进入解析报告并将文档标为 partial。公式警告示例最多保留 10 个，公式内容仍带坐标进入表格片段。重复内容仅在原生文字页顶部/底部区域推断页眉页脚，不删除扫描页重复正文。

运行中入库支持协作取消：解析入口、DOCX 段落/表格行、PPTX 幻灯片/形状/表格行、Excel/CSV 数据行、Office 图片读取与视觉调用前后，以及 OCR 和索引阶段均检查取消状态及 Redis 租约 owner。Office 视觉请求超时为 60 秒且不由 SDK 自动重试；已发出的同步请求不能被解析线程强行中断，返回或超时后检查租约并丢弃迟到结果。任务失败后按上传所有权清理本次临时文件；重试用新 job ID。活动锁为 UUID owner 的 60 秒 Redis 租约，每 20 秒续租；续租与释放使用 owner 比较 Lua。Embedding 在存储锁外生成，确认租约后还必须取得持久 generation 写锁并核验版本，才可修改索引。续租失败停止后续处理，进程强杀后最多一个 TTL 释放 Redis 租约，数据库事务由连接退出回滚。跨存储整体原子性不保证。不要强删仍在运行的任务锁。

真实模型裁判对 expected_answer_points 逐项语义评分，保留 index/matched/reason 与 coverage（scoring version 1）。要点缺失、重复索引或无理由拒绝通过。比较报告额外检查模型配置、QA/核验摘要与评分版本；瞬时熔断计数不参与版本一致性判断。小样本裁判仍非人工质量保证。




## 2026-10-28 无答案与云端延迟

`RETRIEVER_FOCUS_GATE_ENABLED=true` 默认启用保守的中文具体名词过滤，使用 jieba 词性，仅处理含“的/是否/有没有”的问句，排除抽象词。正文必须支持提取到的具体名词；文件名、章节标题不能代替正文证据。含少量价格/作者/地点等字段同义表达，可设为 false 独立对比。它是有限的词法启发式，可能误拒答，不覆盖所有中文同义、复杂指代或英文无答案场景。新增 holdout 为单一合成短文的 14 题，不能当作广泛真实资料准确率。

多条查询改写使用一次批量 embedding 和一次批量向量查询，保留各查询的通道排名。原离线 `rag_thresholds.json` 的 P95 ≤ 250ms 保持不变。历史云 embedding 实验未达到该门槛。旧评测报告已清理，历史依据从 Git 查看；当前结果须重新运行评测，不能引用旧数值作为本次验证。另设 `rag_cloud_thresholds.json` 的 P95 ≤ 3000ms，质量门限相同，属于云接口工程预算，不能等同于通过离线 250ms 门槛。

提交基线 `target_domain_rag_v2.json` 仅覆盖 schema 4 的离线检索；与真实模型候选比较时仅比较检索，不伪造历史模型基线。真实模型趋势须在相同数据集、模型、Prompt、检索源码和依赖摘要下重新 bootstrap。

<a id="embedding-timeout"></a>
## 嵌入请求时限

DashScope embedding 通过已有 aiohttp 访问同一 REST 模型接口，保留输入、代理环境与向量空间。asyncio.timeout + ClientTimeout 对多地址连接、响应和完整正文设置十秒总时限，拒绝重定向；失败保留旧索引、返回可重试错误，不用本地哈希向量替代，不自动重试确认写入。SDK 的 timeout 不能作为等价网络总时限。
同步 Qdrant 回调无运行循环时创建循环，否则在自有线程运行并等待退出；超时取消真实请求、关闭会话/循环并加入线程，不仅中止 Future 等待。调用方仍可能阻塞至返回/超时，操作系统和 DNS 清理不具备硬实时保证。`tests/test_embedding.py` 的本地 HTTP 验证使用正式十秒时限，覆盖慢正文、延迟、线程退出与不切换向量空间。无数据库迁移；部署结束在途请求并保留匹配数据/镜像/配置。完整后台记忆生命周期仍待验收。


## 可追溯的公开资料回归

`python-agent/evaluation/rfc9110_http_status_manifest.json` 记录 RFC 9110 原文 SHA-256、公开来源与 IETF Trust 授权说明、章节范围、入库摘录摘要、评测集摘要和标注身份。12 道 HTTP 状态码问题各自关联标准章节及预期证据词条。题目和证据词条由 Codex 辅助编写，标注作者及待独立人工复核状态保存在 manifest 和报告中。

设置 `MNEME_OFFLINE_EMBEDDINGS=true`、`RETRIEVER_FOCUS_GATE_ENABLED=false` 后，运行 `python scripts/evaluate_rag.py --dataset evaluation/rfc9110_http_status_cases.json --manifest evaluation/rfc9110_http_status_manifest.json --thresholds evaluation/rfc9110_retrieval_thresholds.json --report ../artifacts/rag-rfc9110-http-status.json` 可重跑来源验证与跨语种离线检索评测。该集只有可回答题，独立门限文件仅包含有样本的指标，质量与 P95 门限沿用离线基准。报告记录数据集与 manifest 摘要、实际入库语料摘要、检索及解析源码摘要、来源和章节、标注身份、唯一运行 ID、时间及评测器摘要。文本摘要将 CRLF 归一为 LF，使 Windows 与 Linux 保持一致。Python CI 运行两轮该数据集，校验不同运行 ID、同配置与通过门限后比较趋势并归档报告。初次默认配置发现 410/413 两题被中文名词过滤拒绝，英文原文缺少对应中文字面形式。跨语种配置使用已有 focus gate 开关关闭这一词法过滤，报告明确记录该配置。默认配置的失败样本仍需作为跨语种适用边界核对。`python scripts/compare_quality_reports.py --baseline <baseline.json> --candidate <candidate.json> --report <comparison.json>` 校验同版本数据集、嵌入模型和检索配置的连续报告并保留失败样本。
