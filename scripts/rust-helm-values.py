#!/usr/bin/env python3
"""Generate Helm values from a Rust control-plane artifact manifest."""

import argparse
import json
from pathlib import Path

from helm_values import chart_values, rust_manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact_dir", type=Path)
    parser.add_argument("--repository", required=True, help="image repository without a tag")
    parser.add_argument("--tag", required=True, help="image tag")
    parser.add_argument("--module-capabilities", type=Path, help="JSON mapping for external module identities")
    args = parser.parse_args()
    try:
        manifest = rust_manifest(args.artifact_dir)
        values = chart_values("rust", args.repository, args.tag, manifest["effectiveModules"], args.module_capabilities)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{parser.prog}: {error}\n")
    print(json.dumps(values, indent=2))


if __name__ == "__main__":
    main()
