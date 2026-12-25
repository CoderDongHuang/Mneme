"""Structured document parsing, independent of indexing and publication."""

import csv
import hashlib
import math
import posixpath
from decimal import Decimal, InvalidOperation
import xml.etree.ElementTree as ET
import zipfile
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path
from typing import Iterable

from langchain_core.documents import Document

from app.core.config import settings
from app.core.logging import setup_logger
from app.core.metrics import OCR_PAGES, OCR_CONFIDENCE
from app.knowledge.cancellation import check_cancelled, IngestionCancelled, IngestionLeaseLost
from app.knowledge.ocr import recognize_image

logger = setup_logger("ingestion")
PARSER_VERSION = "mneme-structured-v8"
TABLE_CHUNK_MAX_CHARS = 1200
TABLE_CHUNK_MAX_ROWS = 50
SUPPORTED_EXTENSIONS = {
    ".pdf",
    ".docx",
    ".pptx",
    ".xlsx",
    ".xlsm",
    ".csv",
    ".md",
    ".markdown",
    ".txt",
    ".html",
    ".htm",
}


class _TextHTMLParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []

    def handle_data(self, data: str) -> None:
        text = data.strip()
        if text:
            self.parts.append(text)


def _document(content: str, source: str, **metadata: object) -> Document:
    clean_metadata = {key: value for key, value in metadata.items() if value is not None}
    return Document(page_content=content, metadata={"source": source, **clean_metadata})


def _region(x0: float, y0: float, x1: float, y1: float, width: float, height: float) -> str:
    if width <= 0 or height <= 0:
        return ""
    values = (
        max(0.0, min(1.0, x0 / width)),
        max(0.0, min(1.0, y0 / height)),
        max(0.0, min(1.0, x1 / width)),
        max(0.0, min(1.0, y1 / height)),
    )
    return ",".join(f"{value:.4f}" for value in values)


