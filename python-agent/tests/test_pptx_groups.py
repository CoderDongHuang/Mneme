"""Nested PowerPoint evidence retains slide coordinates and support diagnostics."""

from pathlib import Path

import pytest
from pptx import Presentation

from app.knowledge import document_parser
from app.knowledge.cancellation import IngestionCancelled, IngestionLeaseLost
from app.knowledge.ingestion_report import build_ingestion_report


FIXTURE = Path(__file__).resolve().parents[2] / "test-fixtures/pptx-groups.pptx"


def test_nested_group_text_tables_and_transformed_coordinates():
    parsed = document_parser.parse_document(str(FIXTURE), FIXTURE.name)
    evidence = {item.page_content: item for item in parsed if item.page_content}
    assert list(evidence) == [
        "Group coordinate evidence", "GROUPED-EVIDENCE", "NESTED-EVIDENCE",
        "Table key | TABLE-8421", "Second slide", "SECOND-GROUP",
    ]
    expected_regions = {
        "GROUPED-EVIDENCE": (0.2, 0.2, 0.6, 0.4),
        "NESTED-EVIDENCE": (0.4, 0.2, 0.6, 0.3),
        "Table key | TABLE-8421": (0.2, 0.4, 0.6, 0.6),
        "SECOND-GROUP": (0.7, 0.2, 0.8, 0.4),
    }
    for text, expected in expected_regions.items():
        item = evidence[text]
        assert tuple(map(float, item.metadata["visual_region"].split(","))) == pytest.approx(expected)
        assert item.metadata["page"] == item.metadata["visual_page"] == (2 if text == "SECOND-GROUP" else 1)
        assert item.metadata["section"] == ("Second slide" if text == "SECOND-GROUP" else "Group coordinate evidence")
    assert evidence["Table key | TABLE-8421"].metadata["chunk_type"] == "table"

    report = {}
    build_ingestion_report(parsed, parsed, "hash", "now", report)
    assert report["status"] == "partial"
    assert report["warnings"] == [
        {"page": 1, "code": "pptx_chart_unsupported"},
        {"page": 1, "code": "pptx_smartart_unsupported"},
        {"page": 1, "code": "pptx_notes_unsupported"},
    ]
    assert "PRIVATE-NOTES" not in "\n".join(evidence)
    assert "SMARTART-OMITTED" not in "\n".join(evidence)


def test_invalid_group_transform_keeps_text_and_reports_missing_position(tmp_path):
    presentation = Presentation(FIXTURE)
    group = presentation.slides[0].shapes[1]
    group._element.grpSpPr.xfrm.chExt.cx = 0
    source = tmp_path / "invalid-transform.pptx"
    presentation.save(source)

    parsed = document_parser.parse_document(str(source), source.name)

    assert next(item for item in parsed if item.page_content == "GROUPED-EVIDENCE").metadata["visual_region"] == ""
    warnings = [warning for item in parsed for warning in item.metadata.get("parse_warnings", [])]
    assert {"page": 1, "code": "pptx_group_transform_invalid"} in warnings


def test_nested_group_flips_and_child_rotation_use_slide_coordinates(tmp_path):
    presentation = Presentation(FIXTURE)
    group = presentation.slides[0].shapes[1]
    group._element.grpSpPr.xfrm.flipH = True
    group._element.grpSpPr.xfrm.flipV = True
    group.shapes[1].shapes[0].rotation = 90
    source = tmp_path / "flipped.pptx"
    presentation.save(source)

    parsed = document_parser.parse_document(str(source), source.name)

    nested = next(item for item in parsed if item.page_content == "NESTED-EVIDENCE")
    assert tuple(map(float, nested.metadata["visual_region"].split(","))) == pytest.approx((0.2, 0.5, 0.4, 0.6))


@pytest.mark.parametrize("error_type", [IngestionCancelled, IngestionLeaseLost])
def test_group_iteration_checks_stop_before_nested_child(monkeypatch, error_type):
    from pptx.shapes.group import GroupShape

    original = GroupShape.shapes
    entered = []

    def child_shapes(group):
        entered.append(group.shape_id)
        return original.__get__(group, GroupShape)

    def checkpoint():
        if entered:
            raise error_type("stop inside group")

    monkeypatch.setattr(GroupShape, "shapes", property(child_shapes))
    monkeypatch.setattr(document_parser, "check_cancelled", checkpoint)
    with pytest.raises(error_type, match="stop inside group"):
        document_parser._parse_pptx(FIXTURE, FIXTURE.name)
    assert len(entered) == 1
