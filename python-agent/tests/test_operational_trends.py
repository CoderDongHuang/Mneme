import importlib.util
from copy import deepcopy
from pathlib import Path

from prometheus_client import CollectorRegistry, Counter, Histogram, generate_latest


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "collect_operational_trends", ROOT / "scripts" / "collect_operational_trends.py"
)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader
SPEC.loader.exec_module(MODULE)


def test_snapshot_uses_route_templates_and_low_cardinality_counters():
    payload = """
# HELP mneme_python_http_requests_total HTTP requests
# TYPE mneme_python_http_requests_total counter
mneme_python_http_requests_total{method="GET",path="/api/v1/session/{session_id}",status="200"} 2
mneme_python_http_requests_total{method="GET",path="unmatched",status="404"} 1
# HELP mneme_input_rejections_total rejected
# TYPE mneme_input_rejections_total counter
mneme_input_rejections_total{source="request_validation",reason="schema"} 3
# HELP mneme_reflection_lease_takeovers_total takeovers
# TYPE mneme_reflection_lease_takeovers_total counter
mneme_reflection_lease_takeovers_total 1
"""
    report = MODULE.snapshot(payload)
    assert report["http_request_series"] == 2
    assert report["http_unique_paths"] == 2
    assert report["input_rejections_total"] == 3
    assert report["reflection_lease_takeovers_total"] == 1


def test_collect_reports_rejection_rate_and_cardinality(monkeypatch):
    payloads = iter(
        [
            "# TYPE mneme_input_rejections_total counter\nmneme_input_rejections_total 1\n",
            "# TYPE mneme_input_rejections_total counter\nmneme_input_rejections_total 3\n",
        ]
    )
    monkeypatch.setattr(MODULE, "urlopen", lambda *_args, **_kwargs: _Response(next(payloads)))
    report = MODULE.collect("http://metrics", samples=2, interval=0, max_series=10, max_paths=10)
    assert report["status"] == "passed"
    assert report["trend"]["input_rejection_rate_per_minute"] >= 0


def test_quality_trend_aggregates_actual_metrics_without_private_labels():
    registry = CollectorRegistry()
    retrieval = Counter("mneme_retrieval_requests_total", "retrieval", ["outcome"], registry=registry)
    qa = Counter("mneme_qa_answers_total", "qa", ["outcome"], registry=registry)
    sse = Counter("mneme_python_sse_ends_total", "sse", ["outcome", "path"], registry=registry)
    cost = Counter("mneme_llm_estimated_cost_usd_total", "cost", ["provider"], registry=registry)
    confidence = Histogram("mneme_ocr_page_confidence", "confidence", registry=registry)
    tasks = Counter("mneme_processing_tasks_total", "tasks", ["outcome", "type"], registry=registry)
    retrieval.labels("nonempty").inc(2)
    qa.labels("accepted").inc(2)
    sse.labels("completed", "/private-session-value").inc(2)
    cost.labels("private-provider-value").inc(0.01)
    tasks.labels("completed", "document_ingestion").inc(2)
    first = MODULE.snapshot(generate_latest(registry).decode())
    retrieval.labels("empty").inc()
    qa.labels("invalid_citation").inc()
    sse.labels("client_disconnect", "/private-session-value").inc()
    cost.labels("private-provider-value").inc(0.02)
    tasks.labels("retry", "document_ingestion").inc()
    confidence.observe(0.4)
    confidence.observe(0.8)
    last = MODULE.snapshot(generate_latest(registry).decode())
    result = MODULE.quality_trend(first, last)
    assert last["quality"]["retrievals_total"] == 3
    assert result["delta"]["invalid_citations_total"] == 1
    assert abs(result["delta"]["llm_estimated_cost_usd_total"] - 0.02) < 1e-9
    assert result["ratios"]["empty_retrieval_ratio"] == 1
    assert result["ratios"]["qa_refusal_ratio"] == 1
    assert result["ratios"]["sse_failure_ratio"] == 1
    assert result["ratios"]["task_retry_ratio"] == 1
    assert abs(result["ratios"]["ocr_confidence_mean"] - 0.6) < 1e-9
    assert "private" not in str(last)


def test_missing_idle_and_reset_metrics_are_not_successful_quality_samples():
    empty = MODULE.snapshot("")
    assert all(value is None for value in empty["quality"].values())
    first = deepcopy(empty)
    first["quality"]["retrievals_total"] = 10
    first["quality"]["empty_retrievals_total"] = 2
    first["quality"]["qa_answers_total"] = 0
    first["quality"]["qa_refusals_total"] = 0
    last = deepcopy(first)
    last["quality"]["retrievals_total"] = 1
    trend = MODULE.quality_trend(first, last)
    assert trend["delta"]["retrievals_total"] is None
    assert trend["ratios"]["empty_retrieval_ratio"] is None
    assert trend["ratios"]["qa_refusal_ratio"] is None
    assert trend["ratios"]["task_retry_ratio"] is None
    assert trend["counter_resets"] == ["retrievals_total"]


def test_collect_reads_optional_gateway_and_preserves_existing_entry_point(monkeypatch):
    calls = []

    def read(url, **_kwargs):
        calls.append(url)
        return _Response("# TYPE mneme_processing_tasks_total counter\n"
                         "mneme_processing_tasks_total{outcome=\"retry\",type=\"document_ingestion\"} 2\n"
                         if url.endswith("gateway") else "")

    monkeypatch.setattr(MODULE, "urlopen", read)
    report = MODULE.collect("http://agent", 2, 0, 10, 10, "http://gateway")
    assert report["latest"]["quality"]["task_retries_total"] == 2
    assert calls == ["http://agent", "http://gateway", "http://agent", "http://gateway"]


class _Response:
    def __init__(self, payload):
        self.payload = payload

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self):
        return self.payload.encode()
