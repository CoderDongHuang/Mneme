from pathlib import Path
import shutil

import pymupdf
import pytest
from PIL import Image, ImageDraw, ImageFont

from app.knowledge.ingestion import parse_document


def _create_layout_pdf(path: Path) -> None:
    document = pymupdf.open()
    for page_number in range(1, 4):
        page = document.new_page()
        page.insert_text((72, 40), "Mneme test material")
        page.insert_text((72, 90), f"Chapter {page_number}")
        page.insert_text((72, 130), f"Unique page content TOKEN-{page_number}")
        page.insert_text((72, 800), "Internal material")
    document.save(path)


def test_pdf_layout_removes_repeated_headers_and_footers(tmp_path):
    path = tmp_path / "layout.pdf"
    _create_layout_pdf(path)

    parsed = parse_document(str(path))
    text_documents = [
        document for document in parsed if document.metadata["chunk_type"] == "text"
    ]

    assert len(text_documents) == 3
    assert all("Mneme test material" not in document.page_content for document in text_documents)
    assert all("Internal material" not in document.page_content for document in text_documents)
    assert "TOKEN-2" in text_documents[1].page_content
    assert text_documents[1].metadata["page"] == 2
    assert text_documents[1].metadata["parser"] == "pymupdf_layout"
    region = [float(value) for value in text_documents[1].metadata["visual_region"].split(",")]
    assert len(region) == 4
    assert all(0 <= value <= 1 for value in region)
    assert region[0] < region[2] and region[1] < region[3]
    assert all(value is not None for value in text_documents[1].metadata.values())
    if "ocr_confidence" in text_documents[1].metadata:
        assert 0 <= text_documents[1].metadata["ocr_confidence"] <= 1


def test_pdf_keeps_extracted_text_when_ocr_is_unavailable(tmp_path, monkeypatch):
    from app.knowledge import document_parser
    from unittest.mock import Mock

    path = tmp_path / "ocr-fallback.pdf"
    document = pymupdf.open()
    page = document.new_page()
    page.insert_text((72, 90), "Extracted text must survive OCR failure")
    document.save(path)

    def unavailable(*args, **kwargs):
        raise FileNotFoundError("OCR runtime missing")

    monkeypatch.setattr(document_parser, "recognize_image", unavailable)
    pages = Mock()
    monkeypatch.setattr(document_parser, "OCR_PAGES", pages)

    parsed = parse_document(str(path))

    assert "Extracted text must survive" in parsed[0].page_content
    pages.labels.assert_called_once_with("unavailable")


@pytest.mark.parametrize("error_type", ["IngestionCancelled", "IngestionLeaseLost"])
def test_pdf_does_not_swallow_ocr_cancellation_or_lost_lease(tmp_path, monkeypatch, error_type):
    from app.knowledge import cancellation, document_parser

    path = tmp_path / "cancelled.pdf"
    with pymupdf.open() as document:
        document.new_page()
        document.save(path)

    error = getattr(cancellation, error_type)

    def stop(*args, **kwargs):
        raise error("stop")

    monkeypatch.setattr(document_parser, "recognize_image", stop)
    with pytest.raises(error, match="stop"):
        parse_document(str(path))


def test_native_page_margins_are_removed_when_ocr_is_used(tmp_path, monkeypatch):
    from dataclasses import replace
    from app.knowledge import document_parser
    from app.core.config import settings
    from unittest.mock import Mock

    path = tmp_path / "native-with-ocr.pdf"
    _create_layout_pdf(path)
    monkeypatch.setattr(document_parser, "settings", replace(settings, ocr_enabled=True, pdf_min_text_chars=1000))
    coordinates = {
        "text": ["Mneme"], "conf": [95], "left": [72], "top": [40],
        "width": [60], "height": [15],
    }
    recognized = iter([
        f"Mneme test material\nChapter {page}\nUnique page content TOKEN-{page}\nInternal material"
        for page in range(1, 4)
    ])
    monkeypatch.setattr(document_parser, "recognize_image", lambda *args, **kwargs: (coordinates, next(recognized)))
    pages, confidence = Mock(), Mock()
    monkeypatch.setattr(document_parser, "OCR_PAGES", pages)
    monkeypatch.setattr(document_parser, "OCR_CONFIDENCE", confidence)

    text = [doc for doc in parse_document(str(path)) if doc.metadata["chunk_type"] == "text"]
    assert len(text) == 3
    assert all("Mneme test material" not in doc.page_content and "Internal material" not in doc.page_content for doc in text)
    assert all(f"TOKEN-{page}" in doc.page_content for page, doc in enumerate(text, 1))
    assert all(doc.metadata["ocr_confidence"] == .95 for doc in text)
    assert pages.labels.call_count == 3
    pages.labels.assert_called_with("recognized")
    assert confidence.observe.call_count == 3
    confidence.observe.assert_called_with(.95)


def test_repeated_short_body_is_not_mistaken_for_page_margins(tmp_path):
    path = tmp_path / "repeated-body.pdf"
    pdf = pymupdf.open()
    for _ in range(4):
        page = pdf.new_page()
        page.insert_text((72, 200), "Repeated body SCAN-ALPHA retained for 42 months")
    pdf.save(path)
    pdf.close()
    parsed = parse_document(str(path))
    text = [doc for doc in parsed if doc.metadata["chunk_type"] == "text"]
    assert len(text) == 4
    assert all("SCAN-ALPHA" in doc.page_content for doc in text)


@pytest.mark.integration
@pytest.mark.skipif(shutil.which("tesseract") is None, reason="需要 Tesseract")
def test_scanned_pdf_uses_ocr(tmp_path):
    image_path = tmp_path / "scan.png"
    image = Image.new("RGB", (1200, 300), "white")
    draw = ImageDraw.Draw(image)
    try:
        font = ImageFont.truetype("DejaVuSans.ttf", 64)
    except OSError:
        font = ImageFont.load_default()
    draw.text((60, 100), "MNEME OCR TOKEN 7294", fill="black", font=font)
    image.save(image_path)

    pdf_path = tmp_path / "scan.pdf"
    document = pymupdf.open()
    page = document.new_page(width=1200, height=300)
    page.insert_image(page.rect, filename=str(image_path))
    document.save(pdf_path)

    parsed = parse_document(str(pdf_path))
    content = "\n".join(document.page_content for document in parsed)
    assert "MNEME" in content
    assert "7294" in content
    confidence = parsed[0].metadata.get("ocr_confidence")
    assert confidence is not None
    assert 0 <= confidence <= 1
