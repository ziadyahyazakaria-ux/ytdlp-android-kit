# Python runtime assets

`scripts/build-cpython-android.sh` fills this directory. At runtime the library unpacks it
into `files/python-runtime/` on first launch and points `PYTHONHOME` at it.

Expected layout:

```
python/
  lib/
    python312.zip        the standard library, zipped
```

Nothing in this directory is executed directly. The interpreter itself is the native
executable `libpython3_exec.so` in the app's native library directory, because Android 10+
refuses to exec anything that lives in app storage.
