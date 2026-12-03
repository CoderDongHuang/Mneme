# 运行质量与流式回答指标

Python 内部 `/metrics` 提供 Prometheus 指标。该端点不经过 Gateway 用户接口，不应公开暴露到公网。所有路径标签使用路由模板；不将用户、会话、请求正文、异常文本或任意取消原因作为标签。

| 指标 | 计时口径 |
| --- | --- |
| `mneme_python_http_request_duration_seconds` | 请求进入 ASGI 到响应 body 和资源清理结束；异常、取消也计入 |
| `mneme_python_http_response_headers_seconds` | 响应头成功交付给 ASGI server 的时间 |
| `mneme_python_sse_ttft_seconds` | 首个带数据的 `token` 事件完整交付时间，不包含仅收到 meta/响应头的流 |
| `mneme_python_sse_answer_duration_seconds{event="done\|error"}` | 回答终态事件交付时间，包含请求准备、检索、核验和终态前的处理；不是纯模型推理耗时 |
| `mneme_python_sse_duration_seconds` | 流的完整生命周期，包含关闭上游和清理；按 outcome、reason 区分 |
| `mneme_python_sse_ends_total` | 每个流恰好记录一次结束，用于完成率和中断率 |

`outcome` 为 `completed`、`client_disconnect`、`transport_error`、`cancelled`、`error`、`http_error` 或 `incomplete`。只有 done 和最终 body 发送成功且无异常才记 completed。`reason` 默认等于 outcome，已知阶段原因可为 model_timeout、model_error、grounding_failed、memory_failed、user_stopped；未知原因不会扩张标签。

当前浏览器停止按钮通过断开连接停止生成，服务端只能确定 client_disconnect，无法据此区分用户点击停止和网络断开。user_stopped 仅预留给显式业务信号，不能将所有断开伪报为用户停止。模型超时后成功发送降级回答可为 completed / model_timeout，表示传输完成，不表示模型成功。无 token 的流不产生 TTFT 样本；无终态事件的流不产生 answer_duration 样本。

示例 PromQL（无请求时比率无值；按实例聚合后再计算）：

```promql
# 5 分钟内传输中断比例，业务错误单独观察
sum(rate(mneme_python_sse_ends_total{outcome=~"client_disconnect|transport_error|cancelled|incomplete"}[5m]))
  / sum(rate(mneme_python_sse_ends_total[5m]))

# 首 Token p95
histogram_quantile(0.95, sum by (le, path) (rate(mneme_python_sse_ttft_seconds_bucket[5m])))

# 完整流 p95，包含中断的实际寿命
histogram_quantile(0.95, sum by (le, path) (rate(mneme_python_sse_duration_seconds_bucket[5m])))

# 按结束阶段检查故障
sum by (outcome, reason) (rate(mneme_python_sse_ends_total[5m]))
```

回归：`python -m pytest tests/test_http_lifecycle_metrics.py -q`。包含可控时钟区分响应头、TTFT、终态和最终清理，真实 Uvicorn/TCP 的 30 秒流，以及提前断开后的资源释放和中断指标。

## 持续质量采集

现有 `docker-compose.observability.yml` 将 Agent `/metrics` 和 Gateway `/actuator/prometheus` 每 15 秒采集到持久 Prometheus 卷，保留 30 天。部署入口见 [生产部署](PRODUCTION_DEPLOYMENT.md)。多实例查询先对每条时序计算 rate，再聚合，以处理各实例独立重启。

