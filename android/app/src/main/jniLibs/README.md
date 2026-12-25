# Android SIP native library

Build the baresip JNI library from the repository root before packaging.

```sh
./scripts/build-baresip-android.sh --abis arm64-v8a
```

The generated ARM64 library lives in `arm64-v8a/libsimhub_baresip.so` and stays out of Git.
CI checks both the packaged libraries and DEX files with `scripts/check-android-apk.py`.
