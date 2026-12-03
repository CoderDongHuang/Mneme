"""Collect a small, repeatable operational trend report from Prometheus metrics."""

import argparse
import json
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.request import urlopen

from prometheus_client.parser import text_string_to_metric_families


QUALITY_METRICS = {
    "retrievals_total": ("mneme_retrieval_requests_total", {}),
    "empty_retrievals_total": ("mneme_retrieval_requests_total", {"outcome": {"empty"}}),
    "retrieval_errors_total": ("mneme_retrieval_requests_total", {"outcome": {"error"}}),
    "retrieval_fallbacks_total": ("mneme_retrieval_fallbacks_total", {}),
    "qa_answers_total": ("mneme_qa_answers_total", {}),
    "qa_refusals_total": ("mneme_qa_answers_total", {"outcome": {
        "no_evidence", "invalid_citation", "verification_limit", "unsupported", "verification_error",
    }}),
    "invalid_citations_total": ("mneme_qa_answers_total", {"outcome": {"invalid_citation"}}),
    "ocr_pages_total": ("mneme_ocr_pages_total", {}),
    "ocr_unavailable_total": ("mneme_ocr_pages_total", {"outcome": {"unavailable"}}),
    "ocr_empty_total": ("mneme_ocr_pages_total", {"outcome": {"empty"}}),
    "ocr_confidence_sum": ("mneme_ocr_page_confidence_sum", {}),
    "ocr_confidence_count": ("mneme_ocr_page_confidence_count", {}),
    "llm_attempts_total": ("mneme_llm_requests_total", {}),
    "llm_fallbacks_total": ("mneme_llm_fallbacks_total", {}),
    "llm_input_tokens_total": ("mneme_llm_input_tokens_total", {}),
    "llm_output_tokens_total": ("mneme_llm_output_tokens_total", {}),
    "llm_estimated_cost_usd_total": ("mneme_llm_estimated_cost_usd_total", {}),
    "llm_budget_blocks_total": ("mneme_llm_budget_blocks_total", {}),
    "sse_ends_total": ("mneme_python_sse_ends_total", {}),
    "sse_failures_total": ("mneme_python_sse_ends_total", {"outcome": {
        "client_disconnect", "transport_error", "cancelled", "error", "http_error", "incomplete",
    }}),
    "task_attempts_total": ("mneme_processing_tasks_total", {}),
    "task_retries_total": ("mneme_processing_tasks_total", {"outcome": {"retry"}}),
    "task_failures_total": ("mneme_processing_tasks_total", {"outcome": {"failed"}}),
}


def _families(payload: str):
    return {family.name: family for family in text_string_to_metric_families(payload)}


def _family(families: dict, name: str):
    base = name.removesuffix("_total").removesuffix("_sum").removesuffix("_count")
    return families.get(base) or families.get(name)


def _counter(families: dict, name: str, labels: dict | None = None) -> float:
    family = _family(families, name)
    if family is None:
        return 0.0
    return sum(float(sample.value) for sample in family.samples
               if sample.name == name and all(sample.labels.get(key) in values
                                               for key, values in (labels or {}).items()))


def snapshot(payload: str, gateway_payload: str | None = None) -> dict:
    families = _families(payload)
    if gateway_payload is not None:
        families.update(_families(gateway_payload))
    request_family = families.get("mneme_python_http_requests")
    paths = set()
    request_series = 0
    unmatched_series = 0
    if request_family:
        for sample in request_family.samples:
            if sample.name != "mneme_python_http_requests_total":
                continue
            request_series += 1
            path = sample.labels.get("path", "")
            paths.add(path)
            if path == "unmatched":
                unmatched_series += 1

    return {
        "captured_at": datetime.now(timezone.utc).isoformat(),
        "quality": {
            field: _counter(families, name, labels) if _family(families, name) is not None else None
            for field, (name, labels) in QUALITY_METRICS.items()
        },
        "input_rejections_total": _counter(families, "mneme_input_rejections_total"),
        "http_request_series": request_series,
        "http_unique_paths": len(paths),
        "http_unmatched_series": unmatched_series,
        "reflection_lease_acquisitions_total": _counter(
            families, "mneme_reflection_lease_acquisitions_total"
        ),
        "reflection_lease_contentions_total": _counter(
            families, "mneme_reflection_lease_contentions_total"
        ),
        "reflection_lease_takeovers_total": _counter(
            families, "mneme_reflection_lease_takeovers_total"
        ),
    }


