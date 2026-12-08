"""Document indexing orchestration after the independent parsing stage."""

import hashlib
from pathlib import Path
from datetime import datetime, timezone

from app.core.privacy import require_cloud_processing
from app.core.logging import setup_logger
from app.knowledge.chunking import chunk_documents
from app.knowledge.cancellation import check_cancelled
from app.knowledge.document_parser import (
    PARSER_VERSION as PARSER_VERSION,
    SUPPORTED_EXTENSIONS as SUPPORTED_EXTENSIONS,
    parse_document as parse_document,
)
from app.knowledge.lexical_index import lexical_index
from app.knowledge.index_reconciliation import synchronize_lexical
from app.knowledge.vector_store import vector_store
from app.knowledge.generations import generation_store
from app.utils.embedding import embeddings
from app.knowledge.ingestion_report import build_ingestion_report
from app.knowledge.index_payload import prepare_index_payload
from app.knowledge.index_publication import publish_document_index

logger = setup_logger("ingestion")
EMBEDDING_BATCH_SIZE = 16


def ingest_document(
    user_id: str,
    kb_id: str,
    file_path: str,
    source_name: str | None = None,
    document_id: str | None = None,
    report: dict | None = None,
    index_generation: int | None = None,
) -> str:
    require_cloud_processing(user_id)
    # Gateway assigns this before parsing. Direct/legacy callers allocate locally
    # once their content-derived document ID is known below.
    generation = (generation_store.begin(user_id, kb_id, document_id, index_generation)
                  if document_id is not None else None)
    path = Path(file_path)
    source = source_name or path.name
    parsed = parse_document(file_path, source)
    check_cancelled()
    content_hash = hashlib.sha256(path.read_bytes()).hexdigest()
    indexed_at = datetime.now(timezone.utc).isoformat()
    nonempty = [item for item in parsed if item.page_content.strip()]
    chunks = chunk_documents(nonempty)
    valid_chunks = [chunk for chunk in chunks if chunk.page_content.strip()]
    build_ingestion_report(parsed, valid_chunks, content_hash, indexed_at, report)
    if not valid_chunks:
        raise ValueError("文档中没有可检索的文本；扫描件请启用 OCR 后重试")

    if document_id is None:
        digest = content_hash[:16]
        document_id = f"doc_{digest}"
    if generation is None:
        generation = generation_store.begin(user_id, kb_id, document_id, index_generation)

    payload = prepare_index_payload(valid_chunks, document_id, generation, source, content_hash, indexed_at)
    check_cancelled()
    vectors = []
    for start in range(0, len(payload.documents), EMBEDDING_BATCH_SIZE):
        check_cancelled()
        batch = payload.documents[start : start + EMBEDDING_BATCH_SIZE]
        batch_vectors = embeddings(batch)
        if len(batch_vectors) != len(batch):
            raise ValueError("Embedding 批次返回数量与输入不一致")
        vectors.extend(batch_vectors)
    check_cancelled()
    publish_document_index(
        user_id, kb_id, document_id, generation, payload, vectors, report,
        generations=generation_store, vectors_store=vector_store, lexical=lexical_index,
        synchronize=synchronize_lexical, checkpoint=check_cancelled,
    )
    logger.info(
        "文档入库完成: user=%s kb=%s document=%s source=%s chunks=%s",
        user_id,
        kb_id,
        document_id,
        source,
        len(valid_chunks),
    )
    return document_id
