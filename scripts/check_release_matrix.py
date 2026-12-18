"""Join the six reports already checked against Docker on their original workers."""
import argparse
from hashlib import sha256
import json
from pathlib import Path

import yaml


def verify_matrix(root, reports, revision):
    version = yaml.safe_load((root / "bom.yaml").read_bytes())["sources"]["java"]["version"]
    registry = "127.0.0.1:5000/nanofaas"
    all_refs = set()
    for arch in ("amd64", "arm64"):
        for flavor in ("default", "jvm", "native"):
            path = reports / f"release-{arch}-{flavor}" / "distribution.json"
            if not path.is_file():
                raise ValueError(f"Missing worker report: {path}")
            data = json.loads(path.read_bytes())
            raw = (root / "recipes/release" / f"{flavor}.yaml").read_bytes()
            profile = yaml.safe_load(raw)
            tag = f"v{version}-{arch}" + ("" if flavor == "default" else f"-{flavor}")
            expected = {"name": f"release-{flavor}", "schemaVersion": 3, "sha256": sha256(raw).hexdigest()}
            if (data["schemaVersion"] != 2 or data["recipe"] != expected
                    or data["source"]["revision"] != revision or data["source"]["dirty"] is not False
                    or (data["architecture"], data["tag"], data["registry"]) != (arch, tag, registry)):
                raise ValueError(f"Wrong release identity in {path}")
            items = [profile["controlPlane"], *profile["functions"], *profile["services"]]
            wanted = [f"{registry}/{item['container']['image']}:{tag}" for item in items if "container" in item]
            refs = [row["image"]["reference"] for row in data["components"] if row["image"] is not None]
            if (len(data["components"]) != len(items) or sorted(refs) != sorted(wanted)
                    or len(refs) != len(set(refs)) or all_refs.intersection(refs)):
                raise ValueError(f"Wrong image inventory in {path}")
            all_refs.update(refs)
    return all_refs


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", type=Path)
    parser.add_argument("revision")
    args = parser.parse_args()
    refs = verify_matrix(Path(__file__).resolve().parents[1], args.reports, args.revision)
    print(f"Verified six worker reports for {args.revision} with {len(refs)} unique references")
