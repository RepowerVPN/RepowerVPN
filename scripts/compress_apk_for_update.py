#!/usr/bin/env python3
"""Repack a signed APK with DEFLATE-compressed native libraries for raw-hosted updates.

Android requires resources.arsc to stay STORED and page-aligned, but with
android:extractNativeLibs="true" native .so entries may be DEFLATED. Compressing
the four ABI native libraries drops the universal 1.9 APK below GitHub's 100 MB
raw-file limit, so older in-app updaters (which only trust raw.githubusercontent.com)
can download the full APK as fallback. The output is unsigned and must be
zipaligned + signed again with the same key as the installed app.
"""
import argparse
import hashlib
import os
import sys
import zipfile

SIGNATURE_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC")


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-apk", required=True)
    parser.add_argument("--output-apk", required=True)
    args = parser.parse_args()

    source = os.path.abspath(args.source_apk)
    output = os.path.abspath(args.output_apk)
    if not os.path.isfile(source):
        parser.error("source APK does not exist")
    if source == output:
        parser.error("output APK must differ from source APK")
    os.makedirs(os.path.dirname(output), exist_ok=True)
    if os.path.exists(output):
        os.remove(output)

    with zipfile.ZipFile(source, "r") as zin:
        names = zin.namelist()
        if "resources.arsc" not in names:
            raise SystemExit("FATAL: source APK has no resources.arsc")
        if len(names) != len(set(names)):
            raise SystemExit("FATAL: source APK has duplicate ZIP entries")
        with zipfile.ZipFile(output, "w") as zout:
            for info in zin.infolist():
                name = info.filename
                if name.startswith("META-INF/"):
                    upper = name.upper()
                    if upper == "META-INF/MANIFEST.MF" or upper.endswith(SIGNATURE_SUFFIXES):
                        continue
                data = zin.read(name)
                entry = zipfile.ZipInfo(name, date_time=info.date_time)
                entry.external_attr = info.external_attr
                entry.internal_attr = info.internal_attr
                entry.create_system = info.create_system
                if name == "resources.arsc":
                    entry.compress_type = zipfile.ZIP_STORED
                else:
                    entry.compress_type = zipfile.ZIP_DEFLATED
                # raw deflate level 6 matches the compression older 1.4/1.5
                # builds used for native libs, so deltas copy those streams
                # byte-for-byte instead of recompressing them.
                zout.writestr(entry, data, compress_type=entry.compress_type, compresslevel=6)

    with zipfile.ZipFile(output, "r") as z:
        arsc = z.getinfo("resources.arsc")
        if arsc.compress_type != zipfile.ZIP_STORED:
            raise SystemExit("FATAL: resources.arsc is not STORED")
        libs = [i for i in z.infolist() if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        if not libs:
            raise SystemExit("FATAL: no native libraries found")
        for lib in libs:
            if lib.compress_type != zipfile.ZIP_DEFLATED:
                raise SystemExit("FATAL: native lib is not DEFLATED: " + lib.filename)

    print("packed {} -> {}".format(source, output))
    print("size: {} bytes ({:.1f} MB)".format(os.path.getsize(output), os.path.getsize(output) / 1048576.0))
    print("unsigned sha256: " + sha256_file(output))
    if os.path.getsize(output) > 100 * 1024 * 1024:
        raise SystemExit("FATAL: repacked APK exceeds GitHub's 100 MB raw limit")


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as exc:  # pragma: no cover
        print("ERROR: {}".format(exc), file=sys.stderr)
        raise
