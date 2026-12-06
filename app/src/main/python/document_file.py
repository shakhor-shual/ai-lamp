"""Inspect and edit Office documents and PDFs inside the AI-Lamp workspace."""

import asyncio
import json
import os
import tempfile
from pathlib import Path
from uuid import uuid4
from zipfile import ZipFile

from nanobot.agent.tools.base import Tool

_MAX_FILE = 16 * 1024 * 1024
_MAX_EXPANDED = 64 * 1024 * 1024
_MAX_CHANGES = 30
_MAX_TEXT = 4000
_PREVIEW = 240


class DocumentFileError(ValueError):
    pass


def _workspace_path(workspace, path):
    if not path or "\x00" in path:
        raise DocumentFileError("Supply a file path inside the workspace.")
    resolved = (workspace / path).resolve()
    if not resolved.is_relative_to(workspace):
        raise DocumentFileError("The file must be inside the workspace.")
    return resolved


def _check_package(source):
    if not source.is_file() or source.stat().st_size > _MAX_FILE:
        raise DocumentFileError("Choose an existing Office file up to 16 MiB.")
    with ZipFile(source) as package:
        parts = package.infolist()
        if len(parts) > 4000 or sum(part.file_size for part in parts) > _MAX_EXPANDED:
            raise DocumentFileError("The expanded Office file exceeds the processing limit.")
        if len({part.filename for part in parts}) != len(parts):
            raise DocumentFileError("The Office package contains duplicate entries.")


def _preview(value):
    if value is None or type(value) in (str, bool, int, float):
        return value[:_PREVIEW] if isinstance(value, str) else value
    return str(value)[:_PREVIEW]


def _index(value, count, label):
    if type(value) is not int or not 1 <= value <= count:
        raise DocumentFileError(f"{label} must be between 1 and {count}.")
    return value - 1


def _word_inspect(document, table, start, limit):
    if table is not None:
        selected = document.tables[_index(table, len(document.tables), "Table")]
        rows = selected.rows
        return {
            "table": table,
            "rows": [
                {"row": index + 1, "cells": [_preview(cell.text) for cell in rows[index].cells[:12]]}
                for index in range(start - 1, min(len(rows), start - 1 + limit))
            ],
            "row_count": len(rows),
            "columns_truncated": len(selected.columns) > 12,
            "truncated": start - 1 + limit < len(rows),
        }
    paragraphs = document.paragraphs
    return {
        "paragraphs": [
            {"paragraph": index, "style": paragraph.style.name, "text": _preview(paragraph.text)}
            for index, paragraph in enumerate(paragraphs[start - 1:start - 1 + limit], start)
        ],
        "paragraph_count": len(paragraphs),
        "truncated": start - 1 + limit < len(paragraphs),
        "tables": [
            {"table": index + 1, "rows": len(table.rows), "columns": len(table.columns)}
            for index, table in enumerate(document.tables[:30])
        ],
        "table_count": len(document.tables),
    }


def _text(change, key, *, allow_empty=False):
    value = change.get(key)
    if not isinstance(value, str) or len(value) > _MAX_TEXT or (not value and not allow_empty):
        raise DocumentFileError(f"{key} must be text of at most {_MAX_TEXT} characters.")
    return value


def _replace_in_paragraph(paragraph, old, new):
    # Assigning paragraph.text would discard the original runs and formatting.
    if paragraph.text.count(old) != 1:
        raise DocumentFileError("The selected paragraph must contain exactly one match.")
    matching = [run for run in paragraph.runs if old in run.text]
    if len(matching) != 1 or matching[0].text.count(old) != 1:
        raise DocumentFileError("The match crosses formatting runs or a hyperlink. Use a smaller fragment.")
    run = matching[0]
    if any(element.tag.rsplit("}", 1)[-1] not in {"rPr", "t", "tab", "br", "cr"}
           for element in run._element):
        raise DocumentFileError("The selected text run contains embedded content.")
    run.text = run.text.replace(old, new, 1)


def _word_edit(document, changes):
    for change in changes:
        operation = change.get("op")
        if operation == "append_paragraph":
            document.add_paragraph(_text(change, "text"))
            continue
        if operation != "replace_text":
            raise DocumentFileError("DOCX supports replace_text and append_paragraph.")
        paragraphs = document.paragraphs
        if "table" in change:
            table = document.tables[_index(change["table"], len(document.tables), "Table")]
            row = table.rows[_index(change.get("row"), len(table.rows), "Row")]
            cell = row.cells[_index(change.get("column"), len(row.cells), "Column")]
            paragraphs = cell.paragraphs
        paragraph = paragraphs[_index(change.get("paragraph"), len(paragraphs), "Paragraph")]
        _replace_in_paragraph(paragraph, _text(change, "old_text"), _text(change, "new_text", allow_empty=True))


