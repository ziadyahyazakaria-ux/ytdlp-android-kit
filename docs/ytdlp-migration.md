# yt-dlp on a bundled CPython, as a library

This repository holds the launcher that replaced `youtubedl-android 0.18.1` (GPL-3.0) and its
GPL FFmpeg build in the LOADERS app. It is a normal Android library module, consumed by the app
as a Gradle composite build, and it owns both the Kotlin code and the runtime it needs.

| what | license | where it comes from |
| --- | --- | --- |
| yt-dlp | Unlicense | official yt-dlp release, run as a Python script |
| CPython | PSF-2.0 | built by `scripts/build-cpython-android.sh` |
| QuickJS (quickjs-ng) | MIT | built by `scripts/build-quickjs-android.sh` |
| FFmpeg / ffprobe | LGPL-2.1-or-later | built by `scripts/build-ffmpeg-lgpl.sh`, GPL components disabled |
| this library's own code | MIT | `LICENSE` |

Nothing GPL-3.0 is linked into the app, so the app can be distributed closed source.

## Module layout

```
launcher/
  build.gradle.kts
  src/main/AndroidManifest.xml
  src/main/java/com/example/engine/ytdlp/
    YtDlp.kt              public API: initialize, version, extractInfo, download, cancel
    YtDlpRuntime.kt       path resolution, asset unpacking, child-process environment
    YtDlpProcessRunner.kt spawn, progress, JSON, stderr, exit codes, kill
    YtDlpArguments.kt     the yt-dlp option list
    YtDlpJson.kt          models for --dump-single-json
  src/main/assets/python/  standard library, filled by the CPython script
  src/main/assets/ytdlp/   the yt-dlp release, filled by the CPython script
  src/main/jniLibs/        the executables, filled by all three scripts
scripts/                   the three build scripts
native/python-launcher/    the C entry point shipped as libpython3_exec.so
```

## Public API

Five entry points on `com.example.engine.ytdlp.YtDlp`, and nothing else is public apart from the
request and data types:

```kotlin
val ytDlp = YtDlp(context, logger)          // logger is optional
ytDlp.initialize()                          // throws YtDlpException if a piece is missing
ytDlp.version()                             // yt-dlp --version, suspend, returns String?

ytDlp.extractInfo(url, cacheDir, fallbackYoutubeClients = false)   // suspend, returns YtDlpInfo

ytDlp.download(
  YtDlpDownloadRequest(
    taskId = "task-1",
    url = url,
    formatSelector = "bestvideo[height<=?720]+bestaudio/best",
    outputTemplate = dir + "/%(title)s.%(ext)s",
    cacheDir = cacheDir,
    concurrentFragments = 4,
    mergeOutputFormat = "mp4",
  ),
) { percent, etaSeconds, line -> /* progress */ }

ytDlp.cancel(taskId)                        // pause/cancel: kills the process, .part files stay
ytDlp.cancelAll()
```

`YtDlpException.kind` is `RUNTIME_UNAVAILABLE`, `EXECUTION_FAILED`, `TIMEOUT` or `BAD_OUTPUT`,
and its message is yt-dlp's own error line, so a caller's error mapping keeps working. Progress
is delivered as a rebuilt `[download] 45.2% of 1.20GiB at 2.34MiB/s ETA 00:03:12` line plus
yt-dlp's post-processing lines, which is the shape the app already parsed.

## How the app consumes it

The repository is private, so there is no Maven or JitPack artifact. The app includes it as a
composite build. Clone both repositories next to each other:

```
workspace/
  LOADERS/                 the app
  ytdlp-launcher-android/  this library
```

and the app's `settings.gradle.kts` does:

```kotlin
val ytdlpLauncherDir = providers.gradleProperty("ytdlpLauncherDir")
  .getOrElse("../ytdlp-launcher-android")

includeBuild(ytdlpLauncherDir) {
  dependencySubstitution {
    substitute(module("com.example:ytdlp-launcher")).using(project(":launcher"))
  }
}
```

The path is a Gradle property, so a different layout works with
`-PytdlpLauncherDir=/absolute/path/to/ytdlp-launcher-android`, or the same property in
`gradle.properties`. Gradle builds the library from source as part of the app build; there is
nothing to publish and nothing to install.

Requirements on the consuming app:

- `minSdk` 24 or higher (this module declares 24).
- `android:extractNativeLibs="true"` and `packaging { jniLibs { useLegacyPackaging = true } }`,
  because the executables must be extracted to the native library directory to be runnable.
- The library's assets and `jniLibs` merge into the app APK automatically; the app must not keep
  its own copies.

The library has no Gradle wrapper of its own: in a composite build it is built by the app's
Gradle. To build or inspect it standalone, run `gradle wrapper` once in this repository and then
`./gradlew :launcher:assembleDebug`, with `sdk.dir` in `local.properties` or `ANDROID_HOME` set.

## Why the binaries are packaged the way they are

Android 10+ will not exec a file that lives in app storage, and it will not `dlopen` one either.
The only directory an app may exec from is its native library directory, which is populated from
`jniLibs/<abi>/` and only accepts files named `lib*.so`. That is why every executable here is
named `lib*.so`:

