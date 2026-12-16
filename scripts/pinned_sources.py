"""Shared guards for cross-repository runtime probes."""
import subprocess

import yaml


def verify_checkout(path, pin):
    def git(*args):
        return subprocess.check_output(["git", "-C", path, *args], text=True).strip()
    if git("rev-parse", "HEAD") != pin["rev"] or git("status", "--porcelain"):
        raise ValueError(f"{path} must be a clean checkout of {pin['rev']}")


def verify_sdk_version(sdks, pin):
    if yaml.safe_load((sdks / "catalog.yaml").read_text())["version"] != pin["version"]:
        raise ValueError("SDK version differs from the platform BOM")
