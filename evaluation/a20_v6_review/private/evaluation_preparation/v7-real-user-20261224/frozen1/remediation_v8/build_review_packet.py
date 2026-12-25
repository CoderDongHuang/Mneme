"""Create a blinded local review packet for the eight changed v7 answers."""

from __future__ import annotations

import hashlib
import json
import random
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
HERE = Path(__file__).resolve().parent


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    report = json.loads((HERE / "report.json").read_text(encoding="utf-8"))
    source_rows = {
        json.loads(line)["question"]: json.loads(line)
        for line in (ROOT / "replica" / "v7_chunks.jsonl").read_text(encoding="utf-8").splitlines()
    }
    records = []
    for index, record in enumerate(report["records"], 1):
        source = source_rows[record["question"]]
        records.append({
            "review_id": f"R{index:02d}",
            "question": record["question"],
            "candidate_answer": record["corrected_answer"],
            "evidence": [
                {"citation": citation, "text": chunk["content"]}
                for citation, chunk in enumerate(source["chunks"], 1)
            ],
            "review_fields": {
                "资料可答性": "",
                "答案正确性": "",
                "答案完整性": "",
                "证据支持": "",
                "关键依据或缺失点": "",
            },
        })
    random.Random(20261225).shuffle(records)
    packet = {
        "schema_version": "a20-v7-remediation-independent-review-1",
        "created_at": "2026-12-25",
        "local_only": True,
        "instructions": [
            "复核者不得参与本批整改答案的编写或初始核对。",
            "逐题只依据问题、候选答案和所列证据判断，不参考原 v7 盲审结果。",
            "可答题需分别判断正确性、完整性和证据支持。",
            "若发现任何限定词、数字、单位、时间起止、代码分支或子问遗漏，请在关键依据或缺失点中写明。",
            "完成后声明未参与本批整改答案编写或初始核对。",
        ],
        "independence_declaration": "",
        "source_report_sha256": sha256(HERE / "report.json"),
        "items": records,
    }
    (HERE / "independent_review_packet.json").write_text(json.dumps(packet, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = [
        "# v7 质量整改独立复核包",
        "",
        "本包只包含八道修改后答案、对应问题和必要证据。冻结 v7 原盲审结果未放入本包。",
        "",
        "请逐题填写资料可答性、答案正确性、答案完整性、证据支持和关键依据或缺失点，并在末尾填写独立性声明。",
        "",
        f"整改报告摘要 SHA-256：`{packet['source_report_sha256']}`",
        "",
    ]
    for item in records:
        lines.extend([f"## {item['review_id']}", "", f"**问题**  {item['question']}", "", f"**候选答案**  {item['candidate_answer']}", "", "**证据**"])
        for evidence in item["evidence"]:
            lines.extend([f"- [{evidence['citation']}]", "", "```text", evidence["text"], "```", ""])
        lines.extend([
            "**填写**",
            "- 资料可答性：",
            "- 答案正确性：",
            "- 答案完整性：",
            "- 证据支持：",
            "- 关键依据或缺失点：",
            "",
        ])
    lines.extend(["## 独立性声明", "", "复核者确认未参与本批整改答案编写或初始核对：", ""])
    (HERE / "independent_review_packet.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"created {len(records)} review items")


if __name__ == "__main__":
    main()