```
launcher/src/main/jniLibs/<abi>/
  libpython3.12.so      CPython interpreter library
  libpython3_exec.so    the `python` entry point (a PIE executable, see native/python-launcher)
  libqjs.so             QuickJS CLI, for yt-dlp's YouTube challenges
  libffmpeg.so          LGPL FFmpeg CLI
  libffprobe.so         LGPL ffprobe CLI
```

The standard library and the yt-dlp script are data, not code, so they ship as assets and are
unpacked into app storage on first launch:

```
launcher/src/main/assets/python/lib/python312.zip   standard library
launcher/src/main/assets/ytdlp/yt-dlp               official yt-dlp release (zipapp)
```

At runtime the layout inside the app is:

```
files/python-runtime/     unpacked assets/python, PYTHONHOME points here
files/ytdlp-bundled/      unpacked assets/ytdlp
files/ytdlp-bin/          ffmpeg / ffprobe symlinks, so yt-dlp finds them by name
files/ytdlp-work/         working directory and HOME for child processes
noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp   runtime-updated yt-dlp, preferred when present
```

The last path is unchanged on purpose: the app's component updater already downloads official
yt-dlp releases there with SHA-256 verification and rollback, and this library reads that file
first. The update, verification and rollback flow needs no changes, and the library never
updates itself: there is no `-U` or `--update` flag anywhere in the option list.

## What you have to build yourself

The binaries are not in this repository: they need the Android NDK and a few gigabytes of disk,
and nothing here was compiled. Run the scripts on a Linux or macOS machine with the NDK
installed:

```bash
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973   # r26 or newer

# The scripts are committed without the executable bit. Either run them with bash as below,
# or `chmod +x scripts/*.sh` once.

# 1. CPython + standard library + yt-dlp release (writes jniLibs and assets)
bash scripts/build-cpython-android.sh

# 2. QuickJS
bash scripts/build-quickjs-android.sh

# 3. LGPL-only FFmpeg
bash scripts/build-ffmpeg-lgpl.sh

# 4. Build the app (in the LOADERS checkout, which includes this repository)
cd ../LOADERS && ./gradlew :app:assembleDebug
```

Each script builds for `arm64-v8a` and `x86_64`. Add or narrow ABIs with
`ABIS="arm64-v8a armeabi-v7a"`.

Notes that will save you time:

- **OpenSSL is not optional.** CPython's `ssl` module is what lets yt-dlp speak HTTPS, so the
  CPython script builds OpenSSL statically first and passes `--with-openssl`.
- **16 KB pages.** Every native build here passes `-Wl,-z,max-page-size=16384`, which Android
  15+ devices with 16 KB pages require. Drop it and those devices refuse to load the libs.
- **sqlite3 is not built.** yt-dlp only needs it for `--cookies-from-browser`. If you want
  browser cookies, add sqlite to the CPython build and re-run it.
- **The binaries are big.** Expect roughly 25-40 MB per ABI for the interpreter plus the
  standard library, and 15-25 MB per ABI for FFmpeg. `.gitignore` leaves them out; commit them
  (drop the matching lines) if you want a fresh clone to assemble without the NDK.
- **LGPL and static linking.** FFmpeg is linked statically because that is the only packaging
  Android allows. LGPL-2.1 section 6 asks that relinking against a modified FFmpeg be possible:
  `build-ffmpeg-lgpl.sh` writes `build/ffmpeg-<abi>-objects.tar.gz` with the object files. Ship
  that archive (or the build) with the app, next to the pinned FFmpeg and LAME versions from the
  script.

## Checking it on a device

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk

# the interpreter runs at all
adb shell run-as com.aistudio.loaders.vmpkqz \
  /data/app/*/com.aistudio.loaders.vmpkqz-*/lib/arm64/libpython3_exec.so --version

# the app's own view of the engine: Settings > engine info should show a yt-dlp version and no
# init error, and the diagnostics log should contain "Runtime ready"

# a real extraction and download: paste a YouTube link on the home screen, wait for the format
# sheet, download 720p and confirm the merged file plays with audio
```

The three things most likely to need a tweak, in order:

1. **YouTube extraction.** yt-dlp needs an external JavaScript runtime for YouTube's signature
   challenges. `YtDlpRuntime` passes `--js-runtimes quickjs:<libqjs.so>` and the caller still
   passes `--remote-components ejs:github`. If extraction fails with a challenge or "nsig"
   error, check the QuickJS build first, then try adding `--js-runtimes node:<path>` if you
   would rather bundle Node.
2. **FFmpeg discovery.** yt-dlp looks for programs named `ffmpeg`/`ffprobe`, but Android only
   packages `lib*.so`. `YtDlpRuntime` creates symlinks named `ffmpeg`/`ffprobe` in
   `files/ytdlp-bin/` pointing at the native library directory and passes `--ffmpeg-location`
   there. If a merge fails with "ffmpeg not found", that symlink is what to check.
3. **Progress numbers.** Progress comes from
   `--progress-template "__LOADERS_PROGRESS__|..."`, which the runner turns back into the
   `[download] 45.2% of 1.20GiB at 2.34MiB/s ETA 00:03:12` shape callers already parse. If a
   number looks wrong, that template is the place to look.

## What was not verified

Nothing in this repository has been compiled or run: there is no Android NDK here, no device,
and no Gradle build was executed. The Kotlin was reviewed by reading it, not by building it. The
first `assembleDebug` on your machine is where the compiler and the device checks above become
real. The build scripts pin versions and flags but were not executed either.
