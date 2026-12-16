"""Check CLI capability fixtures without building the distributions."""

import runpy
from pathlib import Path

import yaml


def test_replica_operations_require_a_managed_provider():
    verifier = runpy.run_path(str(Path(__file__).parents[1] / "verify-cli-api.py"))
    documents = verifier["load_documents"]()
    verifier["verify_route_matrix"](documents)
    path = "/v1/functions/{name}/replicas"
    for recipe in ("cli-core", "cli-admin", "cli-offload"):
        spec = yaml.safe_load(verifier["capability_document"](recipe, documents))
        if recipe == "cli-offload":
            assert {"get", "put"} <= spec["paths"][path].keys()
        else:
            assert path not in spec["paths"]
