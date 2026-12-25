"""Verify the shipping engine and check all DEX files, including multidex builds."""
import re
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    names = apk.namelist()
    if "lib/arm64-v8a/libsimhub_baresip.so" not in names:
        sys.exit("Missing ARM64 baresip library")
    if any(name.endswith("/libpjsua2.so") for name in names):
        sys.exit("Legacy SIP native library found")
    dex = [name for name in names if re.fullmatch(r"classes\d*\.dex", name)]
    if not dex:
        sys.exit("APK contains no DEX files")
    for name in dex:
        data = apk.read(name)
        if b"Lorg/pjsip/" in data or b"Llocal/simhub/phone/PjsipCore" in data:
            sys.exit(f"Legacy SIP bindings or bridge found in {name}")
    for file in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"):
        if "assets/flutter_assets/" + file not in names:
            sys.exit(f"Missing license asset: {file}")
    print(f"Verified ARM64 baresip and {len(dex)} DEX file(s)")
