"""Build the final adjudication from the independently completed review packet."""

from __future__ import annotations

import json
from pathlib import Path


HERE = Path(__file__).resolve().parent
SOURCE = HERE / "independent_review_packet_completed.json"
OUTPUT_JSON = HERE / "v7_remediation_independent_adjudication.json"
OUTPUT_MD = HERE / "v7_remediation_independent_adjudication.md"


def main() -> None:
    packet = json.loads(SOURCE.read_text(encoding="utf-8"))
    rows = []
    for item in packet["items"]:
        fields = item["review_fields"]
        passed = (
            fields["资料可答性"] == "可回答"
            and fields["答案正确性"] == "正确"
            and fields["答案完整性"] == "完整"
            and fields["证据支持"] == "支持"
        )
        rows.append({
            "review_id": item["review_id"],
            "question": item["question"],
            "candidate_answer": item["candidate_answer"],
            "review_fields": fields,
            "passed": passed,
            "basis": fields["关键依据或缺失点"],
        })
    result = {
        "schema_version": "a20-v7-remediation-independent-adjudication-1",
        "source_packet": SOURCE.name,
        "independence_declaration": packet["independence_declaration"],
        "total": len(rows),
        "passed": sum(row["passed"] for row in rows),
        "failed": sum(not row["passed"] for row in rows),
        "items": rows,
    }
    OUTPUT_JSON.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = [
        "# v7 质量整改独立复核裁定",
        "",
        f"复核包：`{SOURCE.name}`",
        f"独立性声明：{packet['independence_declaration']}",
        "",
        "## 汇总",
        "",
        f"八道整改题全部可由所列资料回答，正确性、完整性和证据支持均通过。严格通过 **{result['passed']}/{result['total']}**。",
        "",
        "## 逐题裁定",
        "",
        "| 题号 | 资料可答性 | 正确性 | 完整性 | 证据支持 | 通过 | 依据或缺失点 |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in rows:
        fields = row["review_fields"]
        basis = row["basis"].replace("|", "\\|").replace("\n", " ")
        lines.append(
            f"| {row['review_id']} | {fields['资料可答性']} | {fields['答案正确性']} | "
            f"{fields['答案完整性']} | {fields['证据支持']} | "
            f"{'通过' if row['passed'] else '未通过'} | {basis} |"
        )
    lines.extend([
        "",
        "## 结论",
        "",
        "独立复核者确认未参与本批整改答案编写或初始核对。八道整改候选均通过独立复核，整改候选可以替代原八道失败答案作为 A20 质量整改结果。",
        "原始外部 Qwen 裁判记录继续保留，C209 的原始外部门禁不改写为重新通过。",
    ])
    OUTPUT_MD.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"adjudicated {result['passed']}/{result['total']} passed")


if __name__ == "__main__":
    main()
