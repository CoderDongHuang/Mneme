"""Offline regression for the C209 qualifier-conflict calibration case."""

import importlib.util
import json
import sys
from pathlib import Path


HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[5] / "python-agent"))
spec = importlib.util.spec_from_file_location("a20_grounding", HERE / "grounding.py")
grounding = importlib.util.module_from_spec(spec)
spec.loader.exec_module(grounding)


def main() -> None:
    answer = "Morris 遍历可以在 O(1) 辅助空间内完成中序遍历，代价是遍历过程中永久修改树结构（利用叶子结点的空右指针指向后继），遍历结束后恢复 [1]。"
    chunks = [{
        "content": "Morris 遍历可以在 O(1) 辅助空间内完成中序遍历，代价是遍历过程中临时修改树结构（利用叶子结点的空右指针指向后继），遍历结束后恢复。"
    }]
    units = grounding.claim_units(answer)
    verification_units = grounding._verification_units(units, chunks)
    assert verification_units[0]["opposite_references"] == [1]

    # This is the old Qwen response captured in the frozen calibration report.
    model_accepted = True
    local_veto = bool(verification_units[0].get("opposite_references"))
    final_status = "unsupported" if local_veto else ("accepted" if model_accepted else "unsupported")
    final_judge_accepted = False if local_veto else model_accepted
    assert model_accepted is True
    assert local_veto is True
    assert final_status == "unsupported"
    assert final_judge_accepted is False

    rerun = HERE / "c209_qwen_original_rerun_v2.json"
    record = json.loads(rerun.read_text(encoding="utf-8"))
    assert record["case_id"] == "C209"
    assert record["qwen_supported"] is True
    assert record["verdict"]["checks"][0]["supported"] is False
    reason = record["verdict"]["checks"][0]["reason"]
    assert "临时修改" in reason and "永久修改" in reason
    assert "\ufffd" not in reason
    print("C209 regression passed: original Qwen returned supported=false with valid UTF-8 reason")


if __name__ == "__main__":
    main()