def _sheet(book, name):
    if name is None and len(book.sheetnames) == 1:
        name = book.sheetnames[0]
    if not isinstance(name, str) or name not in book.sheetnames:
        raise DocumentFileError("Supply a sheet name from the workbook.")
    sheet = book[name]
    if not hasattr(sheet, "cell"):
        raise DocumentFileError("Choose a worksheet with cells.")
    return sheet


def _range(value):
    from openpyxl.utils.cell import range_boundaries

    try:
        columns = range_boundaries(value)
    except ValueError:
        raise DocumentFileError("Use an Excel cell or range like B2:G10.") from None
    col, row, last_col, last_row = columns
    if (None in columns or not 1 <= col <= last_col <= 16_384 or
            not 1 <= row <= last_row <= 1_048_576):
        raise DocumentFileError("Use a bounded Excel range like B2:G10.")
    return columns


def _excel_inspect(book, sheet, cell_range, limit):
    available = book.sheetnames
    if sheet is None and cell_range is None and len(available) != 1:
        return {"sheets": available[:100], "sheet_count": len(available)}
    selected = _sheet(book, sheet)
    col, row, last_col, last_row = _range(cell_range or "A1:H12")
    if (last_row - row + 1) * (last_col - col + 1) > 240:
        raise DocumentFileError("Inspect at most 240 cells per call.")
    stop_row = min(last_row, row + limit - 1)
    return {
        "sheets": available[:100], "sheet_count": len(available), "sheet": selected.title,
        "rows": [
            {"row": number, "values": [_preview(value) for value in values]}
            for number, values in enumerate(selected.iter_rows(
                min_row=row, max_row=stop_row, min_col=col, max_col=last_col, values_only=True
            ), row)
        ],
        "first_column": col,
        "truncated": stop_row < last_row,
    }


def _set_cell(cell, value):
    if type(value) not in (str, int, float, bool, type(None)) or (isinstance(value, str) and len(value) > _MAX_TEXT):
        raise DocumentFileError("Use text, a number, a boolean, or null as a cell value.")
    cell.value = value
    if isinstance(value, str):
        cell.data_type = "s"  # Literal text. Formulas use the explicit formula operation.


def _excel_edit(book, changes, default_sheet):
    for change in changes:
        sheet = _sheet(book, change.get("sheet", default_sheet))
        operation = change.get("op")
        if operation == "append_row":
            values = change.get("values")
            if not isinstance(values, list) or not 1 <= len(values) <= 64:
                raise DocumentFileError("append_row needs between 1 and 64 values.")
            empty = sheet.calculate_dimension() == "A1:A1" and sheet["A1"].value is None
            row = 1 if empty else sheet.max_row + 1
            if row > 1_048_576:
                raise DocumentFileError("The sheet is full.")
            for column, value in enumerate(values, 1):
                _set_cell(sheet.cell(row, column), value)
            continue
        if operation not in {"set_cell", "set_formula"}:
            raise DocumentFileError("XLSX supports set_cell, set_formula, and append_row.")
        col, row, last_col, last_row = _range(_text(change, "cell"))
        if col != last_col or row != last_row:
            raise DocumentFileError("Select exactly one cell, for example B2.")
        cell = sheet.cell(row, col)
        if operation == "set_formula":
            formula = _text(change, "formula")
            if not formula.startswith("=") or len(formula) == 1:
                raise DocumentFileError("A formula must start with =.")
            cell.value = formula
        elif "value" in change:
            _set_cell(cell, change["value"])
        else:
            raise DocumentFileError("set_cell requires value. Use null to clear a cell.")


def _pdf_reader(path):
    from pypdf import PdfReader

    if not path.is_file() or path.stat().st_size > _MAX_FILE:
        raise DocumentFileError("Choose an existing PDF up to 16 MiB.")
    reader = PdfReader(path)
    if reader.is_encrypted:
        raise DocumentFileError("This PDF is password-protected.")
    return reader


