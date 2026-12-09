from dataclasses import replace
from io import BytesIO
import sys
from threading import Event
from types import SimpleNamespace
from unittest.mock import Mock
import zipfile

import pytest
from PIL import Image

from app.knowledge import cancellation, document_parser, vision


STOP_ERRORS = [cancellation.IngestionCancelled, cancellation.IngestionLeaseLost]


def office_document(path):
    """Use actual Office packages with three distinct, vision-sized PNGs."""
    from docx import Document
    from openpyxl import Workbook
    from openpyxl.drawing.image import Image as SheetImage
    from pptx import Presentation
    from pptx.util import Inches

    images = []
    for index in range(3):
        image = Image.effect_noise((160, 160), 100).convert("RGB")
        image.putpixel((0, 0), (index, 0, 0))
        stream = BytesIO()
        image.save(stream, format="PNG")
        image.close()
        assert stream.tell() > 10_000
        stream.seek(0)
        images.append(stream)
    if path.suffix == ".docx":
        document = Document()
        for image in images:
            document.add_picture(image)
        document.save(path)
    elif path.suffix == ".pptx":
        document = Presentation()
        for image in images:
            slide = document.slides.add_slide(document.slide_layouts[6])
            slide.shapes.add_picture(image, Inches(1), Inches(1))
        document.save(path)
    else:
        document = Workbook()
        document.active.append(["header", "evidence"])
        for index, image in enumerate(images):
            document.active.add_image(SheetImage(image), f"A{index + 2}")
        document.save(path)
        document.close()


@pytest.fixture
def multimodal(monkeypatch):
    configured = replace(
        document_parser.settings, multimodal_enabled=True, demo_mode=False,
        multimodal_max_images=3,
    )
    monkeypatch.setattr(document_parser, "settings", configured)
    monkeypatch.setattr(vision, "settings", configured)


@pytest.mark.parametrize("extension", [".docx", ".pptx", ".xlsx"])
@pytest.mark.parametrize("error_type", STOP_ERRORS)
def test_cancel_after_first_office_image_stops_reads_and_calls(
    tmp_path, monkeypatch, multimodal, extension, error_type,
):
    path = tmp_path / f"images{extension}"
    office_document(path)
    stopped = Event()
    reads = []
    archives = []
    original_read = zipfile.ZipFile.read

    def read(archive, name, *args, **kwargs):
        if "/media/" in str(name):
            reads.append(name)
            archives.append(archive)
        return original_read(archive, name, *args, **kwargs)

    def checkpoint():
        if stopped.is_set():
            raise error_type("stop after first image")

    def describe(*_):
        stopped.set()
        return "late image evidence"

    model = Mock(side_effect=describe)
    monkeypatch.setattr(zipfile.ZipFile, "read", read)
    monkeypatch.setattr(document_parser, "check_cancelled", checkpoint)
    monkeypatch.setattr(vision, "describe_image", model)
    with pytest.raises(error_type, match="stop after first image"):
        document_parser.parse_document(str(path))
    assert model.call_count == 1
    # Package libraries also read images. Count the vision pass's archive only.
    vision_archive = archives[-1]
    assert sum(archive is vision_archive for archive in archives) == 1
    assert vision_archive.fp is None
    path.rename(path.with_suffix(".released"))


@pytest.mark.parametrize("boundary", ["before_read", "before_call"])
@pytest.mark.parametrize("error_type", STOP_ERRORS)
def test_office_image_boundary_propagates_stop_and_closes_archive(
    tmp_path, monkeypatch, multimodal, boundary, error_type,
):
    path = tmp_path / "images.docx"
    office_document(path)
    reads = []
    original_read = zipfile.ZipFile.read

    def read(archive, name, *args, **kwargs):
        reads.append(archive)
        return original_read(archive, name, *args, **kwargs)

    def checkpoint():
        if boundary == "before_read" or reads:
            raise error_type("boundary stop")

    model = Mock(return_value="image evidence")
    monkeypatch.setattr(zipfile.ZipFile, "read", read)
    monkeypatch.setattr(document_parser, "check_cancelled", checkpoint)
    monkeypatch.setattr(vision, "describe_image", model)
    with pytest.raises(error_type, match="boundary stop"):
        document_parser._parse_office_images(path, path.name)
    assert len(reads) == (boundary == "before_call")
    assert all(archive.fp is None for archive in reads)
    model.assert_not_called()
    path.unlink()


