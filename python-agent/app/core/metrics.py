from prometheus_client import Counter, Gauge, Histogram


LLM_REQUESTS = Counter(
    "mneme_llm_requests_total", "LLM requests", ["mode", "provider", "outcome"]
)
LLM_FALLBACKS = Counter(
    "mneme_llm_fallbacks_total", "Requests switched to the fallback model", ["mode"]
)
LLM_ACTIVE = Gauge("mneme_llm_active_requests", "Currently running model requests")
LLM_INPUT_TOKENS = Counter(
    "mneme_llm_input_tokens_total", "Estimated input tokens sent to LLM providers", ["provider"]
)
LLM_OUTPUT_TOKENS = Counter(
    "mneme_llm_output_tokens_total", "Estimated output tokens requested from LLM providers", ["provider"]
)
LLM_ESTIMATED_COST = Counter(
    "mneme_llm_estimated_cost_usd_total", "Estimated LLM spend in USD", ["provider"]
)
LLM_BUDGET_BLOCKS = Counter(
    "mneme_llm_budget_blocks_total", "LLM requests rejected by the daily budget"
)

RETRIEVAL_REQUESTS = Counter(
    "mneme_retrieval_requests_total", "Retrieval outcomes", ["outcome"]
)
RETRIEVAL_FALLBACKS = Counter(
    "mneme_retrieval_fallbacks_total", "Retrieval fallback stages", ["stage"]
)
QA_ANSWERS = Counter(
    "mneme_qa_answers_total", "Evidence QA validation outcomes", ["outcome"]
)
OCR_PAGES = Counter(
    "mneme_ocr_pages_total", "PDF page OCR outcomes", ["outcome"]
)
OCR_CONFIDENCE = Histogram(
    "mneme_ocr_page_confidence", "Mean Tesseract confidence per recognized PDF page",
    buckets=(0.0, 0.2, 0.4, 0.6, 0.8, 0.9, 1.0),
)

INPUT_REJECTIONS = Counter(
    "mneme_input_rejections_total",
    "Requests rejected because input validation or safety limits failed",
    ["source", "reason"],
)
REFLECTION_LEASE_ACQUISITIONS = Counter(
    "mneme_reflection_lease_acquisitions_total",
    "Distributed reflection lease acquisitions",
    ["backend"],
)
REFLECTION_LEASE_CONTENTIONS = Counter(
    "mneme_reflection_lease_contentions_total",
    "Reflection lease acquisition attempts blocked by another worker",
)
REFLECTION_LEASE_TAKEOVERS = Counter(
    "mneme_reflection_lease_takeovers_total",
    "Reflection leases acquired after a previous lease expired",
)
