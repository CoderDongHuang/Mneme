import asyncio
import json
import os
import re
import tempfile
import httpx
from openai import APITimeoutError
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from fastapi import APIRouter, File, HTTPException, UploadFile, Query
from typing import Annotated
from langchain_core.messages import HumanMessage
from pydantic import BaseModel, Field, field_validator
from starlette.concurrency import run_in_threadpool
from starlette.responses import Response

from app.core.config import settings
from app.core.privacy import require_cloud_processing
from app.core.metrics import INPUT_REJECTIONS
from app.core.logging import setup_logger
from app.knowledge.ingestion import SUPPORTED_EXTENSIONS, ingest_document
from app.knowledge.cancellation import ingestion_task, IngestionCancelled
from app.knowledge.generations import StaleGeneration
from app.knowledge.retriever import retrieve
from app.knowledge.task_tracker import create_task, get_task, update_task
from app.knowledge.vector_store import vector_store
from app.knowledge.index_reconciliation import reconcile_document
from app.storage.upload_maintenance import staging_directory
from app.utils.llm import llm
from app.models.knowledge import (
    DocumentIngestRequest,
    IngestionResult,
    IngestionTaskResponse,
    RetrieverResult,
)


router = APIRouter(prefix="/api/v1/knowledge", tags=["knowledge"])
logger = setup_logger("knowledge_api")
executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix="ingestion")


class PageImageRequest(BaseModel):
    file_path: str
    page: int = Field(ge=1, le=10000)


@router.post("/internal/page-image")
async def page_image(request: PageImageRequest) -> Response:
    def render():
        import pymupdf
        path = Path(request.file_path).resolve()
        if path.suffix.lower() != ".pdf" or not path.is_file():
            raise HTTPException(status_code=404, detail="PDF 不存在")
        with pymupdf.open(path) as pdf:
            if request.page > len(pdf):
                raise HTTPException(status_code=404, detail="页码不存在")
            page = pdf[request.page - 1]
            scale = min(1.5, 1600 / max(page.rect.width, page.rect.height))
            return page.get_pixmap(matrix=pymupdf.Matrix(scale, scale), alpha=False).tobytes("png")
    return Response(await run_in_threadpool(render), media_type="image/png")


class QuizGenerationRequest(BaseModel):
    user_id: str = Field(default="default", min_length=1, max_length=128)
    topic: str = Field(min_length=1, max_length=200)
    chunks: list[dict] = Field(min_length=1, max_length=8)


class GeneratedQuestion(BaseModel):
    id: int
    type: str
    prompt: str = Field(min_length=4, max_length=500)
    options: list[str] = Field(default_factory=list, max_length=6)
    answer: str
    key_points: list[str] = Field(min_length=1, max_length=5)
    evidence: str = Field(min_length=1, max_length=1000)
    source: dict = Field(default_factory=dict)

    @field_validator("type")
    @classmethod
    def valid_type(cls, value: str) -> str:
        if value not in {"choice", "short"}:
            raise ValueError("type must be choice or short")
        return value

    @field_validator("options")
    @classmethod
    def valid_options(cls, value: list[str], info) -> list[str]:
        if info.data.get("type") == "choice" and len(value) < 2:
            raise ValueError("choice question requires at least two options")
        return value

    @field_validator("answer")
    @classmethod
    def valid_answer(cls, value: str, info) -> str:
        if not value.strip():
            raise ValueError("answer is required")
        if info.data.get("type") == "choice" and (
            not value.isdecimal() or int(value) >= len(info.data.get("options", []))
        ):
            raise ValueError("choice answer must identify an option")
        return value


def _quiz_json(content: str) -> list[dict]:
    match = re.search(r"\[.*\]", content, flags=re.DOTALL)
    if not match:
        raise json.JSONDecodeError("模型未返回 JSON 数组", content, 0)
    raw = json.loads(match.group(0))
    return [GeneratedQuestion.model_validate(item).model_dump() for item in raw]


