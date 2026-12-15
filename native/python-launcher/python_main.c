/*
 * python_main.c - the `python` executable for Android.
 *
 * CPython's Android builds do not ship a `python` binary, and Android 10+ refuses to exec
 * files that live in app storage. This library therefore ships this entry point as a shared
 * object named libpython3_exec.so in the app's native library directory, which is the one place
 * Android lets an app exec from.
 *
 * Behaviour is the normal `python` command line: argv[1] is the script to run (the yt-dlp
 * release, a zipapp) and the remaining arguments are yt-dlp's own options. YtDlpRuntime sets
 * PYTHONHOME and LD_LIBRARY_PATH before starting the process, so the interpreter finds its
 * standard library and libpython3.12.so next to this file.
 *
 * Build it with scripts/build-cpython-android.sh, which compiles this file against the
 * CPython headers for each ABI and strips the result.
 */

#define PY_SSIZE_T_CLEAN
#include <Python.h>
#include <stdio.h>
#include <stdlib.h>

static void set_env_default(const char *name, const char *value) {
  if (getenv(name) == NULL) {
    setenv(name, value, 1);
  }
}

int main(int argc, char **argv) {
  set_env_default("PYTHONUTF8", "1");
  set_env_default("PYTHONIOENCODING", "utf-8");
  set_env_default("PYTHONDONTWRITEBYTECODE", "1");
  set_env_default("PYTHONNOUSERSITE", "1");
  return Py_BytesMain(argc, argv);
}
