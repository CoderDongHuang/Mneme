import importlib.util
import asyncio
import json
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest


SCRIPT = Path(__file__).parents[1] / "scripts" / "evaluate_rag.py"
SPEC = importlib.util.spec_from_file_location("evaluate_rag", SCRIPT)
assert SPEC and SPEC.loader
evaluate_rag = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(evaluate_rag)


def test_quality_gate_reports_all_failed_thresholds():
    failures = evaluate_rag.apply_thresholds(
        {"recall@5": 0.8, "p95_latency_ms": 300},
        {"recall@5": {"min": 0.9}, "p95_latency_ms": {"max": 250}},
    )
    assert failures == [
        "recall@5=0.8 is below 0.9",
        "p95_latency_ms=300.0 exceeds 250",
    ]


def test_quality_gate_rejects_missing_metrics():
    assert evaluate_rag.apply_thresholds({}, {"mrr": {"min": 0.8}}) == [
        "missing metric: mrr"
    ]


def test_quality_gate_rejects_nonfinite_and_nonnumeric_metrics():
    for value in (float("nan"), float("inf"), True, None, "1.0"):
        assert evaluate_rag.apply_thresholds({"mrr": value}, {"mrr": {"min": 0.8}}) == [
            "invalid numeric metric: mrr"]


def test_real_llm_gate_requires_completed_evaluation():
    assert evaluate_rag.apply_real_llm_thresholds(
        {"real_llm_evaluation": {"status": "disabled"}},
        {"faithfulness": {"min": 0.7}},
    ) == ["real_llm_evaluation was not completed"]


def test_real_llm_gate_applies_nested_thresholds():
    failures = evaluate_rag.apply_real_llm_thresholds(
        {
            "real_llm_evaluation": {
                "status": "completed",
                "faithfulness": 0.6,
                "answer_relevance": 0.9,
            }
        },
        {"faithfulness": {"min": 0.7}, "answer_relevance": {"min": 0.7}},
    )
    assert failures == ["real_llm_evaluation.faithfulness=0.6 is below 0.7"]


def test_judge_client_uses_separate_dashscope_model_and_existing_key(monkeypatch):
    created = {}

    class FakeChatOpenAI:
        def __init__(self, **kwargs):
            created.update(kwargs)

    monkeypatch.setattr(evaluate_rag, "settings", SimpleNamespace(
        deepseek_api_key="deepseek-test-key",
        deepseek_model="deepseek-chat",
        fallback_model="qwen-plus",
        judge_api_key="",
        dashscope_api_key="dashscope-test-key",
        judge_base_url="https://dashscope.aliyuncs.com/compatible-mode/v1",
        judge_model="qwen-plus",
    ))
    monkeypatch.setitem(sys.modules, "langchain_openai", SimpleNamespace(ChatOpenAI=FakeChatOpenAI))

    client = evaluate_rag._build_judge_llm()

    assert isinstance(client, FakeChatOpenAI)
    assert created["api_key"] == "dashscope-test-key"
    assert created["model"] == "qwen-plus"
    assert created["temperature"] == 0
    assert evaluate_rag._evaluation_model_profiles() == {
        "generator": {"provider": "deepseek", "model": "deepseek-chat"},
        "judge": {
            "provider": "dashscope",
            "model": "qwen-plus",
            "key_source": "DASHSCOPE_API_KEY",
        },
    }


def test_judge_client_rejects_same_model_family(monkeypatch):
    monkeypatch.setattr(evaluate_rag, "settings", SimpleNamespace(
        deepseek_api_key="deepseek-test-key",
        deepseek_model="deepseek-chat",
        fallback_model="qwen-plus",
        judge_api_key="judge-test-key",
        dashscope_api_key="dashscope-test-key",
        judge_base_url="https://api.deepseek.com/v1",
        judge_model="deepseek-chat",
    ))

    with pytest.raises(RuntimeError, match="JUDGE_BASE_URL"):
        evaluate_rag._build_judge_llm()


def test_judge_client_rejects_untrusted_endpoint(monkeypatch):
    monkeypatch.setattr(evaluate_rag, "settings", SimpleNamespace(
        deepseek_api_key="deepseek-test-key",
        deepseek_model="deepseek-chat",
        fallback_model="qwen-plus",
        judge_api_key="judge-test-key",
        dashscope_api_key="dashscope-test-key",
        judge_base_url="https://dashscope.aliyuncs.com.attacker.invalid/v1",
        judge_model="qwen-plus",
    ))

    with pytest.raises(RuntimeError, match="DashScope 官方兼容接口"):
        evaluate_rag._build_judge_llm()


