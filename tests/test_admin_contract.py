from pathlib import Path
import sys

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))


def test_admin_pair():
    profiles = yaml.safe_load((ROOT / "bom.yaml").read_text())["profiles"]
    for role, mode in (("java", "jvm"), ("rust", "rust")):
        recipe = yaml.safe_load((ROOT / profiles["forecasting-p2p"][role]).read_text())
        assert recipe["controlPlane"]["modules"] == ["forecasting", "p2p-discovery"]
        assert recipe["controlPlane"]["build"]["mode"] == recipe["cli"]["build"]["mode"] == mode


def test_api_is_owned_by_the_selected_modules():
    from admin_contract import check_document, TRACE, CONFIG

    fields = {"generation": {"type": "integer", "format": "int64"}, "unit": {"type": "string"}}
    schemas = {
        "ForecastTrace": {"properties": {
            "schemaVersion": {"type": "integer"},
            "revision": {"type": "integer", "format": "int64"},
            "entries": {"items": {"properties": fields}},
        }},
        "P2pConfigPatch": {"additionalProperties": False},
    }
    paths = {TRACE: {verb: {"responses": {"404": {}}} for verb in ["get", "put"]},
             CONFIG: {"get": {}, "patch": {}}}
    doc = {"paths": paths, "components": {"schemas": schemas}}
    selected = ["forecasting", "p2p-discovery"]
    check_document(doc, selected)
    with pytest.raises(ValueError, match="excluded"):
        check_document(doc, [])
    del schemas["P2pConfigPatch"]["additionalProperties"]
    with pytest.raises(ValueError, match="unknown settings"):
        check_document(doc, selected)
    fields["generation"].pop("format")
    with pytest.raises(ValueError, match="64-bit"):
        check_document(doc, selected)


def test_disabled_and_excluded_are_distinct():
    from admin_contract import probe_admin, CONFIG

    def missing(path, *args, **kwargs):
        return 404, {"error": "NOT_FOUND"}, None

    assert probe_admin(missing, [], False)["patch"][0] == 404
    with pytest.raises(ValueError, match="PATCH"):
        probe_admin(missing, ["p2p-discovery"], False)

    def hidden(path, *args, **kwargs):
        return (404, None, None) if path == CONFIG else missing(path)

    probe_admin(hidden, ["p2p-discovery"], False)
    with pytest.raises(ValueError, match="GET"):
        probe_admin(hidden, ["forecasting"], True)


def test_partial_patch_is_a_failure_even_if_both_servers_agree():
    from admin_contract import probe_admin, CONFIG

    views = iter([False, True])

    def partial(path, data=None, method=None, **kwargs):
        if path != CONFIG:
            return 404, {"error": "NOT_FOUND"}, None
        if method == "PATCH":
            assert data == {"shareImages": True, "unknownKey": 1}
            return 400, {"error": "unknown setting: unknownKey"}, None
        return 200, {"effective": {"shareImages": next(views)}, "overrides": {}}, None

    with pytest.raises(ValueError, match="state"):
        probe_admin(partial, ["p2p-discovery"], True)