def _pdf_inspect(reader, start, limit):
    fields = reader.get_fields() or {}
    pages = reader.pages
    end = min(start - 1 + limit, len(pages))
    return {
        "page_count": len(pages),
        "pages": [
            {"page": index + 1, "text": (pages[index].extract_text() or "")[:1200]}
            for index in range(start - 1, end)
        ],
        "truncated": end < len(pages),
        "form_fields": [
            {"name": name, "type": str(field.get("/FT", "")), "value": _preview(field.get("/V"))}
            for name, field in list(fields.items())[:50]
        ],
        "form_field_count": len(fields),
    }


def _pdf_edit(reader, changes, workspace, source_size):
    from pypdf import PdfWriter

    writer = PdfWriter()
    if changes[0].get("op") == "select_pages":
        selection = changes[0].get("pages")
        if not isinstance(selection, list) or not 1 <= len(selection) <= 500:
            raise DocumentFileError("select_pages needs between 1 and 500 page numbers.")
        indices = [_index(page, len(reader.pages), "Page") for page in selection]
        if len(set(indices)) != len(indices):
            raise DocumentFileError("List each selected page only once.")
        writer.append(reader, pages=indices)
        changes = changes[1:]
    else:
        writer.clone_document_from_reader(reader)

    total_size = source_size
    for change in changes:
        operation = change.get("op")
        if operation == "append_pdf":
            path = _workspace_path(workspace, _text(change, "path"))
            if path.suffix.lower() != ".pdf":
                raise DocumentFileError("append_pdf requires another PDF in the workspace.")
            appended = _pdf_reader(path)
            total_size += path.stat().st_size
            if total_size > 32 * 1024 * 1024 or len(writer.pages) + len(appended.pages) > 500:
                raise DocumentFileError("A combined PDF is limited to 32 MiB of inputs and 500 pages.")
            if (writer.get_fields() or {}).keys() & (appended.get_fields() or {}).keys():
                raise DocumentFileError("The PDFs contain duplicate form field names.")
            writer.append(appended)
        elif operation == "rotate_page":
            page = writer.pages[_index(change.get("page"), len(writer.pages), "Page")]
            degrees = change.get("degrees")
            if type(degrees) is not int or degrees not in (-270, -180, -90, 90, 180, 270):
                raise DocumentFileError("Rotate by 90, 180, or 270 degrees, clockwise or counterclockwise.")
            page.rotate(degrees)
        elif operation == "fill_field":
            name = _text(change, "field")
            field = (writer.get_fields() or {}).get(name)
            if field is None or field.get("/FT") != "/Tx":
                raise DocumentFileError("Choose an existing PDF text field listed by inspect.")
            if int(field.get("/Ff", 0)) & 1:
                raise DocumentFileError("This PDF field is read-only.")
            writer.update_page_form_field_values(
                None, {name: _text(change, "value", allow_empty=True)}, auto_regenerate=False,
            )
        elif operation == "select_pages":
            raise DocumentFileError("Place select_pages first. Later page numbers refer to the output order.")
        else:
            raise DocumentFileError("PDF supports select_pages, append_pdf, rotate_page, and fill_field.")
    return writer


