import pytest

from app.agents import nodes


@pytest.mark.parametrize(
    ("intent", "expected"),
    [
        ("qa", ["knowledge"]),
        ("review", ["memory"]),
        ("suggest", ["weak_points", "suggestion"]),
        ("general", ["general"]),
    ],
)
def test_graph_routes_existing_nodes_and_preserves_input(monkeypatch, intent, expected):
    calls = []
    monkeypatch.setattr(nodes, "intent_classification_node", lambda state: {"intent": intent, "confidence": 0.9})

    def result(name, **values):
        def run(state):
            calls.append(name)
            return values
        return run

    monkeypatch.setattr(nodes, "knowledge_retrieval_node", result("knowledge", retrieved_chunks=[]))
    monkeypatch.setattr(nodes, "memory_retrieval_node", result("memory", memory_context="history"))
    monkeypatch.setattr(nodes, "weak_point_retrieval_node", result("weak_points", memory_context="weak"))
    monkeypatch.setattr(nodes, "suggestion_generation_node", result("suggestion", memory_context="suggestion"))
    monkeypatch.setattr(nodes, "_memory_context", lambda *args, **kwargs: calls.append("general") or "context")
    monkeypatch.setattr(nodes.agent_trace_store, "record", lambda *args, **kwargs: None)
    state = {"user_id": "u", "session_id": "s", "message": "question", "memory_input": {"delivery_id": "d"}}
    result_state = nodes.run_pre_llm_nodes(state)
    assert calls == expected
    assert result_state["intent"] == intent
    assert result_state["memory_input"] == {"delivery_id": "d"}
