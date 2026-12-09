"""DOCX body order and chapter context survive parsing and chunking."""

from pathlib import Path

import pytest
from docx import Document

from app.knowledge import document_parser
from app.knowledge.cancellation import IngestionCancelled, IngestionLeaseLost
from app.knowledge.chunking import chunk_documents


FIXTURE = Path(__file__).resolve().parents[2] / "test-fixtures/docx-body-order.docx"
EXPECTED = [
    "Alpha storage policy",
    "Alpha introduction before the limit table.",
    "Alpha limit | 17 units",
    "Alpha explanation after the limit table.",
    "Alpha exception | 3 units",
    "Cell before nested table\nNested evidence | NEST-8421\nCell after nested table",
    "Beta storage policy",
    "Beta introduction before the limit table.",
    "Beta limit | 29 units",
    "Beta closing paragraph.",
]


def test_docx_interleaved_and_nested_tables_preserve_order_and_chapters():
    parsed = document_parser.parse_document(str(FIXTURE), FIXTURE.name)
    assert [item.page_content for item in parsed] == EXPECTED
    assert [item.metadata["chunk_type"] for item in parsed] == [
        "title", "text", "table", "text", "table", "table",
        "title", "text", "table", "text",
    ]
    assert [item.metadata["section"] for item in parsed] == (
        ["Alpha storage policy"] * 6 + ["Beta storage policy"] * 4
    )
    chunks = chunk_documents(parsed, chunk_size=45, overlap=0)
    assert [item.page_content for item in chunks] == (
        EXPECTED[:5] + [
            "Cell before nested table\nNested evidence | NE",
            "ST-8421\nCell after nested table",
        ] + EXPECTED[6:]
    )
    assert all(item.metadata["source"] == FIXTURE.name for item in chunks)
    assert [item.metadata["section"] for item in chunks] == (
        ["Alpha storage policy"] * 7 + ["Beta storage policy"] * 4
    )


def test_docx_table_before_heading_keeps_fallback_and_empty_blocks_are_ignored(tmp_path):
    source = tmp_path / "unheaded.docx"
    document = Document()
    document.add_paragraph("")
    document.add_table(1, 1).cell(0, 0).text = "Unheaded evidence"
    document.add_heading("Current chapter", 1)
    document.add_paragraph("   ")
    document.add_table(1, 1).cell(0, 0).text = "Chapter evidence"
    document.save(source)

    parsed = document_parser.parse_document(str(source), source.name)

    assert [item.page_content for item in parsed] == [
        "Unheaded evidence", "Current chapter", "Chapter evidence",
    ]
    assert [item.metadata["section"] for item in parsed] == [
        "表格 1", "Current chapter", "Current chapter",
    ]


@pytest.mark.parametrize("error_type", [IngestionCancelled, IngestionLeaseLost])
def test_docx_nested_table_checks_cancellation_before_later_cells(monkeypatch, error_type):
    from docx.table import _Cell

    original = _Cell.iter_inner_content
    visited = []
    stopped = False

    def tracked_blocks(cell):
        nonlocal stopped
        for block in original(cell):
            visited.append(getattr(block, "text", ""))
            yield block
            if getattr(block, "text", "") == "Nested evidence":
                stopped = True

    def checkpoint():
        if stopped:
            raise error_type("stop inside nested table")

    monkeypatch.setattr(_Cell, "iter_inner_content", tracked_blocks)
    monkeypatch.setattr(document_parser, "check_cancelled", checkpoint)

    with pytest.raises(error_type, match="stop inside nested table"):
        document_parser._parse_docx(FIXTURE, FIXTURE.name)

    assert "NEST-8421" not in visited
    assert "Cell after nested table" not in visited
