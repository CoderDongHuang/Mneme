"""Excel formulas retain source expressions and report unavailable results."""

from xml.etree import ElementTree as ET
from zipfile import ZIP_DEFLATED, ZipFile

from openpyxl import Workbook

from app.knowledge.document_parser import parse_document
from app.knowledge.ingestion_report import build_ingestion_report


def _formula_workbook(path):
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = "Metrics"
    sheet.append(["id", "amount", "calculated"])
    sheet.append(["cached", 12, "=B2*2"])
    sheet.append(["missing", 15, "=B3*2"])
    sheet.append(["external", 9, "='[External.xlsx]Sheet1'!A1"])
    sheet.append(["error", 0, "=B5/0"])
    sheet.append(["invalid", 3, "=B6*2"])
    sheet.append(["true", 1, "=B7>0"])
    sheet.append(["false", 0, "=B8>0"])
    sheet.append(["invalid boolean", 1, "=B9>0"])
    workbook.save(path)
    workbook.close()

    with ZipFile(path) as archive:
        members = {name: archive.read(name) for name in archive.namelist()}

    sheet_path = "xl/worksheets/sheet1.xml"
    root = ET.fromstring(members[sheet_path])
    namespace = {"main": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}
    cells = {
        cell.attrib["r"]: cell
        for cell in root.findall(".//main:c", namespace)
    }
    for reference, cached_value in {"C2": "24", "C4": "99"}.items():
        value = cells[reference].find("main:v", namespace)
        value.text = cached_value

    missing_value = cells["C3"].find("main:v", namespace)
    cells["C3"].remove(missing_value)
    cells["C5"].attrib["t"] = "e"
    cells["C5"].find("main:v", namespace).text = "#DIV/0!"
    cells["C6"].find("main:v", namespace).text = "not-a-number"
    for reference, cached_value in {"C7": "1", "C8": "0", "C9": "2"}.items():
        cells[reference].attrib["t"] = "b"
        cells[reference].find("main:v", namespace).text = cached_value
    members[sheet_path] = ET.tostring(root, encoding="utf-8", xml_declaration=True)

    replacement = path.with_suffix(".rewritten.xlsx")
    with ZipFile(replacement, "w", ZIP_DEFLATED) as archive:
        for name, content in members.items():
            archive.writestr(name, content)
    replacement.replace(path)


def test_formula_cache_values_and_missing_formula_diagnostics_are_reported(tmp_path):
    source = tmp_path / "formula-cache.xlsx"
    _formula_workbook(source)

    parsed = parse_document(str(source), source.name)
    content = "\n".join(document.page_content for document in parsed)
    assert "cached | 12" in content
    assert "C2 =B2*2 [缓存值: 24]" in content
    assert "C3 =B3*2 [无缓存结果]" in content
    assert "C4 ='[External.xlsx]Sheet1'!A1 [缓存值: 99]" in content
    assert "C5 =B5/0 [缓存值: #DIV/0!]" in content
    assert "C6 =B6*2 [缓存值: not-a-number]" in content
    assert "C7 =B7>0 [缓存值: TRUE]" in content
    assert "C8 =B8>0 [缓存值: FALSE]" in content
    assert "C9 =B9>0 [缓存值: 2]" in content
    assert all(document.metadata["section"] == "Metrics" for document in parsed)

    report = {}
    build_ingestion_report(parsed, parsed, "sha256", "now", report)

    assert report["status"] == "partial"
    assert report["formula_calculation"] == "cached_values_only"
    assert report["formula_count"] == 8
    assert report["warnings"] == [
        {
            "page": 0,
            "code": "formula_cache_missing",
            "count": 1,
            "examples": [{
                "sheet": "Metrics", "cell": "C3", "formula": "=B3*2",
                "formula_truncated": False,
            }],
            "examples_truncated": False,
        },
        {
            "page": 0,
            "code": "formula_cache_error",
            "count": 1,
            "examples": [{
                "sheet": "Metrics", "cell": "C5", "formula": "=B5/0",
                "formula_truncated": False,
            }],
            "examples_truncated": False,
        },
        {
            "page": 0,
            "code": "formula_cache_invalid",
            "count": 2,
            "examples": [
                {
                    "sheet": "Metrics", "cell": "C6", "formula": "=B6*2",
                    "formula_truncated": False,
                },
                {
                    "sheet": "Metrics", "cell": "C9", "formula": "=B9>0",
                    "formula_truncated": False,
                },
            ],
            "examples_truncated": False,
        },
    ]
