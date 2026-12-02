"""Bounded parser diagnostics, independent of embeddings and persistent indexes."""
from app.knowledge.document_parser import PARSER_VERSION


def build_ingestion_report(parsed, valid_chunks, content_hash, indexed_at, report):
    if report is None:
        return
    warnings = [item.metadata["parse_warning"] for item in parsed if "parse_warning" in item.metadata]
    page_previews = {item.metadata["page_preview"]["page"]: item.metadata["page_preview"]
                     for item in parsed if "page_preview" in item.metadata}
    report.update({"parser_version": PARSER_VERSION, "content_sha256": content_hash,
                   "indexed_at": indexed_at, "warnings": warnings,
                   "status": "partial" if warnings else "done"})
    budget = 2_000_000
    for item in parsed:
        if not item.page_content.strip():
            continue
        page = int(item.metadata.get("page") or 1)
        preview = page_previews.setdefault(page, {"page": page, "text": "", "ocr_regions": []})
        preview.setdefault("blocks", [])
        content = item.page_content[:max(0, budget)]
        budget -= len(content)
        preview["blocks"].append({"type": item.metadata.get("chunk_type", "text"),
                                  "section": item.metadata.get("section", ""), "content": content,
                                  "region": item.metadata.get("visual_region", "")})
        if not preview.get("text"):
            preview["text"] = content
    # Keep preview storage bounded; expose truncation rather than silently claiming completeness.
    truncated = budget <= 0
    text_budget = 2_000_000
    region_budget = 50_000
    for preview in page_previews.values():
        text = preview.get("text", "")
        regions = preview.get("ocr_regions", [])
        preview["text"] = text[:min(100_000, text_budget)]
        preview["ocr_regions"] = regions[:min(10000, region_budget)]
        preview["truncated"] = len(text) > len(preview["text"]) or len(regions) > len(preview["ocr_regions"])
        truncated = truncated or preview["truncated"]
        text_budget -= len(preview["text"])
        region_budget -= len(preview["ocr_regions"])
    report["pages"] = list(page_previews.values())
    report["page_count"] = len(page_previews)
    report["chunk_count"] = len(valid_chunks)
    report["preview_truncated"] = truncated
    report["chunks"] = [{"index": index, "page": chunk.metadata.get("page", 1),
                         "type": chunk.metadata.get("chunk_type", "text"),
                         "content": chunk.page_content[:4000]} for index, chunk in enumerate(valid_chunks[:500])]
    report["chunks_truncated"] = len(valid_chunks) > 500 or any(len(chunk.page_content) > 4000 for chunk in valid_chunks[:500])
