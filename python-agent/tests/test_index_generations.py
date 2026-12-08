from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import csv
import ctypes
from dataclasses import replace
import gc
import json
import os
import sys
from threading import Event, Thread, current_thread
from time import perf_counter
from time import sleep

import pytest

from app.knowledge import ingestion, retriever, index_reconciliation as repair
from app.core.config import settings
from app.knowledge.generations import GenerationStore, StaleGeneration, generation_store
from app.knowledge.lexical_index import LexicalIndex
from app.knowledge.qdrant_store import VectorClient
from app.knowledge.vector_store import VectorStore


@pytest.fixture
def stores(tmp_path, monkeypatch):
    from app.knowledge import vector_store as store_module
    store = object.__new__(VectorStore)
    store.clients = [VectorClient(path=str(tmp_path / "vectors"))]
    lexical = LexicalIndex(str(tmp_path / "fts.sqlite3"))
    for module in (ingestion, retriever, repair):
        monkeypatch.setattr(module, "vector_store", store)
    for module in (ingestion, retriever, store_module):
        monkeypatch.setattr(module, "lexical_index", lexical)
    original = repair.synchronize_lexical
    monkeypatch.setattr(repair, "synchronize_lexical", lambda *a: original(*a, index=lexical))
    return store, lexical


def source(tmp_path, name, text):
    path = tmp_path / name
    path.write_text(text, encoding="utf-8")
    return str(path)


def _current_rss_bytes():
    if sys.platform == "win32":
        class ProcessMemoryCounters(ctypes.Structure):
            _fields_ = [
                ("cb", ctypes.c_ulong),
                ("page_fault_count", ctypes.c_ulong),
                ("peak_working_set_size", ctypes.c_size_t),
                ("working_set_size", ctypes.c_size_t),
                ("quota_peak_paged_pool_usage", ctypes.c_size_t),
                ("quota_paged_pool_usage", ctypes.c_size_t),
                ("quota_peak_non_paged_pool_usage", ctypes.c_size_t),
                ("quota_non_paged_pool_usage", ctypes.c_size_t),
                ("pagefile_usage", ctypes.c_size_t),
                ("peak_pagefile_usage", ctypes.c_size_t),
            ]

        counters = ProcessMemoryCounters()
        counters.cb = ctypes.sizeof(counters)
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        psapi = ctypes.WinDLL("psapi", use_last_error=True)
        kernel32.GetCurrentProcess.restype = ctypes.wintypes.HANDLE
        psapi.GetProcessMemoryInfo.argtypes = (
            ctypes.wintypes.HANDLE,
            ctypes.POINTER(ProcessMemoryCounters),
            ctypes.wintypes.DWORD,
        )
        psapi.GetProcessMemoryInfo.restype = ctypes.wintypes.BOOL
        process = kernel32.GetCurrentProcess()
        if not psapi.GetProcessMemoryInfo(process, ctypes.byref(counters), counters.cb):
            raise OSError("GetProcessMemoryInfo failed")
        return counters.working_set_size

    if sys.platform.startswith("linux"):
        with open("/proc/self/statm", encoding="ascii") as memory_stats:
            resident_pages = int(memory_stats.read().split()[1])
        return resident_pages * os.sysconf("SC_PAGE_SIZE")

    raise RuntimeError(f"RSS measurement is unsupported on {sys.platform}")


@pytest.mark.parametrize("channel", ["exact", "ann", "fallback"])
def test_paused_worker_after_checkpoint_cannot_touch_latest_generation(stores, tmp_path, monkeypatch, channel):
    store, lexical = stores
    old = source(tmp_path, "old.txt", "旧证据 old obsolete generation")
    new = source(tmp_path, "new.txt", "最新证据 latest generation")
    paused, resume = Event(), Event()
    writing = generation_store.writing

    @contextmanager
    def pause_after_lease_check(*args, **kwargs):
        if current_thread().name.startswith("stale"):
            paused.set()
            assert resume.wait(10)
        with writing(*args, **kwargs):
            yield

    monkeypatch.setattr(generation_store, "writing", pause_after_lease_check)
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="stale") as pool:
        future = pool.submit(ingestion.ingest_document, "alice", "kb", old, document_id="doc", index_generation=1)
        try:
            assert paused.wait(10)
            report = {}
            ingestion.ingest_document("alice", "kb", new, document_id="doc", report=report, index_generation=2)
            before = store.get_collection("alice", "kb").get(include=["documents", "metadatas", "embeddings"])
        finally:
            resume.set()
        with pytest.raises(StaleGeneration):
            future.result(10)
    assert store.get_collection("alice", "kb").get(include=["documents", "metadatas", "embeddings"]) == before
    assert lexical.document_version("alice", "kb", "doc") == report["vector_index_version"]
    if channel == "ann":
        monkeypatch.setattr(retriever, "settings", replace(retriever.settings, offline_embeddings=False))
    elif channel == "fallback":
        monkeypatch.setattr(lexical, "_available", False)
    chunks = retriever.retrieve("alice", "kb", "generation", 5)
    assert chunks and all(item["metadata"]["index_generation"] == 2 for item in chunks)
    assert all("obsolete" not in item["content"] for item in chunks)
    assert report["index_generation"] == 2
    assert all(item["metadata"]["index_generation"] == 2 for item in store.get_document_chunks("alice", "kb", "doc"))


