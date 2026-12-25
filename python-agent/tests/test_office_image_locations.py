from io import BytesIO
from dataclasses import replace
from unittest.mock import Mock

from PIL import Image

from app.knowledge import document_parser, vision
from app.knowledge.ingestion_report import build_ingestion_report
from app.knowledge.index_payload import prepare_index_payload
from app.knowledge.source_payload import citation_sources


def image_bytes(seed: int = 0) -> bytes:
    image = Image.effect_noise((160, 160), 100).convert("RGB")
    image.putpixel((0, 0), (seed, 0, 0))
    stream = BytesIO()
    image.save(stream, format="PNG")
    image.close()
    payload = stream.getvalue()
    assert len(payload) > 10_000
    return payload


def enable_vision(monkeypatch, max_images=8):
    configured = replace(
        document_parser.settings,
        multimodal_enabled=True,
        demo_mode=False,
        multimodal_max_images=max_images,
    )
    monkeypatch.setattr(document_parser, "settings", configured)
    monkeypatch.setattr(vision, "settings", configured)


def descriptions(monkeypatch, values=None):
    calls = []
    values = values or {}

    def describe(payload, label):
        calls.append((payload, label))
        return values.get(label, f"视觉描述 {len(calls)}")

    model = Mock(side_effect=describe)
    monkeypatch.setattr(vision, "describe_image", model)
    return model, calls


def test_pptx_repeated_image_keeps_each_slide_and_region(tmp_path, monkeypatch):
    from pptx import Presentation
    from pptx.util import Inches

    path = tmp_path / "repeated.pptx"
    payload = image_bytes(1)
    presentation = Presentation()
    for index in range(2):
        slide = presentation.slides.add_slide(presentation.slide_layouts[6])
        slide.shapes.add_picture(BytesIO(payload), Inches(1 + index), Inches(1))
    presentation.save(path)

    enable_vision(monkeypatch)
    model, calls = descriptions(monkeypatch)
    output = document_parser._parse_office_images(path, path.name)

    assert model.call_count == 1
    assert len(calls[0][0]) == len(payload)
    assert [item.metadata["page"] for item in output] == [1, 2]
    assert [item.metadata["visual_page"] for item in output] == [1, 2]
    assert all(item.metadata["visual_region"] for item in output)
    assert "第 1 页图片 1" in output[0].metadata["section"]
    assert "第 2 页图片 1" in output[1].metadata["section"]


def test_xlsx_images_keep_sheet_names_and_cell_anchors(tmp_path, monkeypatch):
    from openpyxl import Workbook
    from openpyxl.drawing.image import Image as SheetImage

    path = tmp_path / "sheets.xlsx"
    payload = image_bytes(2)
    workbook = Workbook()
    first = workbook.active
    first.title = "Overview"
    first.add_image(SheetImage(BytesIO(payload)), "B3")
    second = workbook.create_sheet("Details")
    second.add_image(SheetImage(BytesIO(payload)), "D5")
    workbook.save(path)
    workbook.close()

    enable_vision(monkeypatch)
    model, _ = descriptions(monkeypatch)
    output = document_parser._parse_office_images(path, path.name)

    assert model.call_count == 1
    assert [item.metadata["page"] for item in output] == [1, 2]
    assert "工作表 Overview" in output[0].metadata["section"]
    assert "B3" in output[0].metadata["section"]
    assert "工作表 Details" in output[1].metadata["section"]
    assert "D5" in output[1].metadata["section"]
    report = {}
    build_ingestion_report(output, output, "hash", "2026-12-25T00:00:00Z", report)
    second_sheet = next(page for page in report["pages"] if page["page"] == 2)
    assert "工作表 Details" in second_sheet["blocks"][0]["section"]


def test_docx_images_keep_body_node_and_placement(tmp_path, monkeypatch):
    from docx import Document

    path = tmp_path / "body.docx"
    payload = image_bytes(3)
    document = Document()
    document.add_paragraph("before")
    document.add_picture(BytesIO(payload))
    table = document.add_table(rows=1, cols=1)
    table.cell(0, 0).paragraphs[0].add_run().add_picture(BytesIO(payload))
    document.save(path)

    enable_vision(monkeypatch)
    model, _ = descriptions(monkeypatch)
    output = document_parser._parse_office_images(path, path.name)

    assert model.call_count == 1
    assert len(output) == 2
    assert "正文段落 2" in output[0].metadata["section"]
    assert "inline" in output[0].metadata["section"]
    assert "表格 1" in output[1].metadata["section"]
    assert output[0].metadata.get("page") is None
    assert output[1].metadata.get("page") is None


def test_office_image_location_metadata_survives_index_payload(tmp_path, monkeypatch):
    from pptx import Presentation
    from pptx.util import Inches

    path = tmp_path / "payload.pptx"
    presentation = Presentation()
    slide = presentation.slides.add_slide(presentation.slide_layouts[6])
    slide.shapes.add_picture(BytesIO(image_bytes(4)), Inches(1), Inches(1))
    presentation.save(path)

    enable_vision(monkeypatch)
    descriptions(monkeypatch)
    chunks = document_parser._parse_office_images(path, path.name)
    payload = prepare_index_payload(
        chunks, "doc-1", 4, path.name, "a" * 64, "2026-12-10T00:00:00Z"
    )

    metadata = payload.metadatas[0]
    assert metadata["page"] == 1
    assert "第 1 页图片 1" in metadata["section"]
    assert metadata["visual_page"] == 1
    assert metadata["visual_region"]
    source = citation_sources(payload.indexed_chunks)[0]
    assert source.page == 1
    assert "第 1 页图片 1" in source.section


def test_missing_office_relationship_exposes_location_boundary(tmp_path, monkeypatch):
    import zipfile

    path = tmp_path / "broken.docx"
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("word/media/image1.png", image_bytes(5))

    enable_vision(monkeypatch)
    model, _ = descriptions(monkeypatch)
    output = document_parser._parse_office_images(path, path.name)

    assert model.call_count == 1
    assert "位置未解析" in output[0].metadata["section"]
    assert output[0].metadata["parse_warning"]["code"] == "office_image_location_unresolved"

