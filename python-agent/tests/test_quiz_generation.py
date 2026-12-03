import pytest
import asyncio
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock
from fastapi import HTTPException

from app.api.knowledge import _quiz_json
from app.api import knowledge


def test_quiz_json_accepts_evidence_grounded_question():
    questions = _quiz_json(
        """```json
        [{"id":1,"type":"choice","prompt":"哪项有证据支持？",
          "options":["链式法则计算梯度","梯度与导数无关"],"answer":"0",
          "key_points":["链式法则"],"evidence":"通过链式法则计算梯度",
          "source":{"page":2}}]
        ```"""
    )
    assert questions[0]["answer"] == "0"
    assert questions[0]["source"]["page"] == 2


def test_quiz_json_rejects_choice_without_options():
    with pytest.raises(ValueError):
        _quiz_json(
            '[{"id":1,"type":"choice","prompt":"这是无效题目",'
            '"options":[],"answer":"0","key_points":["要点"],'
            '"evidence":"证据内容","source":{}}]'
        )


@pytest.mark.parametrize("failure,code", [
    (TimeoutError("private provider"), "timeout"),
    (RuntimeError("private credential"), "service_unavailable"),
    ("not JSON private model content", "invalid_json"),
    ('[{"type":"invalid"}]', "invalid_questions"),
])
def test_quiz_failures_return_sanitized_categories(monkeypatch, failure, code):
    monkeypatch.setattr(knowledge, "settings", SimpleNamespace(demo_mode=False))
    monkeypatch.setattr(knowledge, "require_cloud_processing", lambda user: None)
    model = AsyncMock()
    if isinstance(failure, Exception):
        model.ainvoke.side_effect = failure
    else:
        model.ainvoke.return_value = SimpleNamespace(content=failure)
    monkeypatch.setattr(knowledge, "llm", model)
    with pytest.raises(HTTPException) as result:
        asyncio.run(knowledge.generate_quiz(knowledge.QuizGenerationRequest(user_id="qa", topic="导数", chunks=[{"content":"证据"}])))
    assert result.value.status_code == 503
    assert result.value.detail == {"code": code}
    assert "private" not in json.dumps(result.value.detail)


def test_quiz_json_rejects_answer_outside_options():
    with pytest.raises(ValueError):
        _quiz_json('[{"id":1,"type":"choice","prompt":"请选择正确选项",'
                   '"options":["甲","乙"],"answer":"9","key_points":["要点"],'
                   '"evidence":"证据","source":{}}]')