def _remove_upload(file_path: str) -> bool:
    try:
        os.unlink(file_path)
        return True
    except FileNotFoundError:
        return True
    except OSError:
        logger.warning("临时上传文件清理失败，需要运维核对")
        return False


def _submit_ingestion(user_id, kb_id, file_path, source_name, document_id=None,
                      remove_after=True, index_generation=None) -> str:
    task_id = create_task()
    try:
        # The concurrent future owns queued work independently of the HTTP loop.
        future = executor.submit(_run_ingestion, user_id, kb_id, file_path, task_id,
                                 source_name, document_id, remove_after, index_generation)
    except BaseException:
        update_task(task_id, "failed", error="解析任务未能入队")
        raise

    def completed(result):
        if result.cancelled():
            cleaned = not remove_after or _remove_upload(file_path)
            update_task(task_id, "failed", error="解析任务在启动前取消" if cleaned else "临时文件清理失败")

    future.add_done_callback(completed)
    return task_id


def _run_ingestion(
    user_id: str,
    kb_id: str,
    file_path: str,
    task_id: str,
    source_name: str,
    document_id: str | None = None,
    remove_after: bool = True,
    index_generation: int | None = None,
) -> None:
    status, details = "failed", {}
    try:
        resolved_document_id = ingest_document(
            user_id, kb_id, file_path, source_name=source_name, document_id=document_id,
            index_generation=index_generation,
        )
        collection = vector_store.get_collection(user_id, kb_id)
        chunk_count = 0
        if collection is not None:
            chunk_count = len(vector_store.get_document_chunks(user_id, kb_id, resolved_document_id))
        status, details = "done", {"chunks": chunk_count, "document_id": resolved_document_id}
    except Exception as error:
        logger.exception("文档解析失败: %s", error)
        details = {"error": str(error)}
    finally:
        if remove_after and not _remove_upload(file_path):
            status, details = "failed", {"error": "临时文件清理失败"}
        update_task(task_id, status, **details)


@router.post("/upload", response_model=IngestionTaskResponse)
async def upload_file(
    file: UploadFile = File(...),
    user_id: str = "default",
    kb_id: str = "default_kb",
) -> IngestionTaskResponse:
    filename = Path(file.filename or "upload.tmp").name
    extension = Path(filename).suffix.lower()
    if extension not in SUPPORTED_EXTENSIONS:
        INPUT_REJECTIONS.labels("document_upload", "unsupported_extension").inc()
        raise HTTPException(status_code=415, detail=f"不支持的文件格式: {extension}")
    content = await file.read(settings.upload_max_mb * 1024 * 1024 + 1)
    if len(content) > settings.upload_max_mb * 1024 * 1024:
        INPUT_REJECTIONS.labels("document_upload", "file_too_large").inc()
        raise HTTPException(
            status_code=413, detail=f"文件不能超过 {settings.upload_max_mb} MB"
        )
    if not content:
        INPUT_REJECTIONS.labels("document_upload", "empty_file").inc()
        raise HTTPException(status_code=400, detail="上传文件为空")

    temporary_path = None
    try:
        directory = staging_directory(Path(settings.upload_dir), create=True)
        with tempfile.NamedTemporaryFile(delete=False, dir=directory,
                                         prefix="mneme-upload-", suffix=extension) as temporary:
            temporary_path = temporary.name
            temporary.write(content)
        task_id = _submit_ingestion(user_id, kb_id, temporary_path, filename)
    except BaseException:
        if temporary_path is not None:
            _remove_upload(temporary_path)
        raise
    return IngestionTaskResponse(
        status="processing", task_id=task_id, message="文档正在解析"
    )


@router.post("/ingest", response_model=IngestionTaskResponse)
async def ingest(request: DocumentIngestRequest) -> IngestionTaskResponse:
    path = Path(request.file_path).resolve()
    if not path.is_file():
        raise HTTPException(status_code=404, detail="待解析文件不存在")
    task_id = _submit_ingestion(
        request.user_id,
        request.kb_id,
        str(path),
        request.source_name or path.name,
        request.document_id,
        False,
        request.index_generation,
    )
    return IngestionTaskResponse(
        status="processing", task_id=task_id, message="文档正在解析"
    )


