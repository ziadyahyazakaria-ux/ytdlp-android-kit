# Native binaries

Android 10+ will not exec a file from app storage, so every executable this library starts
ships as a native library in the app's native library directory. The build scripts in
`scripts/` write them here, one directory per ABI:

```
jniLibs/<abi>/
  libpython3.12.so      CPython interpreter library
  libpython3_exec.so    the `python` entry point (PIE executable, see native/python-launcher)
  libqjs.so             QuickJS CLI, for yt-dlp's YouTube challenges
  libffmpeg.so          LGPL FFmpeg CLI
  libffprobe.so         LGPL ffprobe CLI
```

These files are git-ignored by default because they are large. Either build them with the
scripts before assembling the app, or remove the matching lines from `.gitignore` and commit
them so a fresh clone assembles without an NDK.

The standard library and the yt-dlp zipapp are data, not code, so they live in
`src/main/assets/` instead.
