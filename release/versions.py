"""Stable platform versions and the image tags actually available to consumers."""

import re
from dataclasses import asdict, dataclass
from pathlib import Path

import yaml

DESTINATION = "ghcr.io/miciav/nanofaas"
CHART = Path("deploy/helm/nanofaas")
IMAGE_VERSIONS = Path("release/images.yaml")
FIRST_RELEASE = "0.25.0"
VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")
BUMPS = ("major", "minor", "patch")


def version_number(value: str) -> tuple[int, int, int]:
    if not isinstance(value, str) or not VERSION.fullmatch(value):
        raise ValueError(f"Expected a stable version, got {value!r}")
    major, minor, patch = value.split(".")
    return int(major), int(minor), int(patch)


def next_version(previous: str, requested: str | None) -> str:
    version = bump(previous) if requested is None else requested
    if version_number(version) <= version_number(previous):
        raise ValueError(f"Expected a newer version than {previous}")
    return version


def bump(version: str, part: str = "minor") -> str:
    fields = list(version_number(version))
    i = BUMPS.index(part)
    fields[i] += 1
    fields[i + 1 :] = [0] * (2 - i)
    return ".".join(map(str, fields))


@dataclass(frozen=True)
class ImageVersions:
    """The platform release that last published each family of images."""

    java: str
    functions: str
    watchdog: str

    @classmethod
    def from_yaml(cls, raw: bytes | None, version: str):
        if raw is None:
            # The first platform tag shipped every image before this manifest existed.
            if version != FIRST_RELEASE:
                raise ValueError(f"Missing {IMAGE_VERSIONS} for release {version}")
            return cls(version, version, version)
        data = yaml.safe_load(raw)
        if not isinstance(data, dict) or set(data) != {"java", "functions", "watchdog"}:
            raise ValueError(f"Invalid {IMAGE_VERSIONS}")
        for value in data.values():
            if version_number(value) > version_number(version):
                raise ValueError(f"Future image version {value}")
        return cls(**data)

    @classmethod
    def read(cls, root: Path, version: str):
        path = root / IMAGE_VERSIONS
        return cls.from_yaml(path.read_bytes() if path.exists() else None, version)

    def advance(self, changed: set[str], version: str):
        return ImageVersions(
            **{owner: version if owner in changed else old for owner, old in asdict(self).items()}
        )

    def for_image(self, name: str) -> str:
        if name == "control-plane":
            return self.java
        if name == "watchdog":
            return self.watchdog
        return self.functions


def demo_updates(root: Path, images: ImageVersions) -> dict:
    values = yaml.safe_load((root / CHART / "values.yaml").read_bytes())
    updates = {}
    for i, demo in enumerate(values["demos"]["functions"]):
        repo, _, tag = demo["image"].rpartition(":")
        if repo.startswith(DESTINATION + "/") and tag != f"v{images.functions}":
            updates["demos", "functions", i, "image"] = f"{repo}:v{images.functions}"
    return updates


def validate_chart(root, version, images):
    metadata = yaml.safe_load((root / CHART / "Chart.yaml").read_bytes())
    if (metadata["version"], metadata["appVersion"]) != (version, images.java):
        raise ValueError("Chart and control-plane versions disagree with the release")
    if demo_updates(root, images):
        raise ValueError("Stale function image tags in the Helm chart")
