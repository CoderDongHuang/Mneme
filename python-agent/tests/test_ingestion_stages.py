"""Stage boundaries retain bounded reports and fenced publication ordering."""
import sqlite3
import subprocess
import sys
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from langchain_core.documents import Document

from app.knowledge.index_payload import prepare_index_payload
from app.knowledge.index_publication import publish_document_index
from app.knowledge.ingestion_report import build_ingestion_report


def test_report_and_payload_stages_do_not_load_persistent_or_provider_backends():
    result = subprocess.run(
        [sys.executable, "-c", """
import sys
for name in ('app.knowledge.ingestion', 'app.knowledge.vector_store',
             'app.knowledge.lexical_index', 'app.knowledge.generations', 'app.utils.embedding'):
    sys.modules[name] = None
from langchain_core.documents import Document
from app.knowledge.ingestion_report import build_ingestion_report
from app.knowledge.index_payload import prepare_index_payload
chunks = [Document(page_content='independent evidence')]
report = {}
build_ingestion_report(chunks, chunks, 'hash', 'now', report)
payload = prepare_index_payload(chunks, 'doc', 3, 'source.txt', 'hash', 'now')
assert report['chunk_count'] == 1
assert payload.ids == ['doc_g3_00000']
"""],
        cwd=Path(__file__).resolve().parents[1], capture_output=True, text=True, timeout=30,
    )
    assert result.returncode == 0, result.stderr


def test_report_preserves_empty_page_warnings_and_explicit_preview_limits():
    warning = {"page": 2, "code": "no_text"}
    chunks = [Document(page_content="x" * 4001) for _ in range(501)]
    parsed = [
        Document(page_content="evidence", metadata={"page": 1}),
        Document(page_content="", metadata={"page": 2, "parse_warning": warning,
                 "page_preview": {"page": 2, "text": "x" * 100_001, "ocr_regions": list(range(10_001))}}),
    ]
    report = {}
    build_ingestion_report(parsed, chunks, "hash", "now", report)
    assert report["warnings"] == [warning]
    assert report["status"] == "partial"
    assert report["page_count"] == 2
    assert report["preview_truncated"] is True
    assert report["chunk_count"] == 501
    assert len(report["chunks"]) == 500
    assert len(report["chunks"][0]["content"]) == 4000
    assert report["chunks_truncated"] is True
    page = next(page for page in report["pages"] if page["page"] == 2)
    assert len(page["text"]) == 100_000
    assert len(page["ocr_regions"]) == 10_000


@pytest.mark.parametrize("lexical_failure", [False, True])
def test_publication_commits_before_old_generation_cleanup(lexical_failure):
    events = []

    @contextmanager
    def writing(*args, repair=False):
        events.append("cleanup_lock" if repair else "publication_lock")
        yield
        events.append("cleanup_commit" if repair else "publication_commit")

    payload = prepare_index_payload([Document(page_content="evidence")], "doc", 4, "source", "hash", "now")
    collection = Mock()
    collection.get.return_value = {"ids": ["doc_g3_00000"]}
    collection.upsert.side_effect = lambda **kwargs: events.append("vector_write")
    collection.delete.side_effect = lambda **kwargs: events.append("old_delete")

    def synchronize(*args, **kwargs):
        events.append("lexical_write")
        if lexical_failure:
            raise sqlite3.OperationalError("readonly")
        return {"lexical_index_version": payload.version, "index_status": "ready"}

    report = {"status": "done"}
    publish_document_index(
        "user", "kb", "doc", 4, payload, [[0.0]], report,
        generations=SimpleNamespace(writing=writing),
        vectors_store=SimpleNamespace(get_or_create_collection=lambda *_: collection),
        lexical=object(), synchronize=synchronize, checkpoint=lambda: None,
    )
    assert events == ["publication_lock", "vector_write", "lexical_write", "publication_commit",
                      "cleanup_lock", "old_delete", "cleanup_commit"]
    assert report["index_generation"] == 4
    assert report["index_status"] == ("pending" if lexical_failure else "ready")
    assert report["status"] == ("partial" if lexical_failure else "done")
    assert collection.upsert.call_args.kwargs["embeddings"] == [[0.0]]
    collection.delete.assert_called_once_with(ids=["doc_g3_00000"])