def _rate(first: dict, last: dict, field: str) -> float:
    started = datetime.fromisoformat(first["captured_at"])
    ended = datetime.fromisoformat(last["captured_at"])
    seconds = max(1.0, (ended - started).total_seconds())
    return max(0.0, float(last[field]) - float(first[field])) / seconds * 60.0


def quality_trend(first: dict, last: dict) -> dict:
    seconds = max(1.0, (datetime.fromisoformat(last["captured_at"])
                        - datetime.fromisoformat(first["captured_at"])).total_seconds())
    before, after = first["quality"], last["quality"]
    deltas = {
        field: after[field] - before[field]
        if before[field] is not None and after[field] is not None and after[field] >= before[field]
        else None
        for field in QUALITY_METRICS
    }
    ratios = {}
    for name, numerator, denominator in (
        ("empty_retrieval_ratio", "empty_retrievals_total", "retrievals_total"),
        ("qa_refusal_ratio", "qa_refusals_total", "qa_answers_total"),
        ("sse_failure_ratio", "sse_failures_total", "sse_ends_total"),
        ("task_retry_ratio", "task_retries_total", "task_attempts_total"),
        ("ocr_confidence_mean", "ocr_confidence_sum", "ocr_confidence_count"),
    ):
        ratios[name] = (deltas[numerator] / deltas[denominator]
                        if deltas[numerator] is not None and deltas[denominator] else None)
    return {
        "delta": deltas,
        "per_minute": {field: value / seconds * 60 if value is not None else None
                       for field, value in deltas.items()},
        "ratios": ratios,
        "counter_resets": [field for field in QUALITY_METRICS
                           if before[field] is not None and after[field] is not None
                           and after[field] < before[field]],
    }


def collect(url: str, samples: int, interval: float, max_series: int, max_paths: int,
            gateway_url: str | None = None) -> dict:
    if samples < 2:
        raise ValueError("samples must be at least 2 to calculate a trend")
    snapshots = []
    for index in range(samples):
        with urlopen(url, timeout=10) as response:
            payload = response.read().decode("utf-8")
        gateway_payload = None
        if gateway_url:
            with urlopen(gateway_url, timeout=10) as response:
                gateway_payload = response.read().decode("utf-8")
        snapshots.append(snapshot(payload, gateway_payload))
        if index + 1 < samples and interval > 0:
            time.sleep(interval)

    first, last = snapshots[0], snapshots[-1]
    failures = []
    if last["http_request_series"] > max_series:
        failures.append(
            f"HTTP metric series {last['http_request_series']} exceeds {max_series}"
        )
    if last["http_unique_paths"] > max_paths:
        failures.append(
            f"HTTP metric paths {last['http_unique_paths']} exceeds {max_paths}"
        )
    return {
        "status": "failed" if failures else "passed",
        "samples": snapshots,
        "latest": last,
        "quality_trend": quality_trend(first, last),
        "thresholds": {"max_http_series": max_series, "max_http_paths": max_paths},
        "trend": {
            "input_rejection_rate_per_minute": _rate(
                first, last, "input_rejections_total"
            ),
            "http_request_series_delta": last["http_request_series"]
            - first["http_request_series"],
            "http_unique_paths_delta": last["http_unique_paths"]
            - first["http_unique_paths"],
            "reflection_lease_contentions_delta": last[
                "reflection_lease_contentions_total"
            ]
            - first["reflection_lease_contentions_total"],
            "reflection_lease_takeovers_delta": last[
                "reflection_lease_takeovers_total"
            ]
            - first["reflection_lease_takeovers_total"],
        },
        "failures": failures,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:8001/metrics")
    parser.add_argument("--gateway-url", help="Internal Gateway /actuator/prometheus endpoint")
    parser.add_argument("--samples", type=int, default=3)
    parser.add_argument("--interval", type=float, default=5.0)
    parser.add_argument("--max-series", type=int, default=200)
    parser.add_argument("--max-paths", type=int, default=100)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    report = collect(args.url, args.samples, args.interval, args.max_series, args.max_paths,
                     args.gateway_url)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if report["status"] != "passed" else 0


if __name__ == "__main__":
    raise SystemExit(main())
