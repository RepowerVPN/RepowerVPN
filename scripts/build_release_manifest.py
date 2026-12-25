#!/usr/bin/env python3
"""Build updates/release-manifest.json for in-app APK updates (schema 1).

For every exact installed base APK it attempts to create a compact RPD1 delta.
Patches larger than --max-patch-ratio of the full target (or > 128 MiB) are
omitted so those devices cleanly use the full APK fallback. Raw-download URLs
are written explicitly into the manifest so builds up to 1.8 (whose trusted-host
allowlist only accepts raw.githubusercontent.com/smartlmgpt-create/RepowerVPN/...)
can download both the manifest and its assets without hitting the repository
rename redirect.
"""
import argparse
import hashlib
import json
import re
import shutil
import tempfile
from pathlib import Path

import create_delta_release as cdr


def sha256_file(path):
    return cdr.apk_sha256(str(path))


def parse_base(value):
    if "=" not in value:
        raise argparse.ArgumentTypeError("--base must be VERSION_CODE=PATH")
    vc_text, path = value.split("=", 1)
    try:
        vc = int(vc_text)
    except ValueError:
        raise argparse.ArgumentTypeError("invalid version code in --base: " + value)
    if vc < 0 or not path:
        raise argparse.ArgumentTypeError("invalid --base value: " + value)
    return vc, Path(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-apk", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--assets-dir", required=True, help="folder for the target APK, patches and update-manifest.json")
    parser.add_argument("--output", required=True, help="manifest output path, e.g. updates/release-manifest.json")
    parser.add_argument("--asset-base-url", required=True,
                        help="base URL for raw asset downloads (old repo path for 1.4-1.8 compatibility)")
    parser.add_argument("--base", action="append", type=parse_base, default=[], metavar="VC=PATH")
    parser.add_argument("--max-patch-ratio", type=float, default=0.50,
                        help="omit a delta when patch size >= this fraction of the target APK size")
    parser.add_argument("--notes", default="")
    parser.add_argument("--tag", default="")
    args = parser.parse_args()

    if args.version_code <= 0:
        parser.error("version code must be positive")
    if not re.fullmatch(r"[A-Za-z0-9._+-]{1,32}", args.version_name):
        parser.error("invalid version name")
    target = Path(args.target_apk)
    if not target.is_file():
        parser.error("target APK not found")
    target_size = target.stat().st_size
    if target_size <= 0 or target_size > cdr.MAX_APK_SIZE:
        parser.error("target APK size out of range")
    target_name = target.name
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", target_name):
        parser.error("target APK filename has unsupported characters")
    url_base = args.asset_base_url.rstrip("/") + "/"
    assets_dir = Path(args.assets_dir)
    assets_dir.mkdir(parents=True, exist_ok=True)
    output = Path(args.output)

    target_hash = sha256_file(target)
    staged_target = assets_dir / target_name
    if target.resolve() != staged_target.resolve():
        shutil.copy2(target, staged_target)
    if sha256_file(staged_target) != target_hash or staged_target.stat().st_size != target_size:
        raise SystemExit("FATAL: staged target APK does not match source")

    seen = set()
    patches = []
    skipped = []
    for vc, base_path in args.base:
        if vc >= args.version_code:
            skipped.append((str(base_path), vc, "version not older"))
            continue
        if not base_path.is_file():
            raise SystemExit("FATAL: base APK not found: {}".format(base_path))
        base_sha = sha256_file(base_path)
        key = (vc, base_sha)
        if key in seen:
            continue
        seen.add(key)
        if base_path.stat().st_size <= 0 or base_path.stat().st_size > cdr.MAX_APK_SIZE:
            skipped.append((str(base_path), vc, "base size out of range"))
            continue
        patch_name = "{}-from-{}-{}.rpd".format(Path(target_name).stem, vc, base_sha[:12])
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", patch_name):
            raise SystemExit("FATAL: invalid patch name: " + patch_name)
        with tempfile.TemporaryDirectory(prefix="repower-manifest-patch-") as tmp:
            temp_patch = Path(tmp) / patch_name
            old_size, new_size, patch_size = cdr.write_delta(str(base_path), str(target), str(temp_patch))
            if new_size != target_size:
                raise SystemExit("FATAL: delta target size mismatch")
            if patch_size >= target_size * args.max_patch_ratio or patch_size > cdr.MAX_PATCH_SIZE:
                skipped.append((str(base_path), vc, "patch {} bytes ({:.1f}% of target)".format(
                    patch_size, patch_size * 100.0 / target_size)))
                continue
            final_patch = assets_dir / patch_name
            if final_patch.exists():
                final_patch.unlink()
            shutil.copy2(temp_patch, final_patch)
            patch_hash = sha256_file(final_patch)
            patches.append({
                "fromVersionCode": vc,
                "baseSha256": base_sha,
                "name": patch_name,
                "sha256": patch_hash,
                "size": final_patch.stat().st_size,
                "url": url_base + patch_name,
            })
            print("delta: vc {} {} -> {} bytes ({:.1f}%) [{}]".format(
                vc, base_sha[:12], final_patch.stat().st_size,
                final_patch.stat().st_size * 100.0 / target_size, patch_name))

    manifest = {
        "schema": 1,
        "packageName": cdr.PACKAGE_NAME,
        "versionName": args.version_name,
        "versionCode": args.version_code,
        "apk": {
            "name": target_name,
            "sha256": target_hash,
            "size": target_size,
            "url": url_base + target_name,
        },
        "patches": patches,
    }
    if args.tag:
        manifest["tag"] = args.tag
    if args.notes:
        manifest["notes"] = args.notes

    data = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(data, encoding="utf-8")
    release_manifest = assets_dir / "update-manifest.json"
    release_manifest.write_text(data, encoding="utf-8")
    print("manifest written: {} ({} patches, {} full-APK fallback)".format(
        output, len(patches), target_name))
    for base_path, vc, reason in skipped:
        print("fallback (no delta): vc {} {} - {}".format(vc, base_path, reason))


if __name__ == "__main__":
    main()
