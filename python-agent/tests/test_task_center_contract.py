import json
from pathlib import Path


def test_task_center_rest_contract_examples_and_generated_types_are_shared():
    root = Path(__file__).resolve().parents[2]
    schema = json.loads((root / 'contracts/task-center.schema.json').read_text(encoding='utf-8'))
    cases = json.loads((root / 'contracts/task-center.cases.json').read_text(encoding='utf-8'))

    assert set(schema['$defs']) == {'TaskRecord', 'TaskOperation', 'TaskActionReceipt'}
    assert {case['schema'] for case in cases} == set(schema['$defs'])
    assert (root / 'frontend/src/api/generated/task-center.d.ts').is_file()


def test_rest_contract_generator_handles_open_json_objects():
    from scripts.export_stream_contract import ts_type

    assert ts_type({'type': 'object'}) == 'Record<string, unknown>'
