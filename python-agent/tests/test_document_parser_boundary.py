"""Parsing must remain usable without initializing indexing backends."""

import subprocess
import sys
from pathlib import Path

from app.knowledge.document_parser import TABLE_CHUNK_MAX_CHARS, parse_document

def test_parser_reads_source_without_importing_index_backends(tmp_path):
    source = tmp_path / "stored-name.txt"
    source.write_text("Independent parser evidence QZ-7294", encoding="utf-8")
    result = subprocess.run(
        [sys.executable, "-c", """
import sys
for name in (
    'app.knowledge.ingestion', 'app.knowledge.vector_store',
    'app.knowledge.lexical_index', 'app.knowledge.generations',
    'app.utils.embedding',
):
    sys.modules[name] = None
from app.knowledge.document_parser import parse_document
documents = parse_document(sys.argv[1], 'display-name.txt')
assert len(documents) == 1
assert documents[0].page_content == 'Independent parser evidence QZ-7294'
assert documents[0].metadata['source'] == 'display-name.txt'
assert documents[0].metadata['chunk_type'] == 'text'
""", str(source)],
        cwd=Path(__file__).resolve().parents[1],
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert result.returncode == 0, result.stderr


def test_csv_table_chunks_preserve_logical_records_and_physical_lines(tmp_path):
    source = tmp_path / "multiline.csv"
    source.write_text(
        'name,note\nAlice,"line one\nline two"\nBob,"comma,inside"\n',
        encoding="utf-8-sig",
    )

    documents = parse_document(str(source))

    assert len(documents) == 1
    document = documents[0]
    assert len(document.page_content) <= TABLE_CHUNK_MAX_CHARS
    assert "name | note" in document.page_content
    assert "Alice | line one\nline two" in document.page_content
    assert "Bob | comma,inside" in document.page_content
    assert document.metadata["source_record_start"] == 2
    assert document.metadata["source_record_end"] == 3
    assert document.metadata["source_line_start"] == 2
    assert document.metadata["source_line_end"] == 4


def test_csv_oversized_cell_is_split_without_loss_and_keeps_row_location(tmp_path):
    source = tmp_path / "large-cell.csv"
    value = "测" * 3200
    source.write_text(f"id,value\n1,{value}\n", encoding="utf-8")

    documents = parse_document(str(source))

    assert len(documents) > 1
    assert all(len(document.page_content) <= TABLE_CHUNK_MAX_CHARS for document in documents)
    assert all(document.metadata["source_record_start"] == 2 for document in documents)
    assert all(document.metadata["source_record_end"] == 2 for document in documents)
    reconstructed = "".join(
        document.page_content.replace("id | value\n", "") for document in documents
    )
    assert reconstructed == f"1 | {value}"


def test_workbook_chunks_keep_sheet_and_excel_row_coordinates(tmp_path):
    from openpyxl import Workbook

    source = tmp_path / "tables.xlsx"
    workbook = Workbook()
    first = workbook.active
    first.title = "Customers"
    first.append(["id", "name"])
    for row_number in range(1, 151):
        first.append([row_number, f"Customer {row_number}"])
    second = workbook.create_sheet("Orders")
    second.append(["order_id", "amount"])
    second.append(["o-1", "12.50"])
    workbook.save(source)

    documents = parse_document(str(source))

    assert {document.metadata["section"] for document in documents} == {"Customers", "Orders"}
    assert all(len(document.page_content) <= TABLE_CHUNK_MAX_CHARS for document in documents)
    customer_chunks = [document for document in documents if document.metadata["section"] == "Customers"]
    assert customer_chunks[0].metadata["source_row_start"] == 2
    assert customer_chunks[-1].metadata["source_row_end"] == 151
    assert "Customer 1" in "\n".join(document.page_content for document in customer_chunks)
    assert "Customer 150" in "\n".join(document.page_content for document in customer_chunks)
