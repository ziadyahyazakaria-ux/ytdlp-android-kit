package com.example.engine.ytdlp

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File

/**
 * Locates and prepares everything yt-dlp needs to run as a child process:
 *
 *  - the CPython interpreter, shipped as an executable named `libpython3_exec.so` in the
 *    consuming app's native library directory (Android 10+ refuses to exec files from app
 *    storage, so the interpreter and every other binary must live there),
 *  - the Python standard library and the bundled yt-dlp release, unpacked from assets into
 *    app-private storage on first run,
 *  - the optional QuickJS binary used by yt-dlp for YouTube's JavaScript challenges,
 *  - the FFmpeg/ffprobe binaries yt-dlp calls for muxing.
 *
 * Everything is resolved once per process and cached, except the yt-dlp entry point: the
 * runtime updater can replace that file while the process is alive, so it is re-checked on
 * every run.
 */
internal class YtDlpRuntime(
  context: Context,
  private val logger: YtDlpLogger? = null,
) {

  internal data class Paths(
    val pythonExecutable: File,
    val pythonHome: File,
    val bundledYtDlpScript: File,
    val quickJsBinary: File?,
    val ffmpegLocation: String?,
    val workingDir: File,
    /** Interpreter flags that are safe for this runtime; `-S` when nothing needs `site`. */
    val pythonFlags: List<String>,
  )

  private data class ScriptChoice(
    val source: File,
    val length: Long,
    val lastModified: Long,
    val runnable: File,
  )

  private val appContext = context.applicationContext
  private val lock = Any()

  @Volatile private var cached: Paths? = null

  @Volatile private var scriptChoice: ScriptChoice? = null

  fun ensureReady(): Paths {
    cached?.let { return it }
    synchronized(lock) {
      cached?.let { return it }
      val prepared = prepare()
      // Unpacking and precompiling belongs to installing the runtime, not to the first
      // extraction, so it happens here.
      resolveScript(prepared)
      cached = prepared
      logger?.log(
        "YtDlp",
        "Runtime ready: python=${prepared.pythonExecutable.name} script=${prepared.bundledYtDlpScript.name} " +
          "flags=${prepared.pythonFlags.joinToString("")} quickjs=${prepared.quickJsBinary != null} " +
          "ffmpeg=${prepared.ffmpegLocation != null}",
      )
      return prepared
    }
  }

  /**
   * Environment for every yt-dlp child process. Python needs PYTHONHOME to find its standard
   * library; the dynamic loader needs LD_LIBRARY_PATH for libpython and the FFmpeg shared
   * objects; TMPDIR/HOME/XDG_CACHE_HOME are kept inside app-private storage so yt-dlp never
   * writes to a path it cannot own.
   *
   * Bytecode writing is left enabled: the yt-dlp tree is precompiled when the runtime is
   * installed, and anything that arrives afterwards is compiled on first use rather than on
   * every child process.
   */
  fun environment(paths: Paths): Map<String, String> {
    val nativeDir = appContext.applicationInfo.nativeLibraryDir
    val cacheRoot = File(appContext.cacheDir, "ytdlp").apply { mkdirs() }
    val tempDir = File(cacheRoot, "tmp").apply { mkdirs() }
    val homeDir = File(paths.workingDir, "home").apply { mkdirs() }
    return mapOf(
      "PYTHONHOME" to paths.pythonHome.absolutePath,
      "PYTHONNOUSERSITE" to "1",
      "PYTHONUTF8" to "1",
      "PYTHONIOENCODING" to "utf-8",
      "LD_LIBRARY_PATH" to listOf(nativeDir, paths.pythonHome.absolutePath).joinToString(":"),
      "TMPDIR" to tempDir.absolutePath,
      "HOME" to homeDir.absolutePath,
      "XDG_CACHE_HOME" to cacheRoot.absolutePath,
      "PATH" to "$nativeDir:/system/bin:/system/xbin",
      "LANG" to "C.UTF-8",
    )
  }

  /**
   * Options that point yt-dlp at the bundled binaries. `--js-runtimes` tells it which
   * JavaScript engine to use for signature and player challenges; `--ffmpeg-location` lets
   * it mux the streams it downloads.
   */
  fun runtimeOptions(paths: Paths): List<String> = buildList {
    paths.quickJsBinary?.let { quickJs ->
      add("--js-runtimes")
      add("quickjs:${quickJs.absolutePath}")
    }
    paths.ffmpegLocation?.let { location ->
      add("--ffmpeg-location")
      add(location)
    }
  }

  /**
   * The file to hand the interpreter for this run: the precompiled entry point of the yt-dlp
   * release in use, or the release itself when it is not a zipapp.
   *
   * The release is re-checked on every call because the runtime updater replaces it in place and
   * then asks for `--version` to verify the update; a cached path would keep reporting the
   * version that was just replaced and fail the health check.
   */
  fun runnableScript(paths: Paths): File = resolveScript(paths)

  private fun resolveScript(paths: Paths): File {
    val source = pickYtDlpScript(paths.bundledYtDlpScript)
    val length = source.length()
    val lastModified = source.lastModified()
    scriptChoice?.let { choice ->
      if (choice.source == source && choice.length == length && choice.lastModified == lastModified) {
        return choice.runnable
      }
    }
    synchronized(lock) {
      scriptChoice?.let { choice ->
        if (choice.source == source && choice.length == length && choice.lastModified == lastModified) {
          return choice.runnable
        }
      }
      val precompiled = YtDlpPrecompile.materialize(
        source = source,
        cacheRoot = File(appContext.filesDir, PRECOMPILED_DIR),
        pythonExecutable = paths.pythonExecutable,
        environment = environment(paths),
        workingDir = paths.workingDir,
        logger = logger,
      )
      val runnable = precompiled ?: source
      scriptChoice = ScriptChoice(source, length, lastModified, runnable)
      logger?.log(
        "YtDlp",
        "yt-dlp entry point: ${runnable.absolutePath} (precompiled=${precompiled != null})",
      )
      return runnable
    }
  }

  private fun prepare(): Paths {
    val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
    val pythonExecutable = File(nativeDir, PYTHON_EXECUTABLE)
    if (!pythonExecutable.isFile) {
      throw YtDlpException(
        YtDlpException.Kind.RUNTIME_UNAVAILABLE,
        "CPython launcher is missing for ABI ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}; " +
          "build libpython3_exec.so for every shipped ABI (see docs/ytdlp-migration.md)",
      )
    }
    if (!File(nativeDir, PYTHON_SHARED_LIBRARY).isFile) {
      throw YtDlpException(
        YtDlpException.Kind.RUNTIME_UNAVAILABLE,
        "CPython runtime library $PYTHON_SHARED_LIBRARY is missing from the native library directory",
      )
    }

    val pythonHome = syncAssets(PYTHON_ASSET_DIR, File(appContext.filesDir, PYTHON_RUNTIME_DIR))
    val bundledScript = File(
      syncAssets(YTDLP_ASSET_DIR, File(appContext.filesDir, YTDLP_BUNDLED_DIR)),
      YTDLP_SCRIPT_NAME,
    )
    if (!bundledScript.isFile) {
      throw YtDlpException(
        YtDlpException.Kind.RUNTIME_UNAVAILABLE,
        "Bundled yt-dlp script is missing from assets",
      )
    }

    val workingDir = File(appContext.filesDir, WORK_DIR).apply { mkdirs() }
    val quickJs = File(nativeDir, QUICKJS_EXECUTABLE).takeIf { it.isFile }

    return Paths(
      pythonExecutable = pythonExecutable,
      pythonHome = pythonHome,
      bundledYtDlpScript = bundledScript,
      quickJsBinary = quickJs,
      ffmpegLocation = prepareFfmpegLocation(nativeDir),
      workingDir = workingDir,
      pythonFlags = pythonFlags(pythonHome),
    )
  }

  /**
   * `-S` skips `site`, which is roughly a third of interpreter start-up, and it is only safe
   * when nothing that `site` does is needed: no `site-packages` on `sys.path` and no
   * `sitecustomize` hook. An unrecognised standard library layout gets no flags.
   */
  private fun pythonFlags(pythonHome: File): List<String> =
    if (supportsNoSite(pythonHome)) listOf("-S") else emptyList()

  private fun supportsNoSite(pythonHome: File): Boolean {
    val stdlib = File(pythonHome, "lib").listFiles().orEmpty()
      .filter { it.isDirectory && it.name.startsWith("python3") }
    if (stdlib.isEmpty()) return false
    return stdlib.none { dir ->
      File(dir, "sitecustomize.py").exists() ||
        File(dir, "site-packages").listFiles().orEmpty().isNotEmpty()
    }
  }

  /**
   * The runtime-updatable copy wins when it is present and looks like a yt-dlp release.
   * It is written by OfficialComponentUpdateManager at the same path youtubedl-android used,
   * so the existing update and rollback flow keeps working untouched.
   */
  private fun pickYtDlpScript(bundledScript: File): File {
    val updated = File(appContext.noBackupFilesDir, RUNTIME_YTDLP_RELATIVE_PATH)
    if (updated.isFile && updated.length() > 0L && looksLikeYtDlpRelease(updated)) {
      return updated
    }
    return bundledScript
  }

  private fun looksLikeYtDlpRelease(file: File): Boolean = runCatching {
    file.inputStream().use { input ->
      val head = ByteArray(4)
      val read = input.read(head)
      if (read < 4) return@use false
      val isZipApp = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
      val isScript = head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte()
      isZipApp || isScript
    }
  }.getOrDefault(false)

  /**
   * yt-dlp looks for programs named `ffmpeg` and `ffprobe`, but the app ships them as
   * `libffmpeg.so` / `libffprobe.so` so Android packages them into the native library
   * directory. Two symlinks give yt-dlp the names it expects while the executables stay in
   * the one directory Android allows us to exec from. If linking is refused, point yt-dlp at
   * the library path directly: muxing still works and ffprobe is only used for metadata.
   */
  private fun prepareFfmpegLocation(nativeDir: File): String? {
    val ffmpeg = File(nativeDir, FFMPEG_EXECUTABLE)
    if (!ffmpeg.isFile) return null
    val binDir = File(appContext.filesDir, FFMPEG_LINK_DIR).apply { mkdirs() }
    val ffmpegLink = File(binDir, "ffmpeg")
    val ffprobeLink = File(binDir, "ffprobe")
    if (linkBinary(ffmpeg, ffmpegLink)) {
      linkBinary(File(nativeDir, FFPROBE_EXECUTABLE), ffprobeLink)
      return binDir.absolutePath
    }
    return ffmpeg.absolutePath
  }

  private fun linkBinary(target: File, link: File): Boolean = runCatching {
    if (!target.isFile) return@runCatching false
    if (link.exists() || isSymlink(link)) link.delete()
    Os.symlink(target.absolutePath, link.absolutePath)
    link.exists()
  }.onFailure { error ->
    logger?.log("YtDlp", "Could not link ${link.name} -> ${target.name}: ${error.message}")
  }.getOrDefault(false)

  private fun isSymlink(file: File): Boolean = runCatching {
    (Os.lstat(file.absolutePath).st_mode and 0xF000) == 0xA000
  }.getOrDefault(false)

  /**
   * Copies an asset directory (or single asset file) into [targetDir] once per [ASSET_VERSION].
   * The copy goes to a staging directory first so a killed process cannot leave a half-written
   * interpreter behind.
   */
  private fun syncAssets(assetPath: String, targetDir: File): File {
    val marker = File(targetDir, ASSET_MARKER)
    if (marker.isFile && runCatching { marker.readText().trim() }.getOrNull() == ASSET_VERSION) {
      return targetDir
    }
    val staging = File(targetDir.parentFile, "${targetDir.name}.staging")
    staging.deleteRecursively()
    staging.mkdirs()
    copyAssetTree(assetPath, staging)
    File(staging, ASSET_MARKER).writeText(ASSET_VERSION)
    targetDir.deleteRecursively()
    if (!staging.renameTo(targetDir)) {
      staging.copyRecursively(targetDir, overwrite = true)
      staging.deleteRecursively()
    }
    logger?.log("YtDlp", "Unpacked assets/$assetPath into ${targetDir.absolutePath}")
    return targetDir
  }

  private fun copyAssetTree(assetPath: String, target: File) {
    val children = appContext.assets.list(assetPath).orEmpty()
    if (children.isEmpty()) {
      appContext.assets.open(assetPath).use { input ->
        target.parentFile?.mkdirs()
        target.outputStream().use { output -> input.copyTo(output) }
      }
      return
    }
    target.mkdirs()
    for (child in children) {
      copyAssetTree("$assetPath/$child", File(target, child))
    }
  }

  companion object {
    /** Bump when the packaged interpreter, standard library or yt-dlp release changes. */
    const val ASSET_VERSION = "1"

    private const val ASSET_MARKER = ".loaders-asset-version"
    private const val PYTHON_ASSET_DIR = "python"
    private const val YTDLP_ASSET_DIR = "ytdlp"
    private const val PYTHON_RUNTIME_DIR = "python-runtime"
    private const val YTDLP_BUNDLED_DIR = "ytdlp-bundled"
    private const val PRECOMPILED_DIR = "ytdlp-precompiled"
    private const val FFMPEG_LINK_DIR = "ytdlp-bin"
    private const val WORK_DIR = "ytdlp-work"
    private const val YTDLP_SCRIPT_NAME = "yt-dlp"

    /**
     * Kept identical to the path youtubedl-android used so OfficialComponentUpdateManager's
     * install, verification and rollback flow needs no changes.
     */
    const val RUNTIME_YTDLP_RELATIVE_PATH = "youtubedl-android/yt-dlp/yt-dlp"

    const val PYTHON_EXECUTABLE = "libpython3_exec.so"
    const val PYTHON_SHARED_LIBRARY = "libpython3.12.so"
    const val QUICKJS_EXECUTABLE = "libqjs.so"
    const val FFMPEG_EXECUTABLE = "libffmpeg.so"
    const val FFPROBE_EXECUTABLE = "libffprobe.so"
  }
}