def test_real_llm_scoring_limits_both_model_responses(monkeypatch):
    generation_calls, judge_calls = [], []

    class Generator:
        def invoke(self, messages, **kwargs):
            generation_calls.append((messages, kwargs))
            return SimpleNamespace(content="根据证据，答案是 A [1]。")

    class Judge:
        def invoke(self, messages, **kwargs):
            judge_calls.append((messages, kwargs))
            return SimpleNamespace(content='{"faithfulness":0.9,"answer_relevance":0.8,"reason":"grounded"}')

        async def ainvoke(self, messages, **kwargs):
            judge_calls.append((messages, kwargs))
            return SimpleNamespace(content='{"checks":[{"id":0,"supported":true,"quotes":[{"citation":1,"text":"答案是 A"}]}]}')

    report = asyncio.run(evaluate_rag._real_llm_scores(
        "答案是什么？",
        [{"content": "证据说明答案是 A。", "metadata": {}}],
        generator_llm=Generator(),
        judge_client=Judge(),
    ))

    assert report["faithfulness"] == 0.9
    assert report["answer_relevance"] == 0.8
    assert [call[1]["max_tokens"] for call in generation_calls] == [400]
    assert [call[1]["max_tokens"] for call in judge_calls] == [1800, 200]
    assert "任务规则" in generation_calls[0][0][0][1]


@pytest.mark.parametrize("value", [float("nan"), float("inf"), True, None, "1.0", -0.1, 1.1])
def test_real_judge_rejects_invalid_scores(monkeypatch, value):
    responses = iter([SimpleNamespace(content="答案[1]。"), SimpleNamespace(content=json.dumps(
        {"faithfulness": value, "answer_relevance": 1}))])
    class Generator:
        def invoke(self, *args, **kwargs):
            return next(responses)

    class Judge:
        def invoke(self, *args, **kwargs):
            return next(responses)
        async def ainvoke(self, *args, **kwargs):
            return SimpleNamespace(content="{}")

    monkeypatch.setattr(evaluate_rag, "verify_evidence_answer", AsyncMock(return_value="答案[1]。"))
    with pytest.raises(ValueError, match="Invalid judge score"):
        asyncio.run(evaluate_rag._real_llm_scores(
            "答案？", [{"content": "答案是 A。"}], generator_llm=Generator(), judge_client=Judge()
        ))


def test_evaluation_shares_one_loop_across_samples(monkeypatch, tmp_path):
    loops = []

    async def verify(state, answer, invoke=None):
        loops.append(asyncio.get_running_loop())
        assert invoke is not None
        return answer

    fixture = tmp_path / "synthetic.txt"
    fixture.write_text("答案是 A。", encoding="utf-8")
    dataset = tmp_path / "cases.json"
    dataset.write_text(json.dumps([{"question": "答案？", "fixture": str(fixture),
                                   "expected_source": "synthetic.txt", "expected_terms": ["A"]}] * 3), encoding="utf-8")
    monkeypatch.setattr(evaluate_rag, "ingest_document", lambda *args, **kwargs: None)
    monkeypatch.setattr(evaluate_rag.vector_store, "delete_collection", lambda *args: None)
    monkeypatch.setattr(evaluate_rag, "retrieve", lambda *args: [
        {"content": "答案是 A。", "metadata": {"source": "synthetic.txt"}}])
    generation_responses = iter([SimpleNamespace(content="答案是 A[1]。") for _ in range(3)])
    judge_responses = iter([SimpleNamespace(content='{"faithfulness":1,"answer_relevance":1}') for _ in range(3)])
    class Generator:
        def invoke(self, *args, **kwargs):
            return next(generation_responses)
        def invoke_primary(self, *args, **kwargs):
            return next(generation_responses)
        def _get_primary(self):
            return self
        @property
        def configured(self):
            return True
        @property
        def status(self):
            return {"configured": True, "primary": "deepseek-chat", "fallback": None}
    class Judge:
        def invoke(self, *args, **kwargs):
            return next(judge_responses)
        async def ainvoke(self, *args, **kwargs):
            return SimpleNamespace(content='{"checks":[{"id":0,"supported":true,"quotes":[{"citation":1,"text":"答案是 A"}]}]}')
    monkeypatch.setattr(evaluate_rag, "_get_judge_llm", Judge)
    monkeypatch.setattr(evaluate_rag, "_evaluation_model_profiles", lambda: {
        "generator": {"provider": "deepseek", "model": "deepseek-chat"},
        "judge": {"provider": "dashscope", "model": "qwen-plus", "base_url": "https://dashscope.aliyuncs.com/compatible-mode/v1", "key_source": "DASHSCOPE_API_KEY"},
    })
    monkeypatch.setattr(evaluate_rag, "llm", Generator())
    monkeypatch.setattr(evaluate_rag, "verify_evidence_answer", verify)
    report = evaluate_rag.evaluate(dataset, 5, False, llm_sample_size=3,
                                 input_cost_per_million=0.3, output_cost_per_million=0.6,
                                 max_estimated_cost=0.08)
    assert report["real_llm_evaluation"]["samples"] == 3
    assert len(loops) == 3 and all(loop is loops[0] for loop in loops)


