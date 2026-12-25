#!/usr/bin/env python3
"""Create a compact, verifiable delta manifest for a GitHub APK release."""
import argparse
import hashlib
import json
import math
import os
import re
import struct
import zlib

BLOCK_SIZE = 16 * 1024
ANCHOR_SIZE = 64
ANCHOR_STRIDE = 256
MAX_PATCH_RATIO = 0.90
MAX_PATCH_SIZE = 128 * 1024 * 1024
MAX_APK_SIZE = 256 * 1024 * 1024
PACKAGE_NAME = "io.repower.vpn"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def apk_sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def anchor_index(data):
    """
    Index short anchors at a fixed stride over the base APK.

    A target 16 KiB block can start at any byte offset in the base (for example a
    native .so compressed stream living at a different ZIP offset), so hashing
    whole blocks at fixed base offsets misses most matches. Instead hash a 64-byte
    window every ANCHOR_STRIDE bytes; trying all ANCHOR_STRIDE relative offsets in
    each target block guarantees that one window lines up with an indexed base
    anchor regardless of alignment.
    """
    index = {}
    limit = len(data) - ANCHOR_SIZE + 1
    for offset in range(0, limit, ANCHOR_STRIDE):
        digest = hashlib.sha256(data[offset:offset + ANCHOR_SIZE]).digest()
        index.setdefault(digest, offset)
    return index


def matching_offset(old, block, anchors, same_offset):
    size = len(block)
    old_limit = len(old) - size
    if 0 <= same_offset <= old_limit and old[same_offset:same_offset + size] == block:
        return same_offset
    if size >= ANCHOR_SIZE:
        max_shift = min(ANCHOR_STRIDE, size - ANCHOR_SIZE + 1)
        for shift in range(max_shift):
            digest = hashlib.sha256(block[shift:shift + ANCHOR_SIZE]).digest()
            base_offset = anchors.get(digest)
            if base_offset is not None and base_offset >= shift:
                offset = base_offset - shift
                if offset <= old_limit and old[offset:offset + size] == block:
                    return offset
    return None


def write_delta(old_path, new_path, patch_path):
    if os.path.getsize(old_path) <= 0 or os.path.getsize(old_path) > MAX_APK_SIZE:
        raise ValueError("base APK size is outside the supported range")
    if os.path.getsize(new_path) <= 0 or os.path.getsize(new_path) > MAX_APK_SIZE:
        raise ValueError("target APK size is outside the supported range")
    with open(old_path, "rb") as stream:
        old = stream.read()
    with open(new_path, "rb") as stream:
        new = stream.read()
    if not old or not new:
        raise ValueError("base and target APKs must not be empty")

    anchors = anchor_index(old)
    command_count = math.ceil(len(new) / BLOCK_SIZE)
    with open(patch_path, "wb") as patch:
        patch.write(b"RPD1")
        patch.write(struct.pack(">QQII", len(old), len(new), BLOCK_SIZE, command_count))
        for start in range(0, len(new), BLOCK_SIZE):
            block = new[start:start + BLOCK_SIZE]
            offset = matching_offset(old, block, anchors, start)
            if offset is not None:
                patch.write(b"\x00")
                patch.write(struct.pack(">QI", offset, len(block)))
                continue

            compressed = zlib.compress(block, level=9)
            if len(compressed) < len(block):
                payload, encoding = compressed, 1
            else:
                payload, encoding = block, 0
            patch.write(b"\x01")
            patch.write(struct.pack(">IBI", len(block), encoding, len(payload)))
            patch.write(payload)

    return len(old), len(new), os.path.getsize(patch_path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-apk", required=True, help="exact installed base APK (for example 1.3.0)")
    parser.add_argument("--target-apk", required=True, help="signed APK for the new release")
    parser.add_argument("--from-version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--output-dir", required=True)
    args = parser.parse_args()

    if args.from_version_code < 0 or args.version_code <= args.from_version_code:
        parser.error("--version-code must be greater than --from-version-code")
    if not re.fullmatch(r"[A-Za-z0-9._+-]{1,32}", args.version_name):
        parser.error("--version-name must contain 1-32 safe version characters")
    if not os.path.isfile(args.base_apk) or not os.path.isfile(args.target_apk):
        parser.error("base and target APK files must exist")

    os.makedirs(args.output_dir, exist_ok=True)
    target_name = os.path.basename(args.target_apk)
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,120}", target_name):
        parser.error("target APK filename contains unsupported characters")
    patch_name = "{}-from-{}.rpd".format(os.path.splitext(target_name)[0], args.from_version_code)
    patch_path = os.path.join(args.output_dir, patch_name)
    manifest_path = os.path.join(args.output_dir, "update-manifest.json")
    if os.path.exists(patch_path) or os.path.exists(manifest_path):
        parser.error("output files already exist; choose an empty output directory")

    old_size, new_size, patch_size = write_delta(args.base_apk, args.target_apk, patch_path)
    patch_available = patch_size < int(new_size * MAX_PATCH_RATIO) and patch_size <= MAX_PATCH_SIZE
    patch_info = []
    if patch_available:
        patch_info.append({
            "fromVersionCode": args.from_version_code,
            "baseSha256": apk_sha256(args.base_apk),
            "name": patch_name,
            "sha256": apk_sha256(patch_path),
            "size": patch_size,
        })

    manifest = {
        "schema": 1,
        "packageName": PACKAGE_NAME,
        "versionName": args.version_name,
        "versionCode": args.version_code,
        "apk": {
            "name": target_name,
            "sha256": apk_sha256(args.target_apk),
            "size": new_size,
        },
        "patches": patch_info,
    }
    with open(manifest_path, "x", encoding="utf-8") as stream:
        json.dump(manifest, stream, ensure_ascii=False, indent=2)
        stream.write("\n")

    print("Base APK: {} bytes".format(old_size))
    print("Target APK: {} bytes".format(new_size))
    print("Delta: {} bytes ({:.1f}% of full APK)".format(patch_size, patch_size * 100 / new_size))
    if not patch_available:
        print("Delta omitted from manifest because it is not efficient or exceeds the updater limit; the full APK will be used.")
    print("Upload the target APK and {} to the GitHub release.".format(os.path.basename(manifest_path)))
    if patch_available:
        print("Also upload {}.".format(patch_name))


if __name__ == "__main__":
    main()
