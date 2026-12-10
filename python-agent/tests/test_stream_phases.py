import asyncio
import json
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from langchain_core.messages import AIMessageChunk

from app.models.chat import ChatRequest


def unpack(frame):
    lines = frame.splitlines()
    return lines[0][7:], json.loads(lines[1][6:])


@pytest.mark.parametrize("intent", ["qa", "general"])
def test_phases_follow_actual_operations_and_qa_never_emits_unverified_text(monkeypatch, intent):
    import app.api.chat_stream as module

    async def run():
        operations = []
        monkeypatch.setattr(module, "prepare_conversation", lambda _: {
            "intent": intent, "retrieved_chunks": [{"content": "evidence", "metadata": {"source": "doc"}}],
        })
        monkeypatch.setattr(module, "build_llm_prompt", lambda _: "prompt")
        complete = Mock(return_value={"user_id": "qa", "session_id": "qa", "delivery_id": "turn",
                                      "reference_time": "2026-12-10T00:00:00Z", "history": [], "answer": "verified"})
        monkeypatch.setattr(module, "completion_input", complete)

        async def model(*_):
            operations.append("model")
            yield AIMessageChunk(content="unverified ")
            yield AIMessageChunk(content="draft")

        async def verify(state, draft):
            assert draft == "unverified draft"
            operations.append("verify")
            return "verified"

        monkeypatch.setattr(module, "llm", SimpleNamespace(astream=model))
        monkeypatch.setattr(module, "verify_evidence_answer", verify)
        response = await module.chat_stream(ChatRequest(user_id="qa", session_id="qa", message="hello"))
        stream = response.body_iterator
        assert unpack(await anext(stream))[0] == "meta"
        assert unpack(await anext(stream)) == ("phase", {"stage": "generating"})
        assert operations == []
        events = []
        if intent == "qa":
            assert unpack(await anext(stream)) == ("phase", {"stage": "verifying"})
            assert operations == ["model"]
        async for event in stream:
            events.append(unpack(event))
        tokens = "".join(data["content"] for event, data in events if event == "token")
        assert tokens == ("verified" if intent == "qa" else "unverified draft")
        assert operations == (["model", "verify"] if intent == "qa" else ["model"])
        assert [event for event, _ in events][-2:] == ["completion", "done"]
        complete.assert_called_once()

    asyncio.run(run())


def test_cancellation_during_verification_closes_without_answer_or_completion(monkeypatch):
    import app.api.chat_stream as module

    async def run():
        monkeypatch.setattr(module, "prepare_conversation", lambda _: {
            "intent": "qa", "retrieved_chunks": [{"content": "evidence", "metadata": {"source": "doc"}}],
        })
        monkeypatch.setattr(module, "build_llm_prompt", lambda _: "prompt")
        complete = Mock()
        monkeypatch.setattr(module, "completion_input", complete)
        started, closed = asyncio.Event(), asyncio.Event()

        async def model(*_):
            yield AIMessageChunk(content="private draft")

        async def verify(*_):
            started.set()
            try:
                await asyncio.Event().wait()
            finally:
                closed.set()

        monkeypatch.setattr(module, "llm", SimpleNamespace(astream=model))
        monkeypatch.setattr(module, "verify_evidence_answer", verify)
        response = await module.chat_stream(ChatRequest(user_id="qa", session_id="qa", message="hello"))
        stream = response.body_iterator
        assert unpack(await anext(stream))[0] == "meta"
        assert unpack(await anext(stream))[1] == {"stage": "generating"}
        assert unpack(await anext(stream))[1] == {"stage": "verifying"}
        task = asyncio.create_task(anext(stream))
        await started.wait()
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert closed.is_set()
        complete.assert_not_called()

    asyncio.run(run())