@pytest.mark.parametrize("scope", ["document", "kb", "user"])
def test_deletion_tombstone_fences_inflight_and_late_requests(stores, tmp_path, monkeypatch, scope):
    store, _ = stores
    path = source(tmp_path, "a.txt", "generation evidence")
    generation_store.begin("alice", "kb", "doc", 1)
    if scope == "document":
        store.delete_document("alice", "kb", "doc")
    elif scope == "kb":
        store.delete_collection("alice", "kb")
    else:
        store.delete_user_collections("alice")
    with pytest.raises(StaleGeneration):
        with generation_store.writing("alice", "kb", "doc", 1):
            pytest.fail("deleted scope writable")
    with pytest.raises(StaleGeneration):
        ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=2)
    assert store.deletion_report("alice", "kb", "doc") == {"qdrant_chunks": 0, "fts_rows": 0}
    assert not store.list_user_collections("alice")


@pytest.mark.parametrize("cleanup_fails", [False, True])
def test_cancel_fences_old_work_but_explicit_new_generation_can_reparse(stores, tmp_path, monkeypatch, cleanup_fails):
    store, lexical = stores
    path = source(tmp_path, "cancel.txt", "published generation evidence")
    ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=1)
    generation_store.begin("alice", "kb", "doc", 2)  # cancelled worker already passed begin
    if cleanup_fails:
        with monkeypatch.context() as fault:
            fault.setattr(store, "_delete_document", lambda *_: (_ for _ in ()).throw(OSError("cleanup failed")))
            with pytest.raises(OSError):
                store.cancel_document("alice", "kb", "doc")
        assert store.get_document_chunks("alice", "kb", "doc") == []
        assert retriever.retrieve("alice", "kb", "evidence") == []
    store.cancel_document("alice", "kb", "doc")
    store.cancel_document("alice", "kb", "doc")  # cleanup retry is idempotent
    assert store.deletion_report("alice", "kb", "doc") == {"qdrant_chunks": 0, "fts_rows": 0}
    with pytest.raises(StaleGeneration):
        with generation_store.writing("alice", "kb", "doc", 2):
            pytest.fail("cancelled worker resumed")
    with pytest.raises(StaleGeneration):
        ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=2)
    assert generation_store.begin("alice", "kb", "doc", 3) == 3
    assert store.get_document_chunks("alice", "kb", "doc") == []  # reservation alone cannot publish
    report = {}
    ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=4, report=report)
    chunks = store.get_document_chunks("alice", "kb", "doc")
    assert chunks and all(chunk["metadata"]["index_generation"] == 4 for chunk in chunks)
    assert lexical.document_version("alice", "kb", "doc") == report["vector_index_version"]
    store.delete_document("alice", "kb", "doc")
    with pytest.raises(StaleGeneration):
        store.cancel_document("alice", "kb", "doc")  # cancellation cannot undo permanent deletion
    with pytest.raises(StaleGeneration):
        ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=5)


def test_cancel_before_first_begin_rejects_late_initial_request(stores, tmp_path):
    store, _ = stores
    path = source(tmp_path, "late.txt", "generation evidence")
    store.cancel_document("alice", "kb", "doc")
    with pytest.raises(StaleGeneration):
        ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=1)
    ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=2)
    assert store.get_document_chunks("alice", "kb", "doc")