@router.post("/internal/ingest", response_model=IngestionResult)
async def ingest_durable(request: DocumentIngestRequest) -> IngestionResult:
    if request.task_id and (not request.document_id or request.index_generation is None):
        raise HTTPException(status_code=422, detail="持久解析任务必须携带文档 ID 和解析代；请先升级 Gateway")
    path = Path(request.file_path).resolve()
    if not path.is_file():
        raise HTTPException(status_code=404, detail="待解析文件不存在")
    report: dict = {}
    def process():
        with ingestion_task(request.user_id, request.task_id):
            return ingest_document(request.user_id, request.kb_id, str(path), request.source_name or path.name,
                                   request.document_id, report=report, index_generation=request.index_generation)
    try:
        document_id = await asyncio.get_running_loop().run_in_executor(executor, process)
    except IngestionCancelled:
        return IngestionResult(status="cancelled", document_id=request.document_id or "", chunks=0, report=report)
    except StaleGeneration as error:
        raise HTTPException(status_code=409, detail=str(error)) from error
    collection = vector_store.get_collection(request.user_id, request.kb_id)
    chunks = 0
    if collection is not None:
        chunks = report.get("chunk_count", 0)
    return IngestionResult(status=report.get("status", "done"), document_id=document_id, chunks=chunks, report=report)


@router.get("/task/{task_id}")
async def task_status(task_id: str) -> dict:
    task = get_task(task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="任务不存在或已过期")
    return task


class IndexReconciliationRequest(BaseModel):
    user_id: str = Field(min_length=1, max_length=128)
    kb_id: str = Field(min_length=1, max_length=128)
    document_id: str = Field(min_length=1, max_length=128)
    task_id: str = Field(min_length=1, max_length=128)
    expected_version: str = Field(pattern=r"^[a-f0-9]{64}$")


@router.post("/internal/reconcile-index", response_model=IngestionResult)
async def reconcile_index(request: IndexReconciliationRequest) -> IngestionResult:
    def process():
        with ingestion_task(request.user_id, request.task_id):
            return reconcile_document(request.user_id, request.kb_id, request.document_id, request.expected_version)
    report = await asyncio.get_running_loop().run_in_executor(executor, process)
    return IngestionResult(status="done", document_id=request.document_id, chunks=report["chunk_count"], report=report)


@router.get("/search", response_model=RetrieverResult)
async def search(
    query: str, user_id: str, kb_id: str, top_k: int = 5,
    document_ids: Annotated[list[str] | None, Query()] = None,
) -> RetrieverResult:
    options = {"document_ids": document_ids} if document_ids is not None else {}
    chunks = await run_in_threadpool(retrieve, user_id, kb_id, query, top_k, **options)
    return RetrieverResult(chunks=chunks, query=query)


@router.post("/quiz/generate")
async def generate_quiz(request: QuizGenerationRequest) -> dict:
    if getattr(settings, "demo_mode", False):
        raise HTTPException(status_code=503, detail={"code": "demo_mode"})
    require_cloud_processing(request.user_id)
    evidence = "\n\n".join(
        f"片段 {index + 1}：{chunk.get('content', '')[:1600]}\n来源：{json.dumps(chunk.get('metadata', {}), ensure_ascii=False)}"
        for index, chunk in enumerate(request.chunks)
    )
    prompt = f"""你是学习测验设计器。只能依据证据，为主题“{request.topic}”生成 3 道题。
前两题为 choice，最后一题为 short。干扰项必须合理但不能被证据支持。
每题必须包含 id、type、prompt、options、answer、key_points、evidence、source。
choice 的 answer 是正确选项下标字符串；short 的 key_points 是评分要点。
evidence 必须是证据原文，source 必须复制对应来源对象。只输出 JSON 数组。

证据：
{evidence}"""
    try:
        response = await llm.ainvoke([HumanMessage(content=prompt)])
    except Exception as error:
        code = "timeout" if isinstance(error, (TimeoutError, httpx.TimeoutException, APITimeoutError)) else "service_unavailable"
        logger.warning("测验模型调用失败: %s", code)
        raise HTTPException(status_code=503, detail={"code": code}) from error
    try:
        questions = _quiz_json(str(response.content))
        if not 1 <= len(questions) <= 5:
            raise ValueError("题目数量不合法")
        return {"questions": questions}
    except Exception as error:
        code = "invalid_json" if isinstance(error, json.JSONDecodeError) else "invalid_questions"
        logger.warning("测验响应校验失败: %s", code)
        raise HTTPException(status_code=503, detail={"code": code}) from error