@pytest.mark.parametrize("extension", [".docx", ".pptx", ".xlsx", ".csv"])
@pytest.mark.parametrize("error_type", STOP_ERRORS)
def test_text_loops_stop_at_next_record(tmp_path, monkeypatch, extension, error_type):
    path = tmp_path / f"records{extension}"
    if extension == ".docx":
        from docx import Document
        document = Document()
        for index in range(3):
            document.add_paragraph(f"record {index}")
        document.save(path)
    elif extension == ".pptx":
        from pptx import Presentation
        document = Presentation()
        for _ in range(3):
            document.slides.add_slide(document.slide_layouts[6])
        document.save(path)
    elif extension == ".xlsx":
        from openpyxl import Workbook
        document = Workbook()
        for index in range(3):
            document.active.append([f"record {index}"])
        document.save(path)
        document.close()
    else:
        path.write_text("header\nrecord 1\nrecord 2\n", encoding="utf-8")

    checks = []

    def checkpoint():
        checks.append(None)
        if len(checks) == 2:
            raise error_type("next record")

    monkeypatch.setattr(document_parser, "check_cancelled", checkpoint)
    parser = {".docx": document_parser._parse_docx,
              ".pptx": document_parser._parse_pptx,
              ".xlsx": document_parser._parse_workbook,
              ".csv": document_parser._parse_csv}[extension]
    with pytest.raises(error_type, match="next record"):
        parser(path, path.name)
    assert len(checks) == 2
    path.unlink()


@pytest.mark.parametrize("error_type", STOP_ERRORS)
@pytest.mark.parametrize("provider_error", [None, TimeoutError("provider timed out")])
def test_inflight_vision_request_has_one_bounded_attempt_and_observes_stop(
    monkeypatch, error_type, provider_error,
):
    monkeypatch.setattr(vision, "settings", replace(
        vision.settings, multimodal_enabled=True, demo_mode=False,
        dashscope_api_key="test-key",
    ))
    checkpoints = iter([None, None, error_type("stop after provider response")])
    calls = []

    class Client:
        def __init__(self, **options):
            calls.append(("options", options))

        def invoke(self, _messages):
            calls.append(("invoke", None))
            if provider_error:
                raise provider_error
            return SimpleNamespace(content="visual evidence")

    monkeypatch.setitem(sys.modules, "langchain_openai", SimpleNamespace(ChatOpenAI=Client))

    def checkpoint():
        error = next(checkpoints)
        if error:
            raise error

    monkeypatch.setattr(vision, "check_cancelled", checkpoint)
    with pytest.raises(error_type, match="stop after provider response"):
        vision.describe_image(b"synthetic image", "fixture")
    options = calls[0][1]
    assert options["timeout"] == 60
    assert options["max_retries"] == 0
    assert sum(name == "invoke" for name, _ in calls) == 1


@pytest.mark.parametrize("error_type", STOP_ERRORS)
def test_stopped_office_ingestion_removes_only_its_temporary_upload(
    tmp_path, monkeypatch, error_type,
):
    from app.api import knowledge
    from app.knowledge import task_tracker

    temporary_upload = tmp_path / "mneme-upload-fixture.docx"
    temporary_upload.write_bytes(b"temporary upload")
    unrelated = tmp_path / "preserve.docx"
    unrelated.write_bytes(b"unrelated file")
    task_id = task_tracker.create_task()
    monkeypatch.setattr(
        knowledge, "ingest_document", Mock(side_effect=error_type("cancelled")),
    )

    knowledge._run_ingestion(
        "qa-user", "qa-kb", str(temporary_upload), task_id, "fixture.docx",
    )

    assert not temporary_upload.exists()
    assert unrelated.read_bytes() == b"unrelated file"
    assert task_tracker.get_task(task_id)["status"] == "failed"