| 数据 | 运行指标与口径 |
| --- | --- |
| 检索 | `mneme_retrieval_requests_total{outcome="nonempty\|empty\|error"}` 统计通过云处理授权后进入检索的结果。`mneme_retrieval_fallbacks_total{stage="semantic_error\|fts_error\|lexical_scan"}` 统计降级阶段，单次检索可发生多次阶段变更 |
| 引用与拒答 | `mneme_qa_answers_total{outcome}` 覆盖 accepted、no_evidence、invalid_citation、verification_limit、unsupported、verification_error、verification_skipped。仅记录资料问答的核验结果，accepted 表示程序通过核验，verification_skipped 表示演示或确定性测试路径 |
| OCR | `mneme_ocr_pages_total{outcome="recognized\|empty\|unavailable"}` 覆盖尝试 OCR 的 PDF 页，取消及租约丢失继续传播。`mneme_ocr_page_confidence` 保存有有效置信度页的平均 Tesseract 置信度分布，范围 0–1，原有逐页低于 0.6 警告保留 |
| 模型 | `mneme_llm_requests_total` 按调用尝试计数，`mneme_llm_fallbacks_total` 统计切换降级模型，`mneme_llm_input_tokens_total`、`mneme_llm_output_tokens_total`、`mneme_llm_estimated_cost_usd_total` 保存按输入和请求输出上限预留的估算，`mneme_llm_budget_blocks_total` 统计预算拒绝。实际账单按供应商记录核对 |
| 流式交付 | `mneme_python_sse_ends_total` 的有限 outcome 与 reason 见上文，断开、取消、错误及不完整交付进入趋势报告的失败分子 |
| 持久任务 | Gateway 的 `mneme_processing_tasks_total{type,outcome="completed\|retry\|failed"}` 统计每次认领执行后的结果。重试比例以执行结果次数为分母，同一任务多次执行分别计数 |

指标标签使用代码内固定状态，采集报告仅输出聚合数值。用户、会话、文档标识、正文、模型回答、文件名和异常原文均无新增指标标签。

短窗口验收沿用原采集器，完整 CI 在真实业务流程完成后保存报告。

```powershell
python scripts/collect_operational_trends.py --url http://127.0.0.1:8001/metrics --gateway-url http://127.0.0.1:8080/actuator/prometheus --samples 3 --interval 5 --report artifacts/operational-trends.json
```

`quality_trend` 包含窗口增量、每分钟增量、空召回比例、QA 拒答比例、SSE 失败比例、任务重试比例和 OCR 页均置信度。缺少指标、无分母样本或检测到计数回退时，对应结果为 null；计数回退列入 counter_resets。短窗口报告只比较首尾聚合值，长期与多实例趋势使用 Prometheus 的逐时序 rate。原报告 status 继续表示 HTTP 时序基数门限结果，各质量项按其样本和口径解读。

```promql
# 空召回比例
sum(rate(mneme_retrieval_requests_total{outcome="empty"}[1h])) / sum(rate(mneme_retrieval_requests_total[1h]))

# 资料问答拒答比例
sum(rate(mneme_qa_answers_total{outcome=~"no_evidence|invalid_citation|verification_limit|unsupported|verification_error"}[1h])) / sum(rate(mneme_qa_answers_total[1h]))

# OCR 页均置信度
sum(rate(mneme_ocr_page_confidence_sum[1h])) / sum(rate(mneme_ocr_page_confidence_count[1h]))

# 每小时估算预留费用
sum(rate(mneme_llm_estimated_cost_usd_total[1h])) * 3600

# 持久任务重试比例
sum(rate(mneme_processing_tasks_total{outcome="retry"}[1h])) / sum(rate(mneme_processing_tasks_total[1h]))
```

## 评测数据与质量口径

运行空召回比例描述请求结果，Recall@K、MRR 和引用元数据完整性使用带正确证据标注的固定数据集计算。引用语义准确性、无答案拒答正确率及 OCR 字符错误率使用真实模型评审、标注原文和人工复核解释。Tesseract 置信度与程序 accepted 状态分别保留其算法口径。

现有 `model-quality.yml` 每周执行真实 RAG、测验、Embedding 与 OCR/Qwen-VL 门禁，保留报告及 provenance，趋势比较校验数据集、模型、Prompt、源码与依赖摘要。配置变化后先建立新的可比基线，再取得独立运行报告形成趋势；insufficient_history 保留为历史不足。该工作流的真实 RAG 生成与核验使用在线模型，检索 embedding 配置为 offline。另有真实 Embedding 配对评测。生产云向量检索的端到端质量仍按匹配配置单独评估。详细评分字段见 [文档解析与 RAG](rag.md)。

当前外部评测只使用版本化的 `target_domain_manifest.json` 固定产品域数据，标注 deidentified_benchmark、sanitized，来源为无用户记录或秘密的整理样本。RAG、测验及 Embedding 分别设置 0.08、0.02、0.01 USD 估算上限与固定抽样数，OCR/Qwen-VL 使用固定合成页和限定图片。将来引入用户材料时，需要明确授权、脱敏验证和调用预算，并核对报告与外部模型服务的数据留存范围。
