"""Prepare chunk identities and retrieval metadata before provider calls."""
from dataclasses import dataclass

from app.knowledge.document_parser import PARSER_VERSION
from app.knowledge.index_version import index_version


@dataclass
class IndexPayload:
    ids: list[str]
    documents: list[str]
    metadatas: list[dict]
    indexed_chunks: list[dict]
    version: str


def prepare_index_payload(valid_chunks, document_id, generation, source, content_hash, indexed_at):
    ids = [f"{document_id}_g{generation}_{index:05d}" for index in range(len(valid_chunks))]
    metadatas = []
    for chunk in valid_chunks:
        metadata = {
            "document_id": document_id,
            "index_generation": generation,
            "source": source,
            "page": int(chunk.metadata.get("page", 0) or 0),
            "section": str(chunk.metadata.get("section", "")),
            "chunk_type": str(chunk.metadata.get("chunk_type", "text")),
            "evidence_type": str(
                chunk.metadata.get("evidence_type")
                or (
                    "visual"
                    if chunk.metadata.get("chunk_type") in {"image_vision", "table"}
                    else "text"
                )
            ),
            "visual_page": int(
                chunk.metadata.get("visual_page")
                or chunk.metadata.get("page", 0)
                or 0
            ),
            "visual_region": str(chunk.metadata.get("visual_region", "")),
            "parser": str(chunk.metadata.get("parser", "")),
            "parser_version": PARSER_VERSION,
            "content_sha256": content_hash,
            "indexed_at": indexed_at,
        }
        if chunk.metadata.get("ocr_confidence") is not None:
            metadata["ocr_confidence"] = float(chunk.metadata["ocr_confidence"])
        for key in (
            "source_row_start",
            "source_row_end",
            "source_record_start",
            "source_record_end",
            "source_line_start",
            "source_line_end",
            "header_row",
            "header_fragment",
        ):
            if chunk.metadata.get(key) is not None:
                metadata[key] = int(chunk.metadata[key])
        metadatas.append(metadata)
    documents = [chunk.page_content for chunk in valid_chunks]
    indexed_chunks = [{"id": chunk_id, "content": content, "metadata": metadata}
                      for chunk_id, content, metadata in zip(ids, documents, metadatas)]
    version = index_version(indexed_chunks)
    for metadata in metadatas:
        metadata["index_version"] = version
    return IndexPayload(ids, documents, metadatas, indexed_chunks, version)