def test_partial_storage_failure_keeps_previous_published_generation(stores, tmp_path, monkeypatch):
    store, lexical = stores
    ingestion.ingest_document("alice", "kb", source(tmp_path, "a.txt", "prior evidence"), document_id="doc")
    collection = store.get_collection("alice", "kb")
    upsert = collection.upsert

    def fail_after_write(**kwargs):
        upsert(**kwargs)
        raise OSError("response lost after durable write")

    monkeypatch.setattr(store, "get_or_create_collection", lambda *_: collection)
    monkeypatch.setattr(collection, "upsert", fail_after_write)
    with pytest.raises(OSError):
        ingestion.ingest_document("alice", "kb", source(tmp_path, "b.txt", "staged evidence"), document_id="doc")
    assert collection.count() == 2  # An uncommitted physical write is possible.
    hits = retriever.retrieve("alice", "kb", "evidence", 5)
    assert hits and all(item["content"] == "prior evidence" for item in hits)
    monkeypatch.setattr(collection, "upsert", upsert)
    report = {}
    ingestion.ingest_document("alice", "kb", source(tmp_path, "c.txt", "final evidence"), document_id="doc", report=report)
    assert collection.count() == 1
    assert report["index_generation"] == 3
    assert lexical.document_version("alice", "kb", "doc") == report["vector_index_version"]


def test_embedding_requests_are_bounded_and_failure_keeps_published_generation(
    stores, tmp_path, monkeypatch
):
    store, _ = stores
    prior = source(tmp_path, "prior.txt", "published evidence before batch failure")
    ingestion.ingest_document("alice", "kb", prior, document_id="doc", index_generation=1)
    before = store.get_document_chunks("alice", "kb", "doc")

    large = source(tmp_path, "large.txt", "批量数据 " * 6000)
    calls = []
    request_sizes = []

    def fail_on_second_batch(texts):
        calls.append(len(texts))
        request_sizes.append(
            len(
                json.dumps(
                    {
                        "model": settings.embedding_model,
                        "input": {"texts": texts},
                        "parameters": {},
                    },
                    ensure_ascii=False,
                ).encode("utf-8")
            )
        )
        assert all(len(text) <= 1200 for text in texts)
        assert sum(len(text) for text in texts) <= 16 * 1200
        if len(calls) == 2:
            raise RuntimeError("injected embedding batch failure")
        return [[0.0] * 1024 for _ in texts]

    monkeypatch.setattr(ingestion, "embeddings", fail_on_second_batch)
    with pytest.raises(RuntimeError, match="injected embedding batch failure"):
        ingestion.ingest_document("alice", "kb", large, document_id="doc", index_generation=2)

    assert calls[0] == ingestion.EMBEDDING_BATCH_SIZE
    assert all(size <= ingestion.EMBEDDING_BATCH_SIZE for size in calls)
    assert all(size <= 60_000 for size in request_sizes)
    assert store.get_document_chunks("alice", "kb", "doc") == before


def test_retrieval_keeps_v1_visible_until_v2_embedding_finishes(
    stores, tmp_path, monkeypatch
):
    store, _ = stores
    ingestion.ingest_document(
        "alice", "kb", source(tmp_path, "v1.txt", "ALPHAONLY published generation"),
        document_id="doc", index_generation=1,
    )
    embedding_started = Event()
    finish_embedding = Event()
    embed = ingestion.embeddings

    def pause_v2_embedding(texts):
        embedding_started.set()
        assert finish_embedding.wait(10)
        return embed(texts)

    monkeypatch.setattr(ingestion, "embeddings", pause_v2_embedding)
    v2_path = source(tmp_path, "v2.txt", "BETAONLY replacement generation")
    with ThreadPoolExecutor(max_workers=1) as pool:
        future = pool.submit(
            ingestion.ingest_document,
            "alice", "kb", v2_path,
            document_id="doc", index_generation=2,
        )
        try:
            assert embedding_started.wait(10)
            during_write = retriever.retrieve("alice", "kb", "ALPHAONLY", 5)
            assert during_write
            assert all("ALPHAONLY" in item["content"] for item in during_write)
            assert all(item["metadata"]["index_generation"] == 1 for item in during_write)
        finally:
            finish_embedding.set()
        future.result(10)

    after_publish = retriever.retrieve("alice", "kb", "BETAONLY", 5)
    assert after_publish
    assert all("BETAONLY" in item["content"] for item in after_publish)
    assert all(item["metadata"]["index_generation"] == 2 for item in after_publish)
    assert store.get_document_chunks("alice", "kb", "doc")


