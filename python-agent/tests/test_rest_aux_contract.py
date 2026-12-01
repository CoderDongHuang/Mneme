import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def matches(schema, value, definitions):
    if "$ref" in schema:
        return matches(definitions[schema["$ref"].rsplit("/", 1)[-1]], value, definitions)
    if "anyOf" in schema:
        return any(matches(choice, value, definitions) for choice in schema["anyOf"])
    if "const" in schema and value != schema["const"]:
        return False
    if "type" in schema:
        expected = schema["type"]
        actual = "null" if value is None else "boolean" if isinstance(value, bool) else "integer" if isinstance(value, int) else "number" if isinstance(value, (int, float)) else "array" if isinstance(value, list) else "object" if isinstance(value, dict) else "string"
        if expected == "number" and actual == "integer":
            actual = expected
        if actual != expected:
            return False
    if "enum" in schema and value not in schema["enum"]:
        return False
    if isinstance(value, str) and (len(value) < schema.get("minLength", 0) or len(value) > schema.get("maxLength", len(value))):
        return False
    if isinstance(value, (int, float)) and value < schema.get("minimum", value):
        return False
    if isinstance(value, dict):
        if any(key not in value for key in schema.get("required", [])):
            return False
        properties = schema.get("properties", {})
        additional = schema.get("additionalProperties", True)
        for key, item in value.items():
            if key in properties:
                if not matches(properties[key], item, definitions):
                    return False
            elif additional is False or (isinstance(additional, dict) and not matches(additional, item, definitions)):
                return False
        return True
    if isinstance(value, list) and "items" in schema:
        return all(matches(schema["items"], item, definitions) for item in value)
    return True


def test_rest_aux_cases_match_shared_schema():
    schema = json.loads((ROOT / "contracts/rest-aux.schema.json").read_text(encoding="utf-8"))
    cases = json.loads((ROOT / "contracts/rest-aux.cases.json").read_text(encoding="utf-8"))
    for case in cases:
        assert matches(schema["$defs"][case["schema"]], case["data"], schema["$defs"]) is case["valid"]
