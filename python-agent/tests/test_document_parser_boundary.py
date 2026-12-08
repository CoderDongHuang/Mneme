"""Parsing must remain usable without initializing indexing backends."""

import subprocess
import sys
from pathlib import Path

from app.knowledge.document_parser import (
    TABLE_CHUNK_MAX_CHARS,
    TABLE_CHUNK_MAX_ROWS,
    parse_document,
)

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


def test_csv_empty_and_header_only_inputs_have_defined_results(tmp_path):
    empty = tmp_path / "empty.csv"
    empty.write_bytes(b"")
    header_only = tmp_path / "header-only.csv"
    header_only.write_text("id,name\n", encoding="utf-8-sig")

    assert parse_document(str(empty)) == []
    documents = parse_document(str(header_only))
    assert len(documents) == 1
    assert documents[0].page_content == "id | name"
    assert documents[0].metadata["source_record_start"] == 1
    assert documents[0].metadata["source_record_end"] == 1


def test_csv_blank_records_keep_their_logical_and_physical_positions(tmp_path):
    source = tmp_path / "blank-records.csv"
    source.write_text("id,value\n1,first\n\n2,second\n", encoding="utf-8")

    documents = parse_document(str(source))

    assert documents
    assert documents[0].metadata["source_record_start"] == 2
    assert documents[-1].metadata["source_record_end"] == 4
    assert documents[0].metadata["source_line_start"] == 2
    assert documents[-1].metadata["source_line_end"] == 4
    assert "1 | first" in "\n".join(document.page_content for document in documents)
    assert "2 | second" in "\n".join(document.page_content for document in documents)


def test_csv_ten_thousand_records_preserve_order_and_contiguous_source_ranges(tmp_path):
    source = tmp_path / "ten-thousand.csv"
    with source.open("w", encoding="utf-8-sig", newline="") as file:
        file.write("id,value\n")
        for record in range(1, 10_001):
            file.write(f"{record},value-{record}\n")

    documents = parse_document(str(source))

    assert documents
    assert all(len(document.page_content) <= TABLE_CHUNK_MAX_CHARS for document in documents)
    assert documents[0].metadata["source_record_start"] == 2
    assert documents[-1].metadata["source_record_end"] == 10_001
    assert all(
        left.metadata["source_record_end"] + 1 == right.metadata["source_record_start"]
        for left, right in zip(documents, documents[1:])
    )
    rendered = "\n".join(document.page_content for document in documents)
    positions = [rendered.index(f"{record} | value-{record}") for record in range(1, 10_001)]
    assert positions == sorted(positions)


def test_csv_table_record_batch_boundary_is_complete(tmp_path):
    for record_count in (
        TABLE_CHUNK_MAX_ROWS - 1,
        TABLE_CHUNK_MAX_ROWS,
        TABLE_CHUNK_MAX_ROWS + 1,
    ):
        source = tmp_path / f"rows-{record_count}.csv"
        with source.open("w", encoding="utf-8", newline="") as file:
            file.write("id,value\n")
            for record in range(1, record_count + 1):
                file.write(f"{record},x\n")

        documents = parse_document(str(source))
        chunk_record_counts = [
            document.metadata["source_record_end"]
            - document.metadata["source_record_start"]
            + 1
            for document in documents
        ]

        assert sum(chunk_record_counts) == record_count
        assert max(chunk_record_counts) <= TABLE_CHUNK_MAX_ROWS
        assert all(len(document.page_content) <= TABLE_CHUNK_MAX_CHARS for document in documents)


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
