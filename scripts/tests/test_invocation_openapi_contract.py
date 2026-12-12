"""Keep the published invocation API aligned with the control-plane wire format."""

from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]


def test_invocation_routes_publish_json_only_envelopes_and_input_constraints():
    document = yaml.safe_load((ROOT / "openapi/core.yaml").read_text())
    paths = document["paths"]
    schemas = document["components"]["schemas"]

    for suffix in ("invoke", "enqueue"):
        operation = paths[f"/v1/functions/{{name}}:{suffix}"]["post"]
        request = operation["requestBody"]
        assert request["required"] is True
        assert set(request["content"]) == {"application/json", "application/*+json"}
        assert request["content"]["application/json"]["schema"] == {
            "$ref": "#/components/schemas/InvocationRequest"
        }
        assert request["content"]["application/*+json"]["schema"] == {
            "$ref": "#/components/schemas/InvocationRequest"
        }
        for status in ("400", "415"):
            assert operation["responses"][status]["content"]["application/json"]["schema"] == {
                "$ref": "#/components/schemas/ApiError"
            }

    invocation_request = schemas["InvocationRequest"]
    assert "input" in invocation_request["required"]
    input_schema = invocation_request["properties"]["input"]
    assert {schema["type"] for schema in input_schema["oneOf"]} == {
        "object", "array", "string", "number", "boolean"
    }
    assert all(schema["type"] != "null" for schema in input_schema["oneOf"])

    success = paths["/v1/functions/{name}:invoke"]["post"]["responses"]["200"]
    assert set(success["content"]) == {"application/json"}
    assert success["content"]["application/json"]["schema"] == {
        "$ref": "#/components/schemas/InvocationResponse"
    }

    enqueue = paths["/v1/functions/{name}:enqueue"]["post"]
    assert "501" in enqueue["responses"] and "202" not in enqueue["responses"]
    module = yaml.safe_load((ROOT / "platform/modules/async-queue/openapi.yaml").read_text())
    overlay = next(item for item in module["x-nanofaas-overlays"]
                   if item["operationId"] == enqueue["operationId"])
    responses = overlay["patch"]["responses"]
    assert responses["501"] is None
    assert responses["202"]["content"]["application/json"]["schema"] == {
        "$ref": "#/components/schemas/EnqueueResponse"
    }

    response_schema = schemas["InvocationResponse"]
    assert response_schema["properties"]["output"]["description"]
    assert response_schema["properties"]["encoding"]["type"] == "string"
    assert "base64" in response_schema["properties"]["encoding"]["description"].lower()