@router.get("/admin/collections")
async def list_collections(user_id: str) -> list[dict]:
    return vector_store.get_collection_stats(user_id)


@router.get("/admin/stats")
async def global_stats() -> dict:
    return vector_store.get_total_stats()


@router.delete("/admin/collections/{kb_id}")
async def delete_collection(kb_id: str, user_id: str) -> dict:
    deleted = vector_store.delete_collection(user_id, kb_id)
    return {"deleted": deleted, "kb_id": kb_id}


@router.get("/admin/deletion-report")
async def deletion_report(user_id: str, kb_id: str | None = None, document_id: str | None = None) -> dict:
    if document_id is not None and kb_id is None:
        raise HTTPException(status_code=400, detail="document_id requires kb_id")
    return vector_store.deletion_report(user_id, kb_id, document_id)


@router.delete("/admin/documents/{document_id}")
async def delete_document(document_id: str, user_id: str, kb_id: str) -> dict:
    deleted = vector_store.delete_document(user_id, kb_id, document_id)
    return {"deleted_chunks": deleted, "document_id": document_id}


@router.delete("/internal/cancelled-documents/{document_id}")
async def cancel_document(document_id: str, user_id: str, kb_id: str) -> dict:
    deleted = vector_store.cancel_document(user_id, kb_id, document_id)
    return {"deleted_chunks": deleted, "document_id": document_id}


@router.get("/admin/documents/{document_id}/report")
async def document_report(document_id: str, user_id: str, kb_id: str) -> dict:
    chunks = vector_store.get_document_chunks(user_id, kb_id, document_id)
    pages: dict[int, dict] = {}
    chunk_types: dict[str, int] = {}
    for chunk in chunks:
        metadata = chunk.get("metadata", {})
        page = int(metadata.get("page") or metadata.get("visual_page") or 0)
        page_report = pages.setdefault(
            page,
            {
                "page": page or None,
                "chunk_count": 0,
                "chunk_types": {},
                "visual_evidence_count": 0,
                "ocr_confidence_min": None,
                "ocr_confidence_avg": None,
                "_ocr_values": [],
            },
        )
        chunk_type = str(metadata.get("chunk_type", "text"))
        chunk_types[chunk_type] = chunk_types.get(chunk_type, 0) + 1
        page_report["chunk_count"] += 1
        page_report["chunk_types"][chunk_type] = (
            page_report["chunk_types"].get(chunk_type, 0) + 1
        )
        if metadata.get("evidence_type") == "visual" or chunk_type in {
            "table",
            "image_vision",
        }:
            page_report["visual_evidence_count"] += 1
        if metadata.get("ocr_confidence") is not None:
            page_report["_ocr_values"].append(float(metadata["ocr_confidence"]))

    output_pages = []
    for page in sorted(pages):
        item = pages[page]
        values = item.pop("_ocr_values")
        if values:
            item["ocr_confidence_min"] = round(min(values), 4)
            item["ocr_confidence_avg"] = round(sum(values) / len(values), 4)
        output_pages.append(item)
    return {
        "document_id": document_id,
        "kb_id": kb_id,
        "chunk_count": len(chunks),
        "chunk_types": chunk_types,
        "pages": output_pages,
    }


@router.delete("/admin/user/{user_id}")
async def delete_user_collections(user_id: str) -> dict:
    deleted = vector_store.delete_user_collections(user_id)
    return {"status": "deleted", "user_id": user_id, "chunks": deleted}
