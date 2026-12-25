"""Recover deleted prompt/evidence text while preserving the completed review fields."""

from __future__ import annotations

import json
import re
from pathlib import Path


HERE = Path(__file__).resolve().parent
SOURCE_JSON = HERE / "independent_review_packet.json"
RETURN_MD = HERE / "independent_review_packet.md"
BACKUP_MD = HERE / "independent_review_packet_filled_return.md"
COMPLETED_JSON = HERE / "independent_review_packet_completed.json"
RECOVERED_MD = HERE / "independent_review_packet_recovered.md"


FIELD_NAMES = ["资料可答性", "答案正确性", "答案完整性", "证据支持", "关键依据或缺失点"]


def parse_return(markdown: str) -> tuple[dict[str, dict[str, str]], str]:
    sections = re.split(r"(?m)^## (R\d{2})\s*$", markdown)
    fields: dict[str, dict[str, str]] = {}
    for index in range(1, len(sections), 2):
        review_id = sections[index]
        body = sections[index + 1]
        values = {}
        for field in FIELD_NAMES:
            match = re.search(rf"(?m)^- {re.escape(field)}：([^\n]*)$", body)
            values[field] = match.group(1).strip() if match else ""
        fields[review_id] = values
    declaration_match = re.search(r"(?ms)^## 独立性声明\s*(.*)$", markdown)
    declaration = declaration_match.group(1).strip() if declaration_match else ""
    return fields, declaration


def render(packet: dict, fields: dict[str, dict[str, str]], declaration: str) -> str:
    lines = [
        "# v7 质量整改独立复核包",
        "",
        "本包包含八道修改后答案、对应问题、必要证据和独立复核填写结果。原冻结 v7 盲审结果未放入本包。",
        "",
        f"整改报告摘要 SHA-256：`{packet['source_report_sha256']}`",
        "",
    ]
    for item in packet["items"]:
        review_id = item["review_id"]
        lines.extend([
            f"## {review_id}",
            "",
            f"**问题**  {item['question']}",
            "",
            f"**候选答案**  {item['candidate_answer']}",
            "",
            "**证据**",
        ])
        for evidence in item["evidence"]:
            lines.extend([f"- [{evidence['citation']}]"])
            lines.extend(["", "```text", evidence["text"], "```", ""])
        values = fields.get(review_id, {})
        lines.extend([
            "**独立复核填写**",
            f"- 资料可答性：{values.get('资料可答性', '')}",
            f"- 答案正确性：{values.get('答案正确性', '')}",
            f"- 答案完整性：{values.get('答案完整性', '')}",
            f"- 证据支持：{values.get('证据支持', '')}",
            f"- 关键依据或缺失点：{values.get('关键依据或缺失点', '')}",
            "",
        ])
    lines.extend(["## 独立性声明", "", declaration, ""])
    return "\n".join(lines)


def main() -> None:
    packet = json.loads(SOURCE_JSON.read_text(encoding="utf-8"))
    current = RETURN_MD.read_text(encoding="utf-8")
    if not BACKUP_MD.exists():
        BACKUP_MD.write_text(current, encoding="utf-8")
    fields, declaration = parse_return(current)
    missing = [
        f"{review_id}:{field}"
        for review_id in [item["review_id"] for item in packet["items"]]
        for field in FIELD_NAMES
        if not fields.get(review_id, {}).get(field)
    ]
    if missing or "确认" not in declaration:
        raise SystemExit(f"incomplete review return: {missing}; declaration={declaration!r}")
    completed = json.loads(json.dumps(packet, ensure_ascii=False))
    for item in completed["items"]:
        item["review_fields"] = fields[item["review_id"]]
    completed["independence_declaration"] = declaration
    COMPLETED_JSON.write_text(json.dumps(completed, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    recovered = render(packet, fields, declaration)
    RECOVERED_MD.write_text(recovered, encoding="utf-8")
    RETURN_MD.write_text(recovered, encoding="utf-8")
    print(f"recovered {len(completed['items'])} review items")
    print(f"backup={BACKUP_MD.name}")
    print(f"completed={COMPLETED_JSON.name}")


if __name__ == "__main__":
    main()
