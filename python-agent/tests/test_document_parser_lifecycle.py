"""Read-only workbook resources close across every parser exit path."""

import ctypes
import os
from io import BytesIO
from types import SimpleNamespace
from zipfile import BadZipFile

import pytest
from openpyxl import Workbook, load_workbook

from app.knowledge import document_parser
from app.knowledge.cancellation import IngestionCancelled, IngestionLeaseLost


def _workbook_bytes() -> bytes:
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = "Primary"
    sheet.append(["id", "value"])
    sheet.append([1, "workbook lifecycle evidence"])
    second_sheet = workbook.create_sheet("Secondary")
    second_sheet.append(["code", "description"])
    second_sheet.append(["B-2", "second sheet evidence"])
    output = BytesIO()
    workbook.save(output)
    workbook.close()
    return output.getvalue()


def _track_workbook_close(monkeypatch):
    opened = []

    def tracked_load_workbook(*args, **kwargs):
        workbook = load_workbook(*args, **kwargs)
        original_close = workbook.close
        close_calls = []

        def close():
            close_calls.append(None)
            original_close()

        workbook.close = close
        opened.append((workbook.read_only, close_calls))
        return workbook

    monkeypatch.setattr("openpyxl.load_workbook", tracked_load_workbook)
    return opened


def _assert_file_can_be_replaced(path):
    replacement = path.with_suffix(".replacement.xlsx")
    os.replace(path, replacement)
    os.replace(replacement, path)


def _process_handle_count():
    if os.name != "nt":
        return None
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.GetCurrentProcess.restype = ctypes.c_void_p
    kernel32.GetProcessHandleCount.argtypes = (
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_ulong),
    )
    kernel32.GetProcessHandleCount.restype = ctypes.c_int
    count = ctypes.c_ulong()
    process = kernel32.GetCurrentProcess()
    if not kernel32.GetProcessHandleCount(process, ctypes.byref(count)):
        raise ctypes.WinError(ctypes.get_last_error())
    return count.value


def test_workbook_closes_after_normal_multisheet_parse_and_allows_file_replacement(
    tmp_path, monkeypatch,
):
    source = tmp_path / "normal.xlsx"
    source.write_bytes(_workbook_bytes())
    opened = _track_workbook_close(monkeypatch)

    documents = document_parser.parse_document(str(source), source.name)

    assert documents
    assert {document.metadata["section"] for document in documents} == {
        "Primary", "Secondary",
    }
    assert "second sheet evidence" in "\n".join(
        document.page_content for document in documents
    )
    assert len(opened) == 1
    assert opened[0][0] is True
    assert len(opened[0][1]) == 1
    _assert_file_can_be_replaced(source)


def test_workbook_closes_after_parser_exception_and_allows_file_removal(
    tmp_path, monkeypatch,
):
    source = tmp_path / "exception.xlsx"
    source.write_bytes(_workbook_bytes())
    opened = _track_workbook_close(monkeypatch)

    def fail_table_render(*args, **kwargs):
        raise RuntimeError("injected table rendering failure")

    monkeypatch.setattr(document_parser, "_table_documents", fail_table_render)

    with pytest.raises(RuntimeError, match="injected table rendering failure"):
        document_parser._parse_workbook(source, source.name)

    assert len(opened) == 1
    assert len(opened[0][1]) == 1
    source.unlink()