def test_concurrent_csv_and_xlsx_imports_keep_embedding_requests_bounded(
    stores, tmp_path, monkeypatch
):
    from openpyxl import Workbook

    store, _ = stores
    record_count = 10_000
    csv_path = tmp_path / "concurrent.csv"
    with csv_path.open("w", encoding="utf-8-sig", newline="") as file:
        writer = csv.writer(file)
        writer.writerow(["id", "first", "second", "third", "fourth"])
        for record in range(1, record_count + 1):
            writer.writerow([record, f"a{record}", f"b{record}", f"c{record}", f"d{record}"])

    xlsx_path = tmp_path / "concurrent.xlsx"
    workbook = Workbook(write_only=True)
    rows_per_sheet = record_count // 10
    for sheet_index in range(10):
        sheet = workbook.create_sheet(f"Records-{sheet_index + 1}")
        sheet.append(["id", "first", "second", "third", "fourth"])
        first_record = sheet_index * rows_per_sheet + 1
        last_record = first_record + rows_per_sheet
        for record in range(first_record, last_record):
            sheet.append([record, f"a{record}", f"b{record}", f"c{record}", f"d{record}"])
    workbook.save(xlsx_path)

    requests = []

    def embed(texts):
        requests.append(tuple(texts))
        vector = [0.0] * 1024
        vector[0] = 1.0
        return [vector.copy() for _ in texts]

    monkeypatch.setattr(ingestion, "embeddings", embed)
    reports = [{}, {}]
    gc.collect()
    baseline_rss = _current_rss_bytes()
    peak_rss = [baseline_rss]
    sampling = Event()

    def sample_rss():
        while not sampling.is_set():
            peak_rss[0] = max(peak_rss[0], _current_rss_bytes())
            sleep(0.01)

    sampler = Thread(target=sample_rss, name="a04-rss-sampler", daemon=True)
    started = perf_counter()
    sampler.start()
    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            csv_import = pool.submit(
                ingestion.ingest_document, "alice", "kb", str(csv_path),
                document_id="csv", report=reports[0], index_generation=1,
            )
            xlsx_import = pool.submit(
                ingestion.ingest_document, "alice", "kb", str(xlsx_path),
                document_id="xlsx", report=reports[1], index_generation=1,
            )
            assert csv_import.result(60) == "csv"
            assert xlsx_import.result(60) == "xlsx"
    finally:
        elapsed = perf_counter() - started
        sampling.set()
        sampler.join(timeout=2)
    peak_rss[0] = max(peak_rss[0], _current_rss_bytes())

    assert len(reports) == 2
    assert all(report["chunk_count"] > 0 for report in reports)
    assert all(report["index_generation"] == 1 for report in reports)
    assert requests
    assert max(map(len, requests)) <= ingestion.EMBEDDING_BATCH_SIZE
    assert all(
        all(len(text) <= 1200 for text in batch)
        and sum(map(len, batch)) <= 16 * 1200
        for batch in requests
    )
    assert store.get_document_chunks("alice", "kb", "csv")
    xlsx_chunks = store.get_document_chunks("alice", "kb", "xlsx")
    assert xlsx_chunks
    assert {chunk["metadata"]["section"] for chunk in xlsx_chunks} == {
        f"Records-{sheet_index}" for sheet_index in range(1, 11)
    }
    assert elapsed < 60
    rss_delta_mib = (peak_rss[0] - baseline_rss) / (1024 * 1024)
    assert rss_delta_mib < 256
    print(
        "A04-T05 inputs=10000x5 CSV+XLSX concurrency=2 "
        f"csv_bytes={csv_path.stat().st_size} xlsx_bytes={xlsx_path.stat().st_size} "
        f"rss_delta_mib={rss_delta_mib:.1f} elapsed_seconds={elapsed:.2f} "
        f"embedding_requests={len(requests)} max_batch={max(map(len, requests))}"
    )


def test_manifest_restart_replay_tenant_and_read_failure(stores, tmp_path, monkeypatch):
    store, _ = stores
    path = source(tmp_path, "a.txt", "published evidence")
    ingestion.ingest_document("alice", "kb", path, document_id="doc", index_generation=7)
    reopened = GenerationStore(generation_store.path)
    assert reopened.snapshot("alice")["libraries"]["kb"]["documents"]["doc"]["active"] == 7
    with pytest.raises(StaleGeneration):
        reopened.begin("alice", "kb", "doc", 6)
    with pytest.raises(StaleGeneration):
        reopened.begin("alice", "kb", "doc", 7)
    assert reopened.begin("bob", "kb", "doc", 1) == 1
    # Loss of the manifest never guesses a generation from Qdrant.
    with reopened.locked("alice") as state:
        state.clear()
    assert retriever.retrieve("alice", "kb", "evidence", 5) == []
    monkeypatch.setattr(generation_store, "snapshot", lambda *_: (_ for _ in ()).throw(OSError("unreadable")))
    with pytest.raises(OSError):
        retriever.retrieve("alice", "kb", "evidence", 5)
    assert store.get_collection("alice", "kb").count() == 1
