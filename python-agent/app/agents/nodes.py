import json
import re

from langchain_core.messages import HumanMessage, SystemMessage
from langgraph.graph import END, START, StateGraph

from app.agents.prompts import (
    GENERAL_PROMPT,
    INTENT_CLASSIFICATION_PROMPT,
    QA_PROMPT,
    REVIEW_PROMPT,
    SUGGEST_PROMPT,
)
from app.agents.trace_store import agent_trace_store
from app.core.config import settings
from app.core.logging import setup_logger, memory_log_fields
from app.knowledge.vector_store import vector_store
from app.knowledge.citations import build_evidence_context
from app.memory.long_term_memory import long_term_memory
from app.memory.reflection import run_reflection
from app.memory.short_term_memory import short_term_memory
from app.utils.llm import llm
from app.tools.registry import tool_registry


logger = setup_logger("nodes")
VALID_INTENTS = {"qa", "review", "suggest", "general"}


def _extract_json(content: str) -> dict:
    text = str(content).strip()
    fenced = re.search(r"\{.*\}", text, flags=re.DOTALL)
    if fenced:
        text = fenced.group(0)
    return json.loads(text)


def _memory_context(user_id: str, session_id: str, include_history: bool = True) -> str:
    preferences = long_term_memory.get_preferences(user_id)
    weak_points = long_term_memory.get_weak_points(user_id)
    progress = long_term_memory.get_progress(user_id)
    sections = []
    if preferences:
        sections.append(
            "偏好：" + "；".join(item.get("content", "") for item in preferences[:8])
        )
    if weak_points:
        sections.append(
            "薄弱点："
            + "；".join(
                item.get("topic") or item.get("content", "") for item in weak_points[:8]
            )
        )
    if progress:
        sections.append(
            "进度：" + (progress.get("topic") or progress.get("content", ""))
        )
    if include_history:
        history = short_term_memory.get_history(session_id, user_id=user_id)[-6:]
        if history:
            sections.append(
                "近期对话：\n"
                + "\n".join(f"{message.role}: {message.content}" for message in history)
            )
    return "\n".join(sections) or "暂无明确记录"


def intent_classification_node(state: dict) -> dict:
    message = state.get("message", "").strip()
    if state.get("knowledge_base_ids"):
        return {"intent": "qa", "confidence": 1.0}
    # Source requests must reach retrieval even when a project name contains
    # words such as “计划” or “建议”. Those nouns alone are not learning intent.
    if any(word in message for word in ("引用", "资料", "文档", "上传", "原文", "识别码")):
        return {"intent": "qa", "confidence": 0.95}
    if any(
        word in message for word in ("给我建议", "有什么建议", "学习建议", "学习计划", "复习计划", "制定计划", "怎么学", "下一步", "如何复习")
    ):
        return {"intent": "suggest", "confidence": 0.9}
    if any(
        word in message for word in ("上次", "之前", "回顾", "复习一下", "我的偏好")
    ):
        return {"intent": "review", "confidence": 0.9}
    if message.lower() in {"你好", "您好", "hi", "hello", "谢谢", "再见"}:
        return {"intent": "general", "confidence": 0.95}
    prompt = INTENT_CLASSIFICATION_PROMPT.format(question=state.get("message", ""))
    try:
        last_error: Exception | None = None
        intent_data = None
        for attempt in range(2):
            try:
                response = llm.invoke(
                    [
                        SystemMessage(content="你是意图分类器，只输出合法 JSON。"),
                        HumanMessage(content=prompt),
                    ]
                )
                intent_data = _extract_json(response.content)
                break
            except (json.JSONDecodeError, TypeError, ValueError) as error:
                last_error = error
                prompt += "\n上一次输出无法解析。请严格输出包含 intent 和 confidence 的 JSON 对象。"
        if intent_data is None:
            raise last_error or json.JSONDecodeError("invalid intent", "", 0)
    except json.JSONDecodeError:
        return {"intent": "general", "confidence": 0.0}
    except Exception as error:
        logger.warning("error_type=%s %s", type(error).__name__, memory_log_fields(
            "intent", "fallback", user_id=state.get("user_id", ""),
            source_session_id=state.get("session_id", "")))
        message = state.get("message", "")
        if any(word in message for word in ("给我建议", "学习建议", "学习计划", "复习计划", "制定计划", "怎么学", "下一步")):
            return {"intent": "suggest", "confidence": 0.55}
        if any(word in message for word in ("上次", "之前", "回顾", "复习")):
            return {"intent": "review", "confidence": 0.55}
        if state.get("knowledge_base_ids") or len(message) > 8:
            return {"intent": "qa", "confidence": 0.5}
        return {"intent": "general", "confidence": 0.4}

    intent = intent_data.get("intent", "general")
    if intent not in VALID_INTENTS:
        intent = "general"
    if state.get("knowledge_base_ids") and intent == "general":
        intent = "qa"
    confidence = intent_data.get("confidence", 0.5)
    try:
        confidence = max(0.0, min(float(confidence), 1.0))
    except (TypeError, ValueError):
        confidence = 0.5
    return {"intent": intent, "confidence": confidence}