def test_real_model_sampling_includes_unanswerable_cases_at_end():
    cases = [{"answerable": True}] * 10 + [{"answerable": False}] * 2
    selected = evaluate_rag.select_model_sample_indices(cases, 8)
    assert len(selected) == 8 and {10, 11} <= selected
    assert evaluate_rag.select_model_sample_indices(cases, 0) == set()


def test_real_evaluation_ingests_fresh_scope_then_deletes_it(tmp_path):
    from app.knowledge.generations import generation_store
    fixture = tmp_path / "generation-evaluation.txt"
    fixture.write_text("Generation evaluation evidence: marker EVAL-FRESH-742.", encoding="utf-8")
    dataset = tmp_path / "cases.json"
    dataset.write_text(json.dumps([{
        "question": "EVAL-FRESH-742", "fixture": str(fixture),
        "expected_source": fixture.name, "expected_terms": ["EVAL-FRESH-742"],
    }]), encoding="utf-8")
    before = set(generation_store.snapshot("rag_evaluation").get("libraries", {}))
    report = evaluate_rag.evaluate(dataset, 5, False)
    assert report["recall@5"] == 1
    assert report["no_answer_evidence_absence"] is None
    assert report["real_llm_evaluation"]["faithfulness"] is None
    assert report["real_llm_evaluation"]["answer_abstention_accuracy"] is None
    libraries = generation_store.snapshot("rag_evaluation")["libraries"]
    created = set(libraries) - before
    assert len(created) == 1
    kb = created.pop()
    assert libraries[kb]["deleted"] is True
    assert evaluate_rag.retrieve("rag_evaluation", kb, "EVAL-FRESH-742", 5) == []


def test_answer_points_are_scored_semantically_and_keep_reasons(monkeypatch):
    generator_calls, judge_calls = [], []
    generation_responses = iter([SimpleNamespace(content="甲方案于五月开放。")])
    judge_responses = iter([SimpleNamespace(content=json.dumps({
        "faithfulness": 1, "answer_relevance": 1, "answer_points": [
            {"index": 0, "matched": True, "reason": "回答用五月表述了证据中的开放月份"},
            {"index": 1, "matched": False, "reason": "遗漏另一份资料中的冲突日期"}]}))])
    class Generator:
        def invoke(self, messages, **kwargs):
            generator_calls.append(messages)
            return next(generation_responses)
    class Judge:
        def invoke(self, messages, **kwargs):
            judge_calls.append(messages)
            return next(judge_responses)
        async def ainvoke(self, *args, **kwargs):
            return SimpleNamespace(content="{}")
    monkeypatch.setattr(evaluate_rag, "verify_evidence_answer", AsyncMock(return_value="甲方案于五月开放。"))
    report = asyncio.run(evaluate_rag._real_llm_scores(
        "开放时间？", [], True, ["5月开放", "指出日期冲突"], Generator(), Judge()
    ))
    assert report["answer_point_coverage"] == 0.5
    assert report["answer_points"][1]["reason"]
    assert "5月开放" in judge_calls[0][1][1]
    assert len(generator_calls) == 1


def test_missing_or_duplicate_point_judgments_fail_closed(monkeypatch):
    generator_responses = iter([SimpleNamespace(content="答案")])
    judge_responses = iter([SimpleNamespace(content=json.dumps({
        "faithfulness": 1, "answer_relevance": 1, "answer_points": []}))])
    class Generator:
        def invoke(self, *args, **kwargs):
            return next(generator_responses)
    class Judge:
        def invoke(self, *args, **kwargs):
            return next(judge_responses)
        async def ainvoke(self, *args, **kwargs):
            return SimpleNamespace(content="{}")
    monkeypatch.setattr(evaluate_rag, "verify_evidence_answer", AsyncMock(return_value="答案"))
    with pytest.raises(ValueError, match="answer point"):
        asyncio.run(evaluate_rag._real_llm_scores(
            "问题", [], True, ["必须覆盖的要点"], Generator(), Judge()
        ))


def test_public_corpus_manifest_binds_report_to_source_and_labels():
    manifest = evaluate_rag.validate_dataset_manifest(
        Path(__file__).parents[1] / "evaluation/rfc9110_http_status_manifest.json",
        Path(__file__).parents[1] / "evaluation/rfc9110_http_status_cases.json",
    )
    assert manifest["source"]["rfc"] == "RFC 9110"
    assert manifest["labeling"]["review_status"] == "independent-human-review-pending"


def test_public_corpus_manifest_rejects_dataset_or_source_tampering(tmp_path):
    dataset = tmp_path / "cases.json"
    dataset.write_text("[]", encoding="utf-8")
    manifest = {
        "dataset_file": dataset.name, "dataset_sha256": "invalid",
        "source": {"url": "https://example.org", "excerpt_file": "source.txt", "excerpt_sha256": "invalid"},
        "labeling": {"case_count": 0},
    }
    manifest_path = tmp_path / "manifest.json"
    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
    with pytest.raises(ValueError, match="摘要与 manifest"):
        evaluate_rag.validate_dataset_manifest(manifest_path, dataset)
