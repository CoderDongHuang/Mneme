import importlib.util
from pathlib import Path


ROOT = Path(__file__).parents[1]


def _load(name: str, relative: str):
    path = Path(__file__).parents[1] / "scripts" / relative
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(module)
    return module


def test_target_domain_manifest_is_versioned_and_meets_sample_floor():
    module = _load("validate_evaluation_dataset", "validate_evaluation_dataset.py")
    report = module.validate(ROOT / "evaluation" / "target_domain_manifest.json")
    assert report["status"] == "passed"
    assert report["version"] == "2026.09.20-v1"
    assert report["counts"] == {"rag": 12, "quiz": 6, "document_ai": 3, "embedding": 4}


def test_quality_report_comparison_keeps_failed_examples():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    report = module.compare(
        {"dataset": {"version": "old"}, "recall@5": 1.0, "mrr": 1.0},
        {"dataset": {"version": "new"}, "recall@5": 0.98, "mrr": 0.8, "failed_examples": [{"id": "case-2"}]},
        max_regression=0.05,
    )
    assert report["status"] == "failed"
    assert report["candidate_version"] == "new"
    assert report["failed_examples"] == [{"id": "case-2"}]
    assert any("mrr regressed" in failure for failure in report["failures"])


def test_report_comparison_rejects_changed_schema_and_empty_evidence():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    assert module.compare({"schema_version": 2, "mrr": 1}, {"schema_version": 3, "mrr": 1})["status"] == "failed"
    assert module.compare({}, {})["status"] == "failed"
    assert module.compare({"mrr": 1, "recall@5": 1}, {"mrr": 1})["status"] == "failed"


def test_report_comparison_rejects_changed_retrieval_configuration():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {"mrr": 1, "configuration": {"retrieval": {"reranker_min_score": 0.0}}}
    candidate = {"mrr": 1, "configuration": {"retrieval": {"reranker_min_score": 0.25}}}
    result = module.compare(baseline, candidate)
    assert result["status"] == "failed"
    assert "configuration.retrieval changed; reports are not comparable" in result["failures"]
    assert module.compare(candidate, candidate)["status"] == "passed"


def test_offline_baseline_compares_only_retrieval_with_real_candidate():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {"mrr": 1, "configuration": {"top_k": 5}}
    candidate = {
        "mrr": 1,
        "configuration": {"top_k": 5, "chat_models": {"primary": "real-model"}},
        "real_llm_evaluation": {"status": "completed", "faithfulness": 0.9},
    }
    result = module.compare(baseline, candidate)
    assert result["status"] == "passed"
    assert result["comparison_scope"] == "retrieval_only"
    assert "real_llm_evaluation.faithfulness" not in result["metrics"]


def test_disabled_model_metrics_are_not_compared_as_zero_scores():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {
        "mrr": 1,
        "no_answer_evidence_absence": None,
        "real_llm_evaluation": {"status": "disabled", "faithfulness": None},
    }
    candidate = {
        "mrr": 1,
        "no_answer_evidence_absence": None,
        "real_llm_evaluation": {"status": "disabled", "faithfulness": 0},
    }

    result = module.compare(baseline, candidate)

    assert result["status"] == "passed"
    assert "no_answer_evidence_absence" not in result["metrics"]
    assert "real_llm_evaluation.faithfulness" not in result["metrics"]


def test_real_model_reports_reject_changed_judge_configuration():
    from copy import deepcopy
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {
        "mrr": 1,
        "real_llm_evaluation": {
            "status": "completed",
            "models": {
                "generator": {"provider": "deepseek", "model": "deepseek-chat"},
                "judge": {"provider": "dashscope", "model": "qwen-plus"},
            },
        },
    }
    candidate = deepcopy(baseline)
    candidate["real_llm_evaluation"]["models"]["judge"]["model"] = "qwen-max"

    result = module.compare(baseline, candidate)

    assert result["status"] == "failed"
    assert any("real_llm_evaluation.models changed" in failure for failure in result["failures"])


def test_model_baseline_cannot_silently_drop_real_evaluation():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {"mrr": 1, "real_llm_evaluation": {"status": "completed"}}
    result = module.compare(baseline, {"mrr": 1})
    assert result["status"] == "failed"
    assert result["comparison_scope"] == "retrieval_and_model"
    assert any("missing the baseline's real model" in failure for failure in result["failures"])


def test_report_comparison_rejects_scoring_and_focus_changes():
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    baseline = {"mrr": 1, "configuration": {"no_answer_scoring_version": 2, "focus_gate_enabled": True}}
    for configuration in (
        {"no_answer_scoring_version": 1, "focus_gate_enabled": True},
        {"no_answer_scoring_version": 2, "focus_gate_enabled": False},
    ):
        result = module.compare(baseline, {"mrr": 1, "configuration": configuration})
        assert result["status"] == "failed"
        assert any("reports are not comparable" in failure for failure in result["failures"])


def test_repeated_reports_require_distinct_runs_matching_source_and_passing_gates():
    from copy import deepcopy
    module = _load("compare_quality_reports", "compare_quality_reports.py")
    base = {"mrr": 1, "dataset": {"manifest_sha256": "source-v1"},
            "configuration": {"corpus": {"doc": "bytes"}, "implementation": {"retrieval": "v1"}},
            "evaluation_run": {"run_id": "one", "evaluator_sha256": "v1"},
            "quality_gate": {"status": "passed", "failures": []}}
    candidate = deepcopy(base)
    assert module.compare(base, candidate)["status"] == "failed"
    candidate["evaluation_run"]["run_id"] = "two"
    assert module.compare(base, candidate)["status"] == "passed"
    candidate["dataset"]["manifest_sha256"] = "source-v2"
    assert module.compare(base, candidate)["status"] == "failed"
    candidate = deepcopy(base)
    candidate["evaluation_run"]["run_id"] = "three"
    candidate["quality_gate"]["status"] = "failed"
    assert module.compare(base, candidate)["status"] == "failed"