def knowledge_retrieval_node(state: dict) -> dict:
    kb_ids = list(dict.fromkeys(state.get("knowledge_base_ids") or []))
    if not kb_ids:
        kb_ids = [
            str((collection.metadata or {}).get("kb_id", ""))
            for collection in vector_store.list_user_collections(state["user_id"])
        ]
        kb_ids = [kb_id for kb_id in kb_ids if kb_id]

    chunks = []
    for kb_id in kb_ids:
        chunks.extend(
            tool_registry.execute(
                "knowledge.retrieve",
                {
                    "user_id": state["user_id"],
                    "kb_id": kb_id,
                    "query": state["message"],
                    "top_k": settings.retriever_top_k,
                    **({"document_ids": state["document_ids"]} if state.get("document_ids") is not None else {}),
                },
                trace_user_id=state["user_id"],
                trace_session_id=state["session_id"],
                principal_scopes={"knowledge.read"},
            )
        )
    chunks.sort(key=lambda item: item.get("score", 0.0), reverse=True)
    chunks = chunks[: settings.retriever_top_k]

    context, evidence_chunks = build_evidence_context(chunks, max(2000, settings.retriever_context_max_chars))
    return {
        "context": context,
        "retrieved_chunks": evidence_chunks,
        "knowledge_base_ids": kb_ids,
        "memory_context": _memory_context(state["user_id"], state["session_id"], False),
    }


def memory_retrieval_node(state: dict) -> dict:
    return {"memory_context": _memory_context(state["user_id"], state["session_id"])}


def weak_point_retrieval_node(state: dict) -> dict:
    return {"memory_context": _memory_context(state["user_id"], state["session_id"])}


def suggestion_generation_node(state: dict) -> dict:
    try:
        reflection = run_reflection(state["user_id"])
    except Exception as error:
        logger.warning("error_type=%s %s", type(error).__name__, memory_log_fields(
            "suggestion_reflection", "fallback", user_id=state.get("user_id", ""),
            source_session_id=state.get("session_id", "")))
        reflection = {}
    if reflection:
        extra = json.dumps(reflection, ensure_ascii=False)
        current = state.get("memory_context", "")
        return {"memory_context": f"{current}\n反思结果：{extra}"}
    return {}


def build_llm_prompt(state: dict) -> str:
    memory_context = state.get("memory_context") or "暂无明确记录"
    if state.get("conversation_history") is not None:
        recent = state["conversation_history"][-6:]
        memory_context += "\n近期对话：\n" + "\n".join(f"{message.role}: {message.content}" for message in recent)
    values = {
        "question": state["message"],
        "context": state.get("context", "本次未检索到匹配片段"),
        "memory_context": memory_context,
    }
    intent = state.get("intent", "general")
    template = {
        "qa": QA_PROMPT,
        "review": REVIEW_PROMPT,
        "suggest": SUGGEST_PROMPT,
        "general": GENERAL_PROMPT,
    }.get(intent, GENERAL_PROMPT)
    return template.format(**values)


def _classify(state: dict) -> dict:
    with agent_trace_store.span(
        state["user_id"], state["session_id"], "intent_classification",
        {"has_kb": bool(state.get("knowledge_base_ids"))},
    ):
        state.update(intent_classification_node(state))
    return state


def _retrieve_knowledge(state: dict) -> dict:
    user_id, session_id = state["user_id"], state["session_id"]
    with agent_trace_store.span(
        user_id, session_id, "knowledge_retrieval",
        {"kb_count": len(state.get("knowledge_base_ids") or [])},
    ):
        state.update(knowledge_retrieval_node(state))
    agent_trace_store.record(user_id, session_id, "knowledge_retrieval.result", "ok", {
        "chunk_count": len(state.get("retrieved_chunks", [])),
        "kb_ids": state.get("knowledge_base_ids", []),
    })
    return state


def _retrieve_memory(state: dict) -> dict:
    with agent_trace_store.span(state["user_id"], state["session_id"], "memory_retrieval"):
        state.update(memory_retrieval_node(state))
    return state


def _retrieve_weak_points(state: dict) -> dict:
    with agent_trace_store.span(state["user_id"], state["session_id"], "weak_point_retrieval"):
        state.update(weak_point_retrieval_node(state))
    return state


def _generate_suggestion(state: dict) -> dict:
    with agent_trace_store.span(state["user_id"], state["session_id"], "suggestion_generation"):
        state.update(suggestion_generation_node(state))
    return state


def _general_context(state: dict) -> dict:
    with agent_trace_store.span(state["user_id"], state["session_id"], "memory_context"):
        state["memory_context"] = _memory_context(
            state["user_id"], state["session_id"], include_history=state.get("conversation_history") is None
        )
    return state


def _record_completion(state: dict) -> dict:
    agent_trace_store.record(
        state["user_id"], state["session_id"], "pre_llm.complete", "ok",
        {"intent": state.get("intent"), "confidence": state.get("confidence")},
    )
    return state


def _route_intent(state: dict) -> str:
    return state["intent"] if state["intent"] in {"qa", "review", "suggest"} else "general"


def _build_pre_llm_graph():
    graph = StateGraph(dict)
    graph.add_node("classify", _classify)
    graph.add_node("knowledge", _retrieve_knowledge)
    graph.add_node("memory", _retrieve_memory)
    graph.add_node("weak_points", _retrieve_weak_points)
    graph.add_node("suggestion", _generate_suggestion)
    graph.add_node("general", _general_context)
    graph.add_node("complete", _record_completion)
    graph.add_edge(START, "classify")
    graph.add_conditional_edges("classify", _route_intent, {
        "qa": "knowledge", "review": "memory", "suggest": "weak_points", "general": "general",
    })
    graph.add_edge("weak_points", "suggestion")
    for node in ("knowledge", "memory", "suggestion", "general"):
        graph.add_edge(node, "complete")
    graph.add_edge("complete", END)
    return graph.compile()


_pre_llm_graph = _build_pre_llm_graph()


def run_pre_llm_nodes(state: dict) -> dict:
    return _pre_llm_graph.invoke(state)
