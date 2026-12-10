import math
import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv


PYTHON_AGENT_DIR = Path(__file__).resolve().parents[2]
PROJECT_DIR = PYTHON_AGENT_DIR.parent
load_dotenv(PROJECT_DIR / ".env")


def _bool(name: str, default: bool) -> bool:
    value = os.getenv(name)
    if value is None:
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


def _positive_float(name: str, default: float) -> float:
    value = float(os.getenv(name, str(default)))
    if not math.isfinite(value) or value <= 0:
        raise ValueError(f"{name} must be finite and positive")
    return value


def _positive_int(name: str, default: int) -> int:
    value = int(os.getenv(name, str(default)))
    if value <= 0:
        raise ValueError(f"{name} must be positive")
    return value


@dataclass(frozen=True)
class Settings:
    internal_rate_limit_burst: float = _positive_float("INTERNAL_RATE_LIMIT_BURST", 60)
    internal_rate_limit_per_second: float = _positive_float("INTERNAL_RATE_LIMIT_PER_SECOND", 1)
    deepseek_api_key: str = os.getenv("DEEPSEEK_API_KEY", "").strip()
    dashscope_api_key: str = os.getenv("DASHSCOPE_API_KEY", "").strip()
    deepseek_model: str = os.getenv("DEEPSEEK_MODEL", "deepseek-chat")
    fallback_model: str = os.getenv("LLM_FALLBACK_MODEL", "qwen-plus")
    judge_api_key: str = os.getenv("JUDGE_API_KEY", "").strip()
    judge_base_url: str = os.getenv(
        "JUDGE_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"
    ).strip()
    judge_model: str = os.getenv("JUDGE_MODEL", "qwen-plus").strip()
    fallback_enabled: bool = _bool("LLM_FALLBACK_ENABLED", True)
    circuit_breaker_threshold: int = int(
        os.getenv("LLM_CIRCUIT_BREAKER_THRESHOLD", "3")
    )
    circuit_recovery_seconds: int = int(os.getenv("LLM_CIRCUIT_RECOVERY_SECONDS", "60"))
    stream_timeout_seconds: int = int(os.getenv("LLM_STREAM_TIMEOUT_SECONDS", "20"))
    llm_hourly_limit: int = int(os.getenv("LLM_HOURLY_LIMIT", "0"))
    llm_daily_budget_usd: float = float(os.getenv("LLM_DAILY_BUDGET_USD", "0"))
    llm_primary_input_cost_per_million: float = float(
        os.getenv("LLM_PRIMARY_INPUT_COST_PER_MILLION", "0")
    )
    llm_primary_output_cost_per_million: float = float(
        os.getenv("LLM_PRIMARY_OUTPUT_COST_PER_MILLION", "0")
    )
    llm_fallback_input_cost_per_million: float = float(
        os.getenv("LLM_FALLBACK_INPUT_COST_PER_MILLION", "0")
    )
    llm_fallback_output_cost_per_million: float = float(
        os.getenv("LLM_FALLBACK_OUTPUT_COST_PER_MILLION", "0")
    )
    llm_default_max_output_tokens: int = max(
        1, int(os.getenv("LLM_DEFAULT_MAX_OUTPUT_TOKENS", "1024"))
    )
    embedding_model: str = os.getenv("EMBEDDING_MODEL", "text-embedding-v3")
    offline_embeddings: bool = _bool("MNEME_OFFLINE_EMBEDDINGS", False)
    demo_mode: bool = _bool("MNEME_DEMO_MODE", False)
    deterministic_test_llm: bool = _bool("MNEME_DETERMINISTIC_TEST_LLM", False)

    vector_store_mode: str = os.getenv("VECTOR_STORE_MODE", "local").lower()
    qdrant_url: str = os.getenv("QDRANT_URL", "http://localhost:6333")
    qdrant_api_key: str = os.getenv("QDRANT_API_KEY", "")
    qdrant_path: str = os.getenv("QDRANT_PATH", str(PYTHON_AGENT_DIR / "data" / "qdrant"))
    session_data_path: str = os.getenv(
        "SESSION_DATA_PATH", str(PYTHON_AGENT_DIR / "data" / "sessions")
    )

    redis_host: str = os.getenv("REDIS_HOST", "localhost")
    redis_port: int = int(os.getenv("REDIS_PORT", "6379"))
    redis_db: int = int(os.getenv("REDIS_DB", "0"))
    redis_password: str = os.getenv("REDIS_PASSWORD", "")
    session_ttl_hours: int = int(os.getenv("SESSION_TTL_HOURS", "24"))

    # Shared auxiliary state is used by horizontally scaled agents. SQLite remains
    # the explicit local-development fallback and is never selected implicitly in
    # production compose files.
    auxiliary_store_backend: str = os.getenv("AUXILIARY_STORE_BACKEND", "sqlite").lower()
    mysql_host: str = os.getenv("MYSQL_HOST", "localhost")
    mysql_port: int = int(os.getenv("MYSQL_PORT", "3306"))
    mysql_database: str = os.getenv("MYSQL_DATABASE", "mneme")
    mysql_user: str = os.getenv("MYSQL_USER", "mneme_agent")
    mysql_password: str = os.getenv("MYSQL_PASSWORD", os.getenv("SPRING_DATASOURCE_PASSWORD", ""))

    working_memory_window_size: int = int(os.getenv("WORKING_MEMORY_WINDOW_SIZE", "12"))
    working_memory_max_tokens: int = int(os.getenv("WORKING_MEMORY_MAX_TOKENS", "5000"))
    retriever_top_k: int = int(os.getenv("RETRIEVER_TOP_K", "6"))
    retriever_context_max_chars: int = int(
        os.getenv("RETRIEVER_CONTEXT_MAX_CHARS", "12000")
    )
    lexical_index_path: str = os.getenv(
        "LEXICAL_INDEX_PATH", str(PYTHON_AGENT_DIR / "data" / "lexical-index.sqlite3")
    )
    index_generation_path: str = os.getenv(
        "INDEX_GENERATION_PATH", str(PYTHON_AGENT_DIR / "data" / "index-generations.sqlite3")
    )
    memory_version_store_path: str = os.getenv(
        "MEMORY_VERSION_STORE_PATH",
        str(PYTHON_AGENT_DIR / "data" / "memory_versions.sqlite3"),
    )
    agent_trace_store_path: str = os.getenv(
        "AGENT_TRACE_STORE_PATH", str(PYTHON_AGENT_DIR / "data" / "agent_traces.sqlite3")
    )
    agent_trace_retention_days: int = int(os.getenv("AGENT_TRACE_RETENTION_DAYS", "30"))
    memory_version_retention_days: int = int(os.getenv("MEMORY_VERSION_RETENTION_DAYS", "180"))
    memory_completion_retention_days: int = _positive_int("MEMORY_COMPLETION_RETENTION_DAYS", 30)
    memory_completion_max_jobs: int = _positive_int("MEMORY_COMPLETION_MAX_JOBS", 1000)
    memory_completion_max_bytes: int = _positive_int("MEMORY_COMPLETION_MAX_BYTES", 16777216)
    session_delivery_max_receipts: int = _positive_int("SESSION_DELIVERY_MAX_RECEIPTS", 4096)
    session_history_max_messages: int = _positive_int("SESSION_HISTORY_MAX_MESSAGES", 4096)
    session_history_max_bytes: int = _positive_int("SESSION_HISTORY_MAX_BYTES", 4194304)
    session_memory_cache_max_sessions: int = _positive_int("SESSION_MEMORY_CACHE_MAX_SESSIONS", 64)
    retriever_rewrite_enabled: bool = _bool("RETRIEVER_REWRITE_ENABLED", True)
    reranker_enabled: bool = _bool("RERANKER_ENABLED", False)
    retriever_focus_gate_enabled: bool = _bool("RETRIEVER_FOCUS_GATE_ENABLED", True)
    reranker_provider: str = os.getenv("RERANKER_PROVIDER", "dashscope").strip().lower()
    reranker_model: str = os.getenv("RERANKER_MODEL", "gte-rerank-v2").strip()
    # DashScope normalized relevance only; local CrossEncoder logits use another scale.
    reranker_min_score: float = float(os.getenv("RERANKER_MIN_SCORE", "0"))
    vector_shard_count: int = max(1, int(os.getenv("VECTOR_SHARD_COUNT", "1")))
    vector_shard_id: int = max(0, int(os.getenv("VECTOR_SHARD_ID", "0")))
    vector_shard_urls: str = os.getenv("VECTOR_SHARD_URLS", "").strip()
    distillation_idle_minutes: int = int(os.getenv("DISTILLATION_IDLE_MINUTES", "15"))
    memory_reflection_every_sessions: int = int(
        os.getenv("MEMORY_REFLECTION_EVERY_SESSIONS", "5")
    )
    memory_reflection_lease_seconds: int = int(
        os.getenv("MEMORY_REFLECTION_LEASE_SECONDS", "900")
    )
    memory_reflection_max_deliveries: int = _positive_int("MEMORY_REFLECTION_MAX_DELIVERIES", 4096)

    upload_max_mb: int = int(os.getenv("UPLOAD_MAX_MB", "30"))
    ingestion_task_retention_seconds: float = _positive_float("INGESTION_TASK_RETENTION_SECONDS", 3600)
    upload_dir: str = os.getenv(
        "UPLOAD_DIR", str(PYTHON_AGENT_DIR / "data" / "uploads")
    )
    ocr_enabled: bool = _bool("OCR_ENABLED", True)
    ocr_languages: str = os.getenv("OCR_LANGUAGES", "chi_sim+eng")
    ocr_timeout_seconds: float = _positive_float("OCR_TIMEOUT_SECONDS", 60)
    pdf_min_text_chars: int = int(os.getenv("PDF_MIN_TEXT_CHARS", "80"))
    multimodal_enabled: bool = _bool("MULTIMODAL_ENABLED", False)
    multimodal_model: str = os.getenv("MULTIMODAL_MODEL", "qwen3-vl-plus")
    multimodal_max_images: int = int(os.getenv("MULTIMODAL_MAX_IMAGES", "8"))
    log_level: str = os.getenv("LOG_LEVEL", "INFO")
    cors_origins: str = os.getenv(
        "CORS_ORIGINS", "http://localhost:5173,http://localhost:3000"
    )
    internal_service_token: str = os.getenv("INTERNAL_SERVICE_TOKEN", "").strip()
    internal_service_token_previous: str = os.getenv("INTERNAL_SERVICE_TOKEN_PREVIOUS", "").strip()
    admin_api_token: str = os.getenv("ADMIN_API_TOKEN", "").strip()
    skip_internal_auth: bool = _bool("SKIP_INTERNAL_AUTH", False)
    secret_rotation_due: bool = _bool("SECRET_ROTATION_DUE", False)
    agent_tool_timeout_seconds: float = float(os.getenv("AGENT_TOOL_TIMEOUT_SECONDS", "8"))
    agent_tool_max_attempts: int = max(1, int(os.getenv("AGENT_TOOL_MAX_ATTEMPTS", "2")))
    agent_tool_daily_quota: int = max(1, int(os.getenv("AGENT_TOOL_DAILY_QUOTA", "1000")))
    agent_tool_approval_ttl_seconds: int = max(60, int(os.getenv("AGENT_TOOL_APPROVAL_TTL_SECONDS", "3600")))
    agent_trace_redact_fields: str = os.getenv(
        "AGENT_TRACE_REDACT_FIELDS",
        "content,message,query,question,answer,prompt,token,password,secret,api_key",
    )

    @property
    def cors_origin_list(self) -> list[str]:
        return [item.strip() for item in self.cors_origins.split(",") if item.strip()]

    # Compatibility aliases retained for the existing memory modules.
    DEEPSEEK_API_KEY = property(lambda self: self.deepseek_api_key)
    DASHSCOPE_API_KEY = property(lambda self: self.dashscope_api_key)
    DEEPSEEK_MODEL = property(lambda self: self.deepseek_model)
    LLM_FALLBACK_MODEL = property(lambda self: self.fallback_model)
    LLM_FALLBACK_ENABLED = property(lambda self: self.fallback_enabled)
    LLM_CIRCUIT_BREAKER_THRESHOLD = property(
        lambda self: self.circuit_breaker_threshold
    )
    REDIS_HOST = property(lambda self: self.redis_host)
    REDIS_PORT = property(lambda self: self.redis_port)
    REDIS_DB = property(lambda self: self.redis_db)
    REDIS_PASSWORD = property(lambda self: self.redis_password)
    SESSION_TTL_HOURS = property(lambda self: self.session_ttl_hours)
    WORKING_MEMORY_WINDOW_SIZE = property(lambda self: self.working_memory_window_size)
    WORKING_MEMORY_MAX_TOKENS = property(lambda self: self.working_memory_max_tokens)
    RETRIEVER_TOP_K = property(lambda self: self.retriever_top_k)
    DISTILLATION_IDLE_MINUTES = property(lambda self: self.distillation_idle_minutes)
    LOG_LEVEL = property(lambda self: self.log_level)


settings = Settings()
