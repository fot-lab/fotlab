#!/usr/bin/env python3
"""Pack an APK into a Sony PMCA ``.1.spk`` using the vendored pmca-re toolchain.

This is the *same* conversion `pmca-console.py apk2spk` performs
(``pmca.spk.dump``). The console entry point is deliberately not used here:
importing it pulls in the whole USB / market / installer command tree
(pyusb, tlslite-ng, axmlparserpy), while ``apk2spk`` itself needs only
``pmca.spk``, whose single third-party dependency is pycryptodomex.

Usage:
    python pmca/tools/pack_spk.py <in.apk> <out.1.spk> [--pmca-re DIR]

``--pmca-re`` defaults to ``external/Sony-PMCA-RE`` relative to the repository
root (the parent of ``pmca/``), so CI and a local checkout agree.

Exit codes:
    0  ok
    2  bad usage
    3  pmca-re tree not found / not checked out
    4  input is not an APK (no ``PK`` zip magic)
    5  output is not a well-formed SPK (magic check)
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

SPK_MAGIC = b"1spk"
APK_MAGIC = b"PK"


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Convert an APK to a Sony PMCA .1.spk via external/Sony-PMCA-RE"
    )
    parser.add_argument("apk", type=Path, help="input .apk")
    parser.add_argument("spk", type=Path, help="output .1.spk")
    parser.add_argument(
        "--pmca-re",
        type=Path,
        default=None,
        help="path to the Sony-PMCA-RE checkout (default: <repo>/external/Sony-PMCA-RE)",
    )
    return parser.parse_args(argv)


def repo_root() -> Path:
    # <repo>/pmca/tools/pack_spk.py -> <repo>
    return Path(__file__).resolve().parents[2]


def main(argv: list[str]) -> int:
    args = parse_args(argv)

    pmca_re = (args.pmca_re or repo_root() / "external" / "Sony-PMCA-RE").resolve()
    if not (pmca_re / "pmca" / "spk" / "__init__.py").is_file():
        print(
            f"error: pmca-re not found at {pmca_re} "
            "(git submodule update --init external/Sony-PMCA-RE)",
            file=sys.stderr,
        )
        return 3

    if not args.apk.is_file():
        print(f"error: input apk not found: {args.apk}", file=sys.stderr)
        return 2

    apk_data = args.apk.read_bytes()
    if not apk_data.startswith(APK_MAGIC):
        print(f"error: {args.apk} is not an APK (missing zip magic)", file=sys.stderr)
        return 4

    # Import only the SPK codec from the vendored tree.
    sys.path.insert(0, str(pmca_re))
    try:
        from pmca import spk  # type: ignore[import-not-found]
    except ImportError as exc:  # pragma: no cover - environment issue
        print(
            f"error: cannot import pmca.spk ({exc}); "
            "install its dependency with: pip install pycryptodomex",
            file=sys.stderr,
        )
        return 3

    spk_data = spk.dump(apk_data)
    if not spk_data.startswith(SPK_MAGIC):
        print("error: pmca-re produced data without SPK magic", file=sys.stderr)
        return 5

    args.spk.parent.mkdir(parents=True, exist_ok=True)
    args.spk.write_bytes(spk_data)

    print(
        f"packed {args.apk.name} ({len(apk_data)} bytes) -> "
        f"{args.spk.name} ({len(spk_data)} bytes, magic {SPK_MAGIC.decode()!r})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))