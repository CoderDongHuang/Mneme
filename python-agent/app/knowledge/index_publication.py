"""Generation-fenced vector publication followed by lexical readback and cleanup."""
import sqlite3

from app.core.logging import setup_logger
from app.knowledge.generations import StaleGeneration

logger = setup_logger("ingestion")


def publish_document_index(user_id, kb_id, document_id, generation, payload, vectors, report,
                           *, generations, vectors_store, lexical, synchronize, checkpoint):
    # Provider calls can outlast a lease. Confirm ownership after embedding and
    # before each persistent mutation, rather than inside Qdrant's callback.
    checkpoint()
    # This transaction serializes generation publication and actual mutations.
    # A process paused after the lease check must acquire and recheck the durable
    # generation before writing. It cannot delete or replace a newer generation.
    with generations.writing(user_id, kb_id, document_id, generation):
        checkpoint()
        collection = vectors_store.get_or_create_collection(user_id, kb_id)
        old_ids = collection.get(where={"document_id": document_id}).get("ids", [])
        collection.upsert(ids=payload.ids, documents=payload.documents, metadatas=payload.metadatas, embeddings=vectors)
        checkpoint()
        if report is not None:
            report.update({"index_generation": generation, "vector_index_version": payload.version,
                           "lexical_index_version": None, "index_status": "pending"})
        try:
            index_report = synchronize(user_id, kb_id, document_id, payload.indexed_chunks, index=lexical)
            if report is not None:
                report.update(index_report)
        except sqlite3.Error:
            if report is None:
                raise
            report.update({"status": "partial", "index_error": "lexical_index_pending"})
            logger.warning("document_index_pending operation=lexical_write")
        checkpoint()
    # Commit publication before removing the previous readable generation.
    try:
        with generations.writing(user_id, kb_id, document_id, generation, repair=True):
            stale_ids = sorted(set(old_ids) - set(payload.ids))
            if stale_ids:
                collection.delete(ids=stale_ids)
    except StaleGeneration:
        pass  # A newer writer/deletion owns cleanup; never touch its data.
    checkpoint()
