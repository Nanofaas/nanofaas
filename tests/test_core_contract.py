import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import core_contract as core


@pytest.mark.parametrize("target", ["a" * 40, "b" * 40])
def test_bad_duplicate_fails_the_same_case_for_either_target(target):
    report = core.verdict(dict(core.EXPECTED, duplicate=[201, None]), target)
    assert report["targetRevision"] == target
    assert not report["passed"]
    assert [c["id"] for c in report["cases"] if not c["passed"]] == ["duplicate"]


def test_registration_conflict_does_not_authorize_deletion():
    calls = []

    def send(path, data=None, method=None):
        calls.append((path, method))
        if data is None:
            return 404, {"error": "FUNCTION_NOT_FOUND"}, None
        return 409, {"error": "FUNCTION_ALREADY_EXISTS"}, None

    actual = {}
    core.exercise(send, "http://localhost/invoke", actual)
    assert len(calls) == 2
    assert actual["register"] == 409
    assert not core.verdict(actual, "a" * 40)["passed"]


def test_transport_failure_cleans_up_only_the_registered_name():
    created, deleted = [], []

    def send(path, data=None, method=None):
        if method == "DELETE":
            deleted.append(path)
            return 204, None, None
        if data is None:
            return 404, {"error": "FUNCTION_NOT_FOUND"}, None
        if created:
            raise TimeoutError
        created.append(path + "/" + data["name"])
        return 201, {}, None

    with pytest.raises(TimeoutError):
        core.exercise(send, "http://localhost/invoke", {})
    assert created == deleted
    assert len(created) == 1