@pytest.mark.parametrize("failure_point", ["worksheet", "cell", "document"])
def test_workbook_closes_when_iteration_cell_read_or_document_creation_fails(
    tmp_path, monkeypatch, failure_point,
):
    source = tmp_path / f"{failure_point}.xlsx"
    source.write_bytes(_workbook_bytes())
    opened = []

    if failure_point == "worksheet":
        def tracked_load_workbook(*args, **kwargs):
            original = load_workbook(*args, **kwargs)
            close = original.close
            close_calls = []

            def close_with_tracking():
                close_calls.append(None)
                close()

            original.close = close_with_tracking

            class WorkbookWithFailingSheetIteration:
                def __init__(self):
                    self.read_only = original.read_only

                def __getattr__(self, name):
                    return getattr(original, name)

                @property
                def worksheets(self):
                    yield original.worksheets[0]
                    raise RuntimeError("injected worksheet iteration failure")

                def close(self):
                    original.close()

            wrapped = WorkbookWithFailingSheetIteration()
            opened.append((wrapped.read_only, close_calls))
            return wrapped

        monkeypatch.setattr("openpyxl.load_workbook", tracked_load_workbook)
    elif failure_point == "cell":
        def fail_cell_iteration(*args, **kwargs):
            yield (
                SimpleNamespace(value="id", data_type="s"),
                SimpleNamespace(value="value", data_type="s"),
            )
            yield (
                SimpleNamespace(value=1, data_type="n"),
                SimpleNamespace(value="first data row", data_type="s"),
            )
            raise RuntimeError("injected cell iteration failure")

        # The real worksheet is installed after load_workbook returns.
        original_loader = load_workbook

        def tracked_load_workbook(*args, **kwargs):
            real_workbook = original_loader(*args, **kwargs)
            original_close = real_workbook.close
            close_calls = []

            def close_with_tracking():
                close_calls.append(None)
                original_close()

            real_workbook.close = close_with_tracking
            real_workbook.worksheets[0].iter_rows = fail_cell_iteration
            opened.append((real_workbook.read_only, close_calls))
            return real_workbook

        monkeypatch.setattr("openpyxl.load_workbook", tracked_load_workbook)
    else:
        opened = _track_workbook_close(monkeypatch)

        def fail_document_creation(*args, **kwargs):
            raise RuntimeError("injected document construction failure")

        monkeypatch.setattr(document_parser, "Document", fail_document_creation)

    expected_message = {
        "worksheet": "worksheet iteration",
        "cell": "cell iteration",
        "document": "document construction",
    }[failure_point]
    with pytest.raises(RuntimeError, match=f"injected {expected_message} failure"):
        document_parser._parse_workbook(source, source.name)

    assert len(opened) == 1
    assert len(opened[0][1]) == 1
    source.unlink()


def test_workbook_load_failure_does_not_keep_the_source_file_open(tmp_path):
    source = tmp_path / "invalid.xlsx"
    source.write_bytes(b"not a valid workbook archive")

    with pytest.raises(BadZipFile):
        document_parser._parse_workbook(source, source.name)

    source.unlink()


@pytest.mark.parametrize("stop_error", [IngestionCancelled, IngestionLeaseLost])
def test_workbook_closes_after_cancellation_or_lease_loss(
    tmp_path, monkeypatch, stop_error,
):
    source = tmp_path / "stopped.xlsx"
    source.write_bytes(_workbook_bytes())
    opened = _track_workbook_close(monkeypatch)
    checkpoint_count = 0

    def stop_during_header_read():
        nonlocal checkpoint_count
        checkpoint_count += 1
        if checkpoint_count == 2:
            raise stop_error("injected parser stop")

    monkeypatch.setattr(document_parser, "check_cancelled", stop_during_header_read)

    with pytest.raises(stop_error, match="injected parser stop"):
        document_parser._parse_workbook(source, source.name)

    assert checkpoint_count == 2
    assert len(opened) == 1
    assert len(opened[0][1]) == 1
    _assert_file_can_be_replaced(source)


def test_repeated_workbook_parses_release_handles_before_windows_file_operations(
    tmp_path, monkeypatch,
):
    source = tmp_path / "batch.xlsx"
    contents = _workbook_bytes()
    opened = _track_workbook_close(monkeypatch)

    source.write_bytes(contents)
    assert document_parser.parse_document(str(source), source.name)
    source.unlink()
    warmed_handle_count = _process_handle_count()
    handle_counts = []

    for _ in range(32):
        source.write_bytes(contents)
        documents = document_parser.parse_document(str(source), source.name)
        assert documents
        renamed = source.with_suffix(".renamed.xlsx")
        replacement = source.with_suffix(".replacement.xlsx")
        os.rename(source, renamed)
        replacement.write_bytes(contents)
        os.replace(replacement, renamed)
        renamed.unlink()
        if warmed_handle_count is not None:
            handle_counts.append(_process_handle_count())

    assert len(opened) == 33
    assert all(len(close_calls) == 1 for _, close_calls in opened)
    if handle_counts:
        initial_window = max(handle_counts[:4])
        final_window = max(handle_counts[-4:])
        # Windows test runners may open unrelated transient handles while the
        # suite is running. Keep enough margin for that noise while still
        # failing a per-parse leak across this 32-iteration batch.
        assert final_window <= initial_window + 20, handle_counts
