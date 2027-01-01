"""Promote verified Docker image IDs. Reuse an existing tag only after inspection."""

import json
import subprocess
import time

from .plan import digest

IMAGETOOLS = ("docker", "buildx", "imagetools")


def command(*args):
    for attempt in range(3):
        result = subprocess.run(args, capture_output=True, check=False, timeout=1200)
        if result.returncode == 0:
            return result.stdout
        error = result.stderr.decode(errors="replace").strip()
        if args[:4] == (*IMAGETOOLS, "inspect") and error == f"ERROR: {args[-1]}: not found":
            return None
        if attempt == 2 or not any(
            token in error.lower()
            for token in (
                "timeout",
                "unexpected eof",
                "connection reset",
                "429",
                "500 internal",
                "502",
                "503",
                "504",
            )
        ):
            raise RuntimeError(f"{args[0]} {args[1]} failed: {error}")
        time.sleep(3 * (attempt + 1))


def inspect(ref):
    return command(*IMAGETOOLS, "inspect", "--raw", ref)


def pinned(ref, value):
    return ref.rsplit(":", 1)[0] + "@" + value


def check_manifest(ref, raw, targets, digests):
    data = json.loads(raw)
    if ref in targets["images"]:
        valid = (
            data.get("config", {}).get("digest") == targets["images"][ref]["id"]
            and bool(data.get("layers"))
            and "manifests" not in data
        )
    elif ref in targets["indexes"]:
        members = targets["indexes"][ref]
        actual = [
            (m["platform"]["os"], m["platform"]["architecture"], m["digest"]) for m in data["manifests"]
        ]
        valid = all(member in digests for member in members.values()) and sorted(actual) == sorted(
            ("linux", arch, digests[member]) for arch, member in members.items()
        )
    else:
        valid = digest(raw) == digests.get(targets["aliases"][ref])
    if not valid:
        raise ValueError(f"Conflicting registry tag {ref}")
    return digest(raw)


def publish(targets):
    refs = [*targets["images"], *targets["indexes"], *targets["aliases"]]
    digests = {}
    # Reject conflicts across the whole release before the first write.
    for ref in refs:
        raw = inspect(ref)
        if raw is not None:
            digests[ref] = check_manifest(ref, raw, targets, digests)
    for ref in refs:
        if ref in digests:
            continue
        raw = inspect(ref)
        if raw is None:
            if ref in targets["images"]:
                command("docker", "image", "tag", targets["images"][ref]["id"], ref)
                command("docker", "image", "push", ref)
            else:
                sources = (
                    targets["indexes"][ref].values()
                    if ref in targets["indexes"]
                    else [targets["aliases"][ref]]
                )
                command(*IMAGETOOLS, "create", "--tag", ref, *(pinned(s, digests[s]) for s in sources))
            raw = inspect(ref)
        if raw is None:
            raise ValueError(f"Missing tag after publication: {ref}")
        digests[ref] = check_manifest(ref, raw, targets, digests)
    return digests