def _save_copy(book, source, workspace, output):
    suffix = source.suffix.lower()
    destination = (_workspace_path(workspace, output) if output else
                   source.with_name(f"{source.stem}-edited-{uuid4().hex[:8]}{suffix}"))
    if destination.suffix.lower() != suffix or not destination.parent.is_dir():
        raise DocumentFileError("Choose an existing output folder and keep the original file extension.")
    if destination.exists():
        raise DocumentFileError("The output file already exists. Choose a new name.")
    with tempfile.NamedTemporaryFile(dir=destination.parent, suffix=suffix, delete=False) as temporary:
        temporary_path = Path(temporary.name)
    try:
        try:
            if suffix == ".pdf":
                with temporary_path.open("wb") as stream:
                    book.write(stream)
            else:
                book.save(temporary_path)
        except OSError:
            raise DocumentFileError("Could not write the edited document to the workspace.") from None
        try:
            reservation = os.open(destination, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        except FileExistsError:
            raise DocumentFileError("The output file already exists. Choose a new name.") from None
        except OSError:
            raise DocumentFileError("Could not create the output file in the selected folder.") from None
        os.close(reservation)
        try:
            os.replace(temporary_path, destination)
        except OSError:
            destination.unlink(missing_ok=True)
            raise DocumentFileError("Could not finish saving the edited copy.") from None
    finally:
        temporary_path.unlink(missing_ok=True)
    return destination.relative_to(workspace).as_posix()


def _run(workspace, action, path, output=None, table=None, start=1, limit=20,
         sheet=None, cell_range=None, changes=None):
    workspace = Path(workspace).resolve(strict=True)
    source = _workspace_path(workspace, path)
    suffix = source.suffix.lower()
    if suffix not in {".docx", ".xlsx", ".pdf"}:
        raise DocumentFileError("Supported formats are DOCX, XLSX, and PDF.")
    if action not in {"inspect", "edit"}:
        raise DocumentFileError("Choose inspect or edit.")
    if type(start) is not int or start < 1 or type(limit) is not int or not 1 <= limit <= 30:
        raise DocumentFileError("Use start >= 1 and limit between 1 and 30.")
    if action == "edit" and (
        not isinstance(changes, list) or not 1 <= len(changes) <= _MAX_CHANGES
        or not all(isinstance(change, dict) for change in changes)
    ):
        raise DocumentFileError("Provide 1 to 30 edit operations.")
    if suffix == ".pdf":
        reader = _pdf_reader(source)
        if action == "inspect":
            return _pdf_inspect(reader, start, limit)
        edited = _pdf_edit(reader, changes, workspace, source.stat().st_size)
        return {"path": _save_copy(edited, source, workspace, output), "changes_applied": len(changes)}
    _check_package(source)
    if suffix == ".docx":
        from docx import Document

        document = Document(source)
        if action == "inspect":
            return _word_inspect(document, table, start, limit)
        _word_edit(document, changes)
        return {"path": _save_copy(document, source, workspace, output), "changes_applied": len(changes)}

    from openpyxl import load_workbook

    book = load_workbook(source, read_only=action == "inspect", data_only=False)
    try:
        if action == "inspect":
            return _excel_inspect(book, sheet, cell_range, limit)
        _excel_edit(book, changes, sheet)
        return {"path": _save_copy(book, source, workspace, output), "changes_applied": len(changes)}
    finally:
        book.close()


class DocumentFileTool(Tool):
    name = "document_file"
    description = (
        "Inspect and edit Word (DOCX), Excel (XLSX), and PDF files inside the agent workspace. "
        "Inspect to find paragraph/table indexes, worksheet cells, or PDF pages and form field names. "
        "The extension determines the format. Edit applies targeted changes and saves a new copy. "
        "Complex Office objects may not round-trip; formulas are not calculated. PDF text extraction does not perform OCR. "
        "For remote files, pass the exact workspace path returned by remote_download."
    )
    parameters = {
        "type": "object",
        "properties": {
            "action": {"type": "string", "enum": ["inspect", "edit"]},
            "path": {"type": "string", "description": "Workspace-relative file path."},
            "output": {"type": "string", "description": "Optional new workspace path for the edited copy."},
            "table": {"type": "integer", "minimum": 1, "description": "Inspect this DOCX table instead of paragraphs."},
            "start": {"type": "integer", "minimum": 1, "description": "First DOCX paragraph, DOCX table row, or PDF page, one-based."},
            "limit": {"type": "integer", "minimum": 1, "maximum": 30, "description": "Maximum preview rows."},
            "sheet": {"type": "string", "description": "XLSX worksheet name. Required if the workbook has multiple sheets and cells are requested."},
            "cell_range": {"type": "string", "description": "XLSX inspection range, e.g. A1:F12."},
            "changes": {
                "type": "array", "minItems": 1, "maxItems": _MAX_CHANGES,
                "items": {"type": "object"},
                "description": (
                    "DOCX replace_text: op, paragraph, old_text, new_text, optionally table/row/column "
                    "(one-based; in a table paragraph is relative to the cell). DOCX append_paragraph: op, text. "
                    "XLSX set_cell: op, cell, value; set_formula: op, cell, formula; "
                    "append_row: op, values. XLSX changes may include sheet to override the default. "
                    "PDF select_pages: op, pages (one-based list, must be first); rotate_page: op, page, degrees; "
                    "fill_field: op, field, value (existing text field); append_pdf: op, path (another workspace PDF)."
                ),
            },
        },
        "required": ["action", "path"],
        "additionalProperties": False,
    }

    @classmethod
    def create(cls, ctx):
        return cls()

    async def execute(self, action: str, path: str, **options) -> str:
        from start_gateway import _gateway_paths

        if _gateway_paths is None:
            return self.error("The agent workspace is unavailable.")
        try:
            result = await asyncio.to_thread(_run, _gateway_paths[0], action, path, **options)
            return json.dumps(result, ensure_ascii=False)
        except DocumentFileError as error:
            return self.error(str(error))
        except Exception:
            return self.error("Could not process the document. Check its format and workspace path.")