def _parse_pdf(path: Path, source: str) -> list[Document]:
    import pymupdf

    pdf = pymupdf.open(str(path))
    documents: list[Document] = []
    page_lines: list[list[str]] = []
    page_blocks: list[list[tuple[float, float, float, float, str]]] = []
    page_sizes: list[tuple[float, float]] = []
    page_ocr_confidences: list[float | None] = []
    page_images: list[tuple[int, bytes]] = []
    warnings: list[dict] = []

    try:
        for page_index, page in enumerate(pdf, start=1):
            check_cancelled()
            blocks = sorted(
                page.get_text("blocks"),
                key=lambda block: (round(float(block[1]) / 12), float(block[0])),
            )
            page_blocks.append([
                (float(block[0]), float(block[1]), float(block[2]), float(block[3]), str(block[4]))
                for block in blocks
                if str(block[4]).strip()
            ])
            page_sizes.append((float(page.rect.width), float(page.rect.height)))
            lines = [
                line.strip()
                for block in blocks
                for line in str(block[4]).splitlines()
                if line.strip()
            ]
            text = "\n".join(lines).strip()
            ocr_confidence = None
            ocr_regions = []

            if len(text) < settings.pdf_min_text_chars and settings.ocr_enabled:
                try:
                    from PIL import Image

                    pixmap = page.get_pixmap(matrix=pymupdf.Matrix(2, 2), alpha=False)
                    image = Image.frombytes(
                        "RGB", [pixmap.width, pixmap.height], pixmap.samples
                    )
                    with image:
                        ocr_data, ocr_text = recognize_image(
                            image, settings.ocr_languages, settings.ocr_timeout_seconds
                        )
                    confidence_values = [
                        float(value) for value in ocr_data.get("conf", [])
                        if str(value).strip() not in {"", "-1"} and float(value) >= 0
                    ]
                    ocr_confidence = round(sum(confidence_values) / len(confidence_values) / 100, 4) if confidence_values else None
                    if ocr_confidence is not None:
                        OCR_CONFIDENCE.observe(ocr_confidence)
                    for index, word in enumerate(ocr_data.get("text", [])):
                        confidence = float(ocr_data["conf"][index])
                        if not str(word).strip() or confidence < 0:
                            continue
                        left, top = ocr_data["left"][index], ocr_data["top"][index]
                        ocr_regions.append({"text": str(word), "confidence": round(confidence / 100, 4),
                                            "region": _region(left, top, left + ocr_data["width"][index],
                                                              top + ocr_data["height"][index], image.width, image.height)})
                    if ocr_text:
                        text = ocr_text
                        lines = [
                            line.strip() for line in text.splitlines() if line.strip()
                        ]
                    OCR_PAGES.labels("recognized" if ocr_text else "empty").inc()
                except (IngestionCancelled, IngestionLeaseLost):
                    raise
                except (ImportError, OSError, RuntimeError) as error:
                    OCR_PAGES.labels("unavailable").inc()
                    warnings.append({"page": page_index, "code": "ocr_unavailable"})
                    logger.warning(
                        "PDF 第 %s 页 OCR 不可用，保留已提取文本: %s",
                        page_index,
                        error,
                    )
            if not text:
                warnings.append({"page": page_index, "code": "no_text"})
            if ocr_confidence is not None and ocr_confidence < 0.6:
                warnings.append({"page": page_index, "code": "low_ocr_confidence"})
            page_lines.append(lines)
            page_ocr_confidences.append(ocr_confidence)
            documents.append(_document("", source, chunk_type="page_preview", page_preview={
                "page": page_index, "text": text, "ocr_regions": ocr_regions,
                "width": float(page.rect.width), "height": float(page.rect.height),
                "has_text_layer": bool(blocks), "ocr_confidence_avg": ocr_confidence,
            }))

            if (
                settings.multimodal_enabled and not settings.demo_mode
                and len(page_images) < settings.multimodal_max_images
                and (page.get_images(full=True) or page.get_drawings())
            ):
                rendered = page.get_pixmap(matrix=pymupdf.Matrix(1.5, 1.5), alpha=False)
                page_images.append((page_index, rendered.tobytes("png")))

    finally:
        pdf.close()

    edge_lines: Counter[str] = Counter()
    for blocks, (_, height) in zip(page_blocks, page_sizes):
        # A short page's first/last lines can be its entire body. Only remove
        # repeated text physically inside a margin. Short native-text pages may
        # also use OCR; their original blocks still provide valid coordinates.
        # Scanned pages have no native text blocks and cannot enter this set.
        candidates = {
            line.strip()
            for _, y0, _, y1, content in blocks
            if y1 <= height * 0.1 or y0 >= height * 0.9
            for line in content.splitlines()
            if 2 <= len(line.strip()) <= 160
        }
        edge_lines.update(candidates)
    repeated = {
        line
        for line, count in edge_lines.items()
        if len(page_lines) >= 3 and count >= max(3, len(page_lines) // 2)
    }

    for page_index, lines in enumerate(page_lines, start=1):
        text = "\n".join(line for line in lines if line not in repeated).strip()
        if not text and lines:
            text = "\n".join(lines).strip()
        if text:
            width, height = page_sizes[page_index - 1]
            retained = [
                block for block in page_blocks[page_index - 1]
                if any(line.strip() and line.strip() not in repeated for line in block[4].splitlines())
            ]
            visual_region = "0.0000,0.0000,1.0000,1.0000"
            if retained and page_ocr_confidences[page_index - 1] is None:
                visual_region = _region(
                    min(block[0] for block in retained), min(block[1] for block in retained),
                    max(block[2] for block in retained), max(block[3] for block in retained),
                    width, height,
                )
            documents.append(
                _document(
                    text,
                    source,
                    page=page_index,
                    chunk_type="text",
                    parser="pymupdf_layout",
                    ocr_confidence=page_ocr_confidences[page_index - 1],
                    visual_page=page_index,
                    visual_region=visual_region,
                )
            )

    try:
        import pdfplumber

        with pdfplumber.open(str(path)) as pdf:
            for page_index, page in enumerate(pdf.pages, start=1):
                check_cancelled()
                for table_index, table in enumerate(
                    page.find_tables() or [], start=1
                ):
                    rows = [
                        " | ".join("" if cell is None else str(cell) for cell in row)
                        for row in table.extract()
                    ]
                    content = "\n".join(rows).strip()
                    if content:
                        documents.append(
                            _document(
                                content,
                                source,
                                page=page_index,
                                chunk_type="table",
                                section=f"第 {page_index} 页表格 {table_index}",
                                parser="pdfplumber_table",
                                evidence_type="visual",
                                visual_page=page_index,
                                visual_region=_region(*table.bbox, page.width, page.height),
                            )
                        )
    except ImportError:
        warnings.append({"page": 0, "code": "table_parser_unavailable"})
        logger.info("未安装 pdfplumber，PDF 表格将按普通文本处理")
    except IngestionCancelled:
        raise
    except Exception as error:
        warnings.append({"page": 0, "code": "table_parse_failed"})
        logger.warning("PDF 表格解析失败，继续使用文本结果: %s", error)

    if page_images:
        from app.knowledge.vision import describe_image

        for image_index, (page_index, image_bytes) in enumerate(page_images, start=1):
            check_cancelled()
            try:
                description = describe_image(
                    image_bytes, f"{source} 第 {page_index} 页图片 {image_index}"
                )
                if description:
                    documents.append(
                        _document(
                            description,
                            source,
                            page=page_index,
                            section=f"第 {page_index} 页图片 {image_index}",
                            chunk_type="image_vision",
                            parser=settings.multimodal_model,
                            evidence_type="visual",
                            visual_page=page_index,
                            visual_region="0.0000,0.0000,1.0000,1.0000",
                        )
                    )
            except IngestionCancelled:
                raise
            except Exception as error:
                warnings.append({"page": page_index, "code": "vision_parse_failed"})
                logger.warning("多模态图片解析失败，保留其他解析结果: %s", error)
    # Empty sentinels carry diagnostics without becoming searchable evidence.
    for warning in warnings:
        documents.append(_document("", source, chunk_type="diagnostic", parse_warning=warning))
    return sorted(documents, key=lambda item: not bool(item.page_content))


def _docx_table_text(table) -> str:
    from docx.text.paragraph import Paragraph

    rows = []
    for row in table.rows:
        check_cancelled()
        cells = []
        for cell in row.cells:
            check_cancelled()
            parts = []
            for block in cell.iter_inner_content():
                check_cancelled()
                text = (
                    block.text.strip()
                    if isinstance(block, Paragraph)
                    else _docx_table_text(block)
                )
                if text:
                    parts.append(text)
            cells.append("\n".join(parts))
        rows.append(" | ".join(cells))
    return "\n".join(rows)


def _parse_docx(path: Path, source: str) -> list[Document]:
    from docx import Document as DocxDocument
    from docx.table import Table

    docx = DocxDocument(str(path))
    output: list[Document] = []
    section = ""
    table_index = 0
    for block in docx.iter_inner_content():
        check_cancelled()
        if isinstance(block, Table):
            table_index += 1
            output.append(_document(
                _docx_table_text(block), source,
                section=section or f"表格 {table_index}", chunk_type="table",
            ))
            continue
        text = block.text.strip()
        if not text:
            continue
        style = block.style.name.lower() if block.style else ""
        chunk_type = "title" if "heading" in style or "标题" in style else "text"
        if chunk_type == "title":
            section = text
        output.append(_document(text, source, section=section, chunk_type=chunk_type))
    return output


def _pptx_rotate_point(x, y, left, top, width, height, rotation, flip_h, flip_v):
    center_x, center_y = left + width / 2, top + height / 2
    dx, dy = x - center_x, y - center_y
    if flip_h:
        dx = -dx
    if flip_v:
        dy = -dy
    angle = math.radians(rotation)
    return (
        center_x + dx * math.cos(angle) - dy * math.sin(angle),
        center_y + dx * math.sin(angle) + dy * math.cos(angle),
    )


def _pptx_shape_region(shape, groups, slide_width, slide_height):
    # DrawingML children use group-local coordinates. Apply inner transforms first.
    transform = shape._element.find(".//{http://schemas.openxmlformats.org/drawingml/2006/main}xfrm")
    flip_h = transform is not None and transform.get("flipH") in {"1", "true"}
    flip_v = transform is not None and transform.get("flipV") in {"1", "true"}
    corners = [
        _pptx_rotate_point(
            x, y, shape.left, shape.top, shape.width, shape.height,
            shape.rotation, flip_h, flip_v,
        )
        for x, y in (
            (shape.left, shape.top), (shape.left + shape.width, shape.top),
            (shape.left, shape.top + shape.height),
            (shape.left + shape.width, shape.top + shape.height),
        )
    ]
    for group in reversed(groups):
        transform = group._element.grpSpPr.xfrm
        child_offset, child_extent = transform.chOff, transform.chExt
        corners = [
            _pptx_rotate_point(
                group.left + (x - child_offset.x) * group.width / child_extent.cx,
                group.top + (y - child_offset.y) * group.height / child_extent.cy,
                group.left, group.top, group.width, group.height,
                group.rotation, transform.flipH, transform.flipV,
            )
            for x, y in corners
        ]
    return _region(
        min(x for x, _ in corners), min(y for _, y in corners),
        max(x for x, _ in corners), max(y for _, y in corners),
        slide_width, slide_height,
    )


def _iter_pptx_shapes(shapes, groups=()):
    from pptx.enum.shapes import MSO_SHAPE_TYPE

    for shape in shapes:
        check_cancelled()
        if shape.shape_type == MSO_SHAPE_TYPE.GROUP:
            yield from _iter_pptx_shapes(shape.shapes, (*groups, shape))
        else:
            yield shape, groups


def _parse_pptx(path: Path, source: str) -> list[Document]:
    from pptx import Presentation

    presentation = Presentation(str(path))
    output: list[Document] = []
    for slide_index, slide in enumerate(presentation.slides, start=1):
        check_cancelled()
        title_shape = slide.shapes.title
        title = title_shape.text.strip() if title_shape else f"第 {slide_index} 页"
        output.append(_document(
            title, source, page=slide_index, section=title, chunk_type="title",
        ))
        warnings = []
        for shape, groups in _iter_pptx_shapes(slide.shapes):
            check_cancelled()
            invalid_group = any(
                group._element.grpSpPr.xfrm is None
                or group._element.grpSpPr.xfrm.chOff is None
                or group._element.grpSpPr.xfrm.chExt is None
                or group._element.grpSpPr.xfrm.chExt.cx <= 0
                or group._element.grpSpPr.xfrm.chExt.cy <= 0
                for group in groups
            )
            if invalid_group:
                warnings.append({"page": slide_index, "code": "pptx_group_transform_invalid"})
            if getattr(shape, "has_table", False):
                rows = []
                for row in shape.table.rows:
                    check_cancelled()
                    rows.append(" | ".join(cell.text.strip() for cell in row.cells))
                text, chunk_type = "\n".join(rows), "table"
            elif getattr(shape, "has_text_frame", False):
                if title_shape is not None and shape.shape_id == title_shape.shape_id:
                    continue
                text, chunk_type = shape.text.strip(), "text"
            else:
                if getattr(shape, "has_chart", False):
                    warnings.append({"page": slide_index, "code": "pptx_chart_unsupported"})
                for graphic_data in shape._element.iter("{http://schemas.openxmlformats.org/drawingml/2006/main}graphicData"):
                    uri = graphic_data.get("uri", "")
                    if uri.endswith("/diagram"):
                        warnings.append({"page": slide_index, "code": "pptx_smartart_unsupported"})
                continue
            if text:
                output.append(_document(
                    text, source, page=slide_index, section=title, chunk_type=chunk_type,
                    evidence_type="visual", visual_page=slide_index,
                    visual_region="" if invalid_group else _pptx_shape_region(
                        shape, groups, presentation.slide_width, presentation.slide_height,
                    ),
                ))
        if slide.has_notes_slide and slide.notes_slide.notes_text_frame is not None:
            if slide.notes_slide.notes_text_frame.text.strip():
                warnings.append({"page": slide_index, "code": "pptx_notes_unsupported"})
        if warnings:
            output.append(_document(
                "", source, chunk_type="diagnostic", parse_warnings=warnings,
            ))
    return output


def _table_documents(
    rows: Iterable[tuple[int, int, int, str]],
    source: str,
    section: str,
    header: tuple[int, int, int, str] | None,
) -> list[Document]:
    """Build bounded table documents while retaining source row coordinates."""
    if not rows and header is None:
        return []

    header_text = header[3] if header else ""
    output: list[Document] = []
    batch: list[tuple[int, int, int, str]] = []

    if len(header_text) + 2 > TABLE_CHUNK_MAX_CHARS:
        fragment_size = TABLE_CHUNK_MAX_CHARS
        for fragment_index, start in enumerate(range(0, len(header_text), fragment_size)):
            output.append(
                _document(
                    header_text[start : start + fragment_size],
                    source,
                    section=section,
                    chunk_type="table",
                    source_row_start=header[0],
                    source_row_end=header[0],
                    source_line_start=header[1],
                    source_line_end=header[2],
                    header_row=header[0],
                    header_fragment=fragment_index,
                )
            )
        header_text = ""

    def emit(
        records: list[tuple[int, int, int, str]], *, include_header: bool = True
    ) -> None:
        content_rows = ([header_text] if include_header and header_text else [])
        content_rows.extend(text for _, _, _, text in records)
        if not content_rows:
            return
        metadata = {
            "section": section,
            "chunk_type": "table",
            "source_row_start": records[0][0] if records else header[0],
            "source_row_end": records[-1][0] if records else header[0],
            "source_line_start": records[0][1] if records else header[1],
            "source_line_end": records[-1][2] if records else header[2],
        }
        if header:
            metadata["header_row"] = header[0]
        output.append(_document("\n".join(content_rows), source, **metadata))

    header_cost = len(header_text) + (1 if header_text else 0)
    processed_rows = False
    for row_number, line_start, line_end, row_text in rows:
        processed_rows = True
        row_cost = len(row_text) + (1 if batch or header_text else 0)
        if batch and (
            len(batch) >= TABLE_CHUNK_MAX_ROWS
            or header_cost + sum(len(item[3]) + 1 for item in batch) + row_cost
            > TABLE_CHUNK_MAX_CHARS
        ):
            emit(batch)
            batch = []

        available = TABLE_CHUNK_MAX_CHARS - header_cost - (1 if header_text else 0)
        if len(row_text) > available:
            if batch:
                emit(batch)
                batch = []
            # Keep oversized records complete and traceable by splitting only their
            # rendered text. Every fragment retains the original source row.
            fragment_size = max(1, TABLE_CHUNK_MAX_CHARS - header_cost - 1)
            fragments = [row_text[index : index + fragment_size]
                         for index in range(0, len(row_text), fragment_size)]
            for fragment_index, fragment in enumerate(fragments):
                emit(
                    [(row_number, line_start, line_end, fragment)],
                    include_header=fragment_index == 0,
                )
            continue

        batch.append((row_number, line_start, line_end, row_text))

    if batch:
        emit(batch)
    elif header and not processed_rows:
        emit([], include_header=True)
    return output


def _iter_formula_cache_rows(archive, worksheet_path: str):
    """Yield formula cache values one worksheet row at a time."""
    with archive.open(worksheet_path) as worksheet_xml:
        events = ET.iterparse(worksheet_xml, events=("start", "end"))
        _, root = next(events)
        for event, element in events:
            if event != "end" or not element.tag.endswith("}row"):
                continue
            row_number = int(element.attrib.get("r", "0"))
            formulas = {}
            for cell in element:
                if not cell.tag.endswith("}c"):
                    continue
                formula = next(
                    (child for child in cell if child.tag.endswith("}f")), None
                )
                if formula is None:
                    continue
                value = next(
                    (child for child in cell if child.tag.endswith("}v")), None
                )
                formulas[cell.attrib["r"]] = {
                    "has_cached_value": value is not None and (
                        value.text is not None or cell.attrib.get("t") == "str"
                    ),
                    "cached_value": "" if value is None else value.text or "",
                    "cached_type": cell.attrib.get("t", "n"),
                }
            yield row_number, formulas
            element.clear()
            root.clear()


def _formula_expression(value) -> str:
    expression = getattr(value, "text", value)
    expression = str(expression)
    return expression if expression.startswith("=") else f"={expression}"


def _parse_workbook(path: Path, source: str) -> list[Document]:
    from openpyxl import load_workbook

    workbook = load_workbook(str(path), read_only=True, data_only=False)
    output: list[Document] = []
    formula_count = 0
    formula_warnings = {}
    try:
        for sheet in workbook.worksheets:
            check_cancelled()
            cache_rows = _iter_formula_cache_rows(
                workbook._archive, sheet._worksheet_path
            )
            cache_row = next(cache_rows, None)
            row_iterator = sheet.iter_rows(values_only=False)
            sheet_rows = enumerate(row_iterator, start=1)
            try:
                def render_row(row_number, row):
                    nonlocal cache_row, formula_count
                    while cache_row is not None and cache_row[0] < row_number:
                        cache_row = next(cache_rows, None)
                    cached_formulas = (
                        cache_row[1]
                        if cache_row is not None and cache_row[0] == row_number
                        else {}
                    )
                    values = []
                    for cell in row:
                        value = cell.value
                        if cell.data_type != "f":
                            values.append("" if value is None else str(value))
                            continue

                        formula_count += 1
                        formula_text = _formula_expression(cell.value)
                        cache = cached_formulas.get(cell.coordinate, {})
                        if not cache.get("has_cached_value", False):
                            values.append(
                                f"{cell.coordinate} {formula_text} [无缓存结果]"
                            )
                            code = "formula_cache_missing"
                        else:
                            cached_value = cache["cached_value"]
                            raw_cached_value = cached_value
                            if cache["cached_type"] == "b" and cached_value in {"0", "1"}:
                                cached_value = "TRUE" if cached_value == "1" else "FALSE"
                            values.append(
                                f"{cell.coordinate} {formula_text} [缓存值: {cached_value}]"
                            )
                            code = None
                            if cache["cached_type"] == "e":
                                code = "formula_cache_error"
                            elif cache["cached_type"] == "n":
                                try:
                                    numeric_value = Decimal(cached_value)
                                except InvalidOperation:
                                    code = "formula_cache_invalid"
                                else:
                                    if not numeric_value.is_finite():
                                        code = "formula_cache_invalid"
                            elif cache["cached_type"] == "b" and raw_cached_value not in {"0", "1"}:
                                code = "formula_cache_invalid"
                        if code:
                            warning = formula_warnings.setdefault(
                                code, {"count": 0, "examples": []}
                            )
                            warning["count"] += 1
                            if len(warning["examples"]) < 10:
                                warning["examples"].append({
                                    "sheet": sheet.title,
                                    "cell": cell.coordinate,
                                    "formula": formula_text[:300],
                                    "formula_truncated": len(formula_text) > 300,
                                })
                    return values

                def table_rows():
                    for row_number, row in sheet_rows:
                        check_cancelled()
                        values = render_row(row_number, row)
                        if any(values):
                            yield row_number, row_number, row_number, " | ".join(values)

                rows = table_rows()
                first_row = next(rows, None)
                if first_row is None:
                    continue
                output.extend(_table_documents(rows, source, sheet.title, first_row))
            finally:
                row_iterator.close()
                cache_rows.close()
    finally:
        workbook.close()
    if output:
        output[0].metadata["formula_calculation"] = "cached_values_only"
        output[0].metadata["formula_count"] = formula_count
        output[0].metadata["parse_warnings"] = [
            {
                "page": 0,
                "code": code,
                **details,
                "examples_truncated": details["count"] > len(details["examples"]),
            }
            for code, details in formula_warnings.items()
        ]
    return output


def _parse_csv(path: Path, source: str) -> list[Document]:
    with path.open("r", encoding="utf-8-sig", newline="") as file:
        reader = csv.reader(file)
        try:
            header_values = next(reader)
        except StopIteration:
            return []
        header_end_line = reader.line_num
        header = (1, 1, header_end_line, " | ".join(header_values))

        def table_rows() -> Iterable[tuple[int, int, int, str]]:
            previous_physical_line = header_end_line
            for logical_record, row in enumerate(reader, start=2):
                check_cancelled()
                end_line = reader.line_num
                start_line = previous_physical_line + 1
                previous_physical_line = end_line
                normalized = [value.replace("\r\n", "\n").replace("\r", "\n") for value in row]
                yield logical_record, start_line, end_line, " | ".join(normalized)

        documents = _table_documents(table_rows(), source, path.stem, header)
    for document in documents:
        logical_start = document.metadata["source_row_start"]
        logical_end = document.metadata["source_row_end"]
        document.metadata["source_record_start"] = logical_start
        document.metadata["source_record_end"] = logical_end
    return documents


def _parse_plain(path: Path, source: str) -> list[Document]:
    content = path.read_text(encoding="utf-8-sig", errors="replace")
    if path.suffix.lower() in {".html", ".htm"}:
        parser = _TextHTMLParser()
        parser.feed(content)
        content = "\n\n".join(parser.parts)
    return [_document(content, source, section=path.stem, chunk_type="text")]


_OOXML_REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
_OOXML_REL_NS_STRICT = "http://purl.oclc.org/ooxml/package/relationships"
_OOXML_R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
_OOXML_R_NS_STRICT = "http://purl.oclc.org/ooxml/officeDocument/relationships"
_OOXML_A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
_OOXML_S_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
_OOXML_W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
_OOXML_WP_NS = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
_OOXML_XDR_NS = "http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing"


def _archive_xml(archive: zipfile.ZipFile, name: str):
    with archive.open(name) as stream:
        return ET.parse(stream).getroot()


def _relationship_target(rels_path: str, target: str) -> str:
    if target.startswith("/"):
        return posixpath.normpath(target.lstrip("/"))
    source_path = rels_path.replace("/_rels/", "/")
    return posixpath.normpath(
        posixpath.join(posixpath.dirname(source_path), target)
    )


def _archive_relationships(archive: zipfile.ZipFile, rels_path: str) -> dict[str, str]:
    if rels_path not in archive.namelist():
        return {}
    root = _archive_xml(archive, rels_path)
    relationships = {}
    for relationship in root:
        if relationship.tag.rsplit("}", 1)[-1] != "Relationship":
            continue
        if relationship.attrib.get("TargetMode", "").lower() == "external":
            continue
        relation_id = relationship.attrib.get("Id")
        target = relationship.attrib.get("Target")
        if relation_id and target:
            relationships[relation_id] = _relationship_target(rels_path, target)
    return relationships


def _pptx_image_locations(path: Path) -> list[dict]:
    from pptx import Presentation
    from pptx.enum.shapes import MSO_SHAPE_TYPE

    presentation = Presentation(str(path))
    locations = []
    for slide_index, slide in enumerate(presentation.slides, start=1):
        check_cancelled()
        title_shape = slide.shapes.title
        title = title_shape.text.strip() if title_shape else f"第 {slide_index} 页"
        image_index = 0
        for shape, groups in _iter_pptx_shapes(slide.shapes):
            check_cancelled()
            if shape.shape_type != MSO_SHAPE_TYPE.PICTURE:
                continue
            image_index += 1
            blip = shape._element.find(f".//{{{_OOXML_A_NS}}}blip")
            relation_id = None if blip is None else (
                blip.get(f"{{{_OOXML_R_NS}}}embed")
                or blip.get(f"{{{_OOXML_R_NS_STRICT}}}embed")
            )
            media_path = None
            if relation_id:
                relation = slide.part.rels.get(relation_id)
                target_part = getattr(relation, "target_part", None)
                if target_part is not None:
                    media_path = str(target_part.partname).lstrip("/")
            invalid_group = any(
                group._element.grpSpPr.xfrm is None
                or group._element.grpSpPr.xfrm.chOff is None
                or group._element.grpSpPr.xfrm.chExt is None
                or group._element.grpSpPr.xfrm.chExt.cx <= 0
                or group._element.grpSpPr.xfrm.chExt.cy <= 0
                for group in groups
            )
            locations.append({
                "media": media_path,
                "page": slide_index,
                "visual_page": slide_index,
                "visual_region": "" if invalid_group else _pptx_shape_region(
                    shape, groups, presentation.slide_width, presentation.slide_height,
                ),
                "section": f"第 {slide_index} 页图片 {image_index}（{title}）",
                "label": f"第 {slide_index} 页图片 {image_index}（{title}）",
            })
    return locations


def _xml_child_text(element, namespace: str, local_name: str) -> str | None:
    child = element.find(f"{{{namespace}}}{local_name}")
    return None if child is None else child.text


def _xlsx_anchor_label(anchor) -> str:
    start = anchor.find(f"{{{_OOXML_XDR_NS}}}from")
    if start is None:
        return "绝对位置（无法映射单元格）"

    def cell(node) -> str | None:
        column = _xml_child_text(node, _OOXML_XDR_NS, "col")
        row = _xml_child_text(node, _OOXML_XDR_NS, "row")
        if column is None or row is None:
            return None
        column_number = int(column) + 1
        letters = ""
        while column_number:
            column_number, remainder = divmod(column_number - 1, 26)
            letters = chr(65 + remainder) + letters
        return f"{letters}{int(row) + 1}"

    start_cell = cell(start)
    end = anchor.find(f"{{{_OOXML_XDR_NS}}}to")
    end_cell = cell(end) if end is not None else None
    if not start_cell:
        return "位置未解析"
    return f"{start_cell}:{end_cell}" if end_cell and end_cell != start_cell else start_cell


def _xlsx_image_locations(archive: zipfile.ZipFile) -> list[dict]:
    names = set(archive.namelist())
    workbook_path = "xl/workbook.xml"
    if workbook_path not in names:
        return []
    workbook = _archive_xml(archive, workbook_path)
    workbook_rels = _archive_relationships(archive, "xl/_rels/workbook.xml.rels")
    locations = []
    for sheet_index, sheet in enumerate(
        workbook.findall(f".//{{{_OOXML_S_NS}}}sheet"),
        start=1,
    ):
        check_cancelled()
        relation_id = sheet.get(f"{{{_OOXML_R_NS}}}id") or sheet.get(
            f"{{{_OOXML_R_NS_STRICT}}}id"
        )
        worksheet_path = workbook_rels.get(relation_id or "")
        sheet_name = sheet.attrib.get("name", f"工作表 {sheet_index}")
        if not worksheet_path:
            continue
        worksheet = _archive_xml(archive, worksheet_path)
        worksheet_rels_path = posixpath.join(
            posixpath.dirname(worksheet_path), "_rels", f"{posixpath.basename(worksheet_path)}.rels"
        )
        worksheet_rels = _archive_relationships(archive, worksheet_rels_path)
        image_index = 0
        for drawing in worksheet.findall(f".//{{{_OOXML_S_NS}}}drawing"):
            drawing_relation_id = drawing.get(f"{{{_OOXML_R_NS}}}id") or drawing.get(
                f"{{{_OOXML_R_NS_STRICT}}}id"
            )
            drawing_path = worksheet_rels.get(drawing_relation_id or "")
            if not drawing_path or drawing_path not in names:
                continue
            drawing_root = _archive_xml(archive, drawing_path)
            drawing_rels_path = posixpath.join(
                posixpath.dirname(drawing_path), "_rels", f"{posixpath.basename(drawing_path)}.rels"
            )
            drawing_rels = _archive_relationships(archive, drawing_rels_path)
            for anchor in drawing_root:
                check_cancelled()
                if not anchor.tag.endswith("Anchor"):
                    continue
                for picture in anchor.findall(f".//{{{_OOXML_XDR_NS}}}pic"):
                    blip = picture.find(f".//{{{_OOXML_A_NS}}}blip")
                    relation_id = None if blip is None else (
                        blip.get(f"{{{_OOXML_R_NS}}}embed")
                        or blip.get(f"{{{_OOXML_R_NS_STRICT}}}embed")
                    )
                    image_index += 1
                    media_path = drawing_rels.get(relation_id or "")
                    anchor_label = _xlsx_anchor_label(anchor)
                    locations.append({
                        "media": media_path,
                        "page": sheet_index,
                        "visual_page": sheet_index,
                        "visual_region": "",
                        "section": f"工作表 {sheet_name} 图片 {image_index}（{anchor_label}）",
                        "label": f"{sheet_name} 图片 {image_index}（{anchor_label}）",
                    })
    return locations


def _docx_image_locations(archive: zipfile.ZipFile) -> list[dict]:
    document_path = "word/document.xml"
    if document_path not in archive.namelist():
        return []
    root = _archive_xml(archive, document_path)
    relationships = _archive_relationships(archive, "word/_rels/document.xml.rels")
    body = root.find(f".//{{{_OOXML_W_NS}}}body")
    if body is None:
        return []
    locations = []
    paragraph_index = 0
    table_index = 0
    for block_index, block in enumerate(list(body), start=1):
        check_cancelled()
        kind = block.tag.rsplit("}", 1)[-1]
        if kind == "p":
            paragraph_index += 1
            block_label = f"正文段落 {paragraph_index}"
        elif kind == "tbl":
            table_index += 1
            block_label = f"表格 {table_index}"
        else:
            block_label = f"正文节点 {block_index}"
        drawings = block.findall(f".//{{{_OOXML_W_NS}}}drawing")
        for image_index, drawing in enumerate(drawings, start=1):
            blip = drawing.find(f".//{{{_OOXML_A_NS}}}blip")
            relation_id = None if blip is None else (
                blip.get(f"{{{_OOXML_R_NS}}}embed")
                or blip.get(f"{{{_OOXML_R_NS_STRICT}}}embed")
            )
            media_path = relationships.get(relation_id or "")
            placement = "inline" if drawing.find(f".//{{{_OOXML_WP_NS}}}inline") is not None else "anchor"
            section = f"{block_label} 图片 {image_index}（{placement}，无稳定分页）"
            locations.append({
                "media": media_path,
                "page": block_index,
                "visual_page": block_index,
                "visual_region": "",
                "section": section,
                "label": section,
            })
    return locations


def _office_image_locations(path: Path, archive: zipfile.ZipFile) -> list[dict]:
    extension = path.suffix.lower()
    try:
        if extension == ".pptx":
            return _pptx_image_locations(path)
        if extension in {".xlsx", ".xlsm"}:
            return _xlsx_image_locations(archive)
        if extension == ".docx":
            return _docx_image_locations(archive)
    except (ET.ParseError, KeyError, IndexError, ValueError, AttributeError) as error:
        logger.warning("Office 图片位置关系读取失败: %s", error)
    return []


def _parse_office_images(path: Path, source: str) -> list[Document]:
    if not settings.multimodal_enabled or settings.demo_mode:
        return []
    from app.knowledge.vision import describe_image

    output: list[Document] = []
    try:
        with zipfile.ZipFile(path) as archive:
            media = [
                name
                for name in archive.namelist()
                if "/media/" in name
                and Path(name).suffix.lower() in {".png", ".jpg", ".jpeg", ".webp"}
            ]
            locations = _office_image_locations(path, archive)
            if not locations and media:
                locations = [
                    {
                        "media": name,
                        "section": f"内嵌图片 {index}（位置未解析）",
                        "label": f"内嵌图片 {index}（位置未解析）",
                        "page": None,
                        "visual_page": None,
                        "visual_region": "",
                        "parse_warning": {
                            "page": 0,
                            "code": "office_image_location_unresolved",
                            "section": f"内嵌图片 {index}（位置未解析）",
                        },
                    }
                    for index, name in enumerate(media, start=1)
                ]
            described: dict[str, str] = {}
            descriptions_by_hash: dict[str, str] = {}
            failed_or_small: set[str] = set()
            described_count = 0
            max_images = max(0, int(settings.multimodal_max_images))
            for location in locations:
                check_cancelled()
                media_path = location.get("media")
                if not media_path or media_path not in archive.namelist():
                    output.append(_document(
                        "", source, page=location.get("page"),
                        section=location.get("section", "图片位置未解析"),
                        chunk_type="diagnostic",
                        parse_warning={
                            "page": location.get("page", 0) or 0,
                            "code": "office_image_location_unresolved",
                            "section": location.get("section", "图片位置未解析"),
                        },
                    ))
                    continue
                if media_path not in described and media_path not in failed_or_small:
                    check_cancelled()
                    image_bytes = archive.read(media_path)
                    if len(image_bytes) < 10_000:
                        failed_or_small.add(media_path)
                        continue
                    image_hash = hashlib.sha256(image_bytes).hexdigest()
                    if image_hash in descriptions_by_hash:
                        described[media_path] = descriptions_by_hash[image_hash]
                    else:
                        if described_count >= max_images:
                            continue
                        check_cancelled()
                        described[media_path] = describe_image(
                            image_bytes, f"{source} {location.get('label', '内嵌图片')}"
                        ) or ""
                        descriptions_by_hash[image_hash] = described[media_path]
                        described_count += 1
                        check_cancelled()
                description = described.get(media_path, "")
                if description:
                    output.append(_document(
                        description,
                        source,
                        page=location.get("page"),
                        section=location.get("section", "内嵌图片"),
                        chunk_type="image_vision",
                        evidence_type="visual",
                        visual_page=location.get("visual_page"),
                        visual_region=location.get("visual_region", ""),
                        parse_warning=location.get("parse_warning"),
                    ))
    except (zipfile.BadZipFile, KeyError) as error:
        logger.warning("Office 内嵌图片读取失败: %s", error)
    return output


def parse_document(file_path: str, source_name: str | None = None) -> list[Document]:
    check_cancelled()
    path = Path(file_path)
    extension = path.suffix.lower()
    if extension not in SUPPORTED_EXTENSIONS:
        supported = ", ".join(sorted(SUPPORTED_EXTENSIONS))
        raise ValueError(f"不支持的文件格式 {extension}，当前支持: {supported}")
    source = source_name or path.name
    parser = {
        ".pdf": _parse_pdf,
        ".docx": _parse_docx,
        ".pptx": _parse_pptx,
        ".xlsx": _parse_workbook,
        ".xlsm": _parse_workbook,
        ".csv": _parse_csv,
    }.get(extension, _parse_plain)
    documents = parser(path, source)
    check_cancelled()
    if extension in {".docx", ".pptx", ".xlsx", ".xlsm"}:
        documents.extend(_parse_office_images(path, source))
    check_cancelled()
    return documents
