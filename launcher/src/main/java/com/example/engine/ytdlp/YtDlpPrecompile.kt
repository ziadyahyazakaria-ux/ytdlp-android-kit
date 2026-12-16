package com.example.engine.ytdlp

import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Turns the shipped yt-dlp zipapp into a precompiled directory tree.
 *
 * yt-dlp ships as a zipapp: a zip holding the `yt_dlp` package, its dependencies and a
 * `__main__.py`, sometimes behind a `#!` line so the file can be executed directly. Python runs
 * it out of the archive and compiles every module it imports on each start, which is the largest
 * single cost of a metadata extraction on device. Unpacking the archive once, compiling the tree
 * with `compileall` and running `__main__.py` from that directory lets CPython load the `.pyc`
 * files instead.
 *
 * The tree is keyed by the release file's identity (path, size and modification time), so a
 * yt-dlp that the runtime updater installs later, or restores during a rollback, is unpacked and
 * compiled again instead of reusing a stale tree. The archive itself is never modified, so the
 * update, verify and rollback flow keeps operating on the file it already knows.
 */
internal object YtDlpPrecompile {

  /** The zipapp's entry point, once unpacked. */
  private const val ENTRY_POINT = "__main__.py"

  /** Written last, so its presence means the tree is complete and compiled. */
  private const val MARKER = ".loaders-precompiled"

  private const val COMPILE_TIMEOUT_SECONDS = 180L
  private const val MAX_CAPTURED_CHARS = 8 * 1024

  /** Enough to cover a `#!` line in front of the archive. */
  private const val HEADER_PROBE_BYTES = 512

  private val ZIP_LOCAL_HEADER = byteArrayOf(
    'P'.code.toByte(),
    'K'.code.toByte(),
    3,
    4,
  )

  /**
   * Returns the runnable entry point for [source], or null when it is not a zipapp we could
   * unpack. A null result means the caller keeps running [source] directly, which is what the
   * runtime did before this step existed.
   */
  fun materialize(
    source: File,
    cacheRoot: File,
    pythonExecutable: File,
    environment: Map<String, String>,
    workingDir: File,
    logger: YtDlpLogger? = null,
  ): File? {
    val offset = zipOffset(source)
    if (offset < 0) return null
    return runCatching { unpackAndCompile(source, offset, cacheRoot, pythonExecutable, environment, workingDir, logger) }
      .onFailure { error ->
        logger?.log("YtDlp", "Could not prepare a precompiled yt-dlp tree: ${error.message}")
      }
      .getOrNull()
  }

  /**
   * Any failure here is recoverable: the caller keeps running the release file itself, which is
   * what it did before this step existed, so a full disk or a bad archive costs the shortcut and
   * nothing else.
   */
  private fun unpackAndCompile(
    source: File,
    offset: Int,
    cacheRoot: File,
    pythonExecutable: File,
    environment: Map<String, String>,
    workingDir: File,
    logger: YtDlpLogger?,
  ): File? {
    val key = "${source.length()}-${source.lastModified()}"
    val target = File(cacheRoot, key)
    val cachedEntryPoint = File(target, ENTRY_POINT)
    if (File(target, MARKER).isFile && cachedEntryPoint.isFile) return cachedEntryPoint

    cacheRoot.mkdirs()
    val staging = File(cacheRoot, "$key.staging")
    staging.deleteRecursively()
    staging.mkdirs()
    if (!unzip(source, offset, staging, logger)) {
      staging.deleteRecursively()
      return null
    }
    val compiled = compileTree(staging, pythonExecutable, environment, workingDir, logger)
    File(staging, MARKER).writeText(if (compiled) "$key pyc" else "$key source")
    target.deleteRecursively()
    if (!staging.renameTo(target)) {
      staging.copyRecursively(target, overwrite = true)
      staging.deleteRecursively()
    }
    prune(cacheRoot, target)
    logger?.log(
      "YtDlp",
      "Unpacked yt-dlp ${source.name} ($key) into ${target.absolutePath}; precompiled=$compiled",
    )
    return File(target, ENTRY_POINT).takeIf { it.isFile }
  }

  /**
   * Where the zip archive starts inside [file], or -1 when there is none. A release may be a bare
   * zipapp or the same archive behind a `#!` line, so the header is searched for rather than
   * assumed to be at offset zero.
   */
  private fun zipOffset(file: File): Int = runCatching {
    if (!file.isFile) return@runCatching -1
    val head = ByteArray(HEADER_PROBE_BYTES)
    val read = file.inputStream().use { input -> input.read(head) }
    if (read < ZIP_LOCAL_HEADER.size) return@runCatching -1
    var index = 0
    while (index <= read - ZIP_LOCAL_HEADER.size) {
      var matches = true
      for (offset in ZIP_LOCAL_HEADER.indices) {
        if (head[index + offset] != ZIP_LOCAL_HEADER[offset]) {
          matches = false
          break
        }
      }
      if (matches) return@runCatching index
      index++
    }
    -1
  }.getOrDefault(-1)

  private fun unzip(source: File, offset: Int, target: File, logger: YtDlpLogger?): Boolean =
    runCatching {
      FileInputStream(source).use { fileInput ->
        fileInput.skip(offset.toLong())
        ZipInputStream(fileInput.buffered()).use { zip ->
          while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name
            if (name.isEmpty() || name.startsWith("/") || name.split('/').contains("..")) {
              zip.closeEntry()
              continue
            }
            val outFile = File(target, name)
            if (entry.isDirectory) {
              outFile.mkdirs()
            } else {
              outFile.parentFile?.mkdirs()
              outFile.outputStream().buffered().use { output -> zip.copyTo(output) }
            }
            zip.closeEntry()
          }
        }
      }
      true
    }.onFailure { error ->
      logger?.log("YtDlp", "Could not unpack ${source.name}: ${error.message}")
    }.getOrDefault(false)

  /**
   * Compiles every module in [tree] so the interpreter finds a `.pyc` next to each source file.
   * A failure here is not fatal: the runtime no longer forbids bytecode writing, so the modules
   * are simply compiled on first use as they were before.
   */
  private fun compileTree(
    tree: File,
    pythonExecutable: File,
    environment: Map<String, String>,
    workingDir: File,
    logger: YtDlpLogger?,
  ): Boolean = runCatching {
    val builder = ProcessBuilder(
      pythonExecutable.absolutePath,
      "-m",
      "compileall",
      "-q",
      tree.absolutePath,
    )
    builder.directory(workingDir)
    builder.environment().putAll(environment)
    builder.redirectErrorStream(true)
    val process = builder.start()
    runCatching { process.outputStream.close() }
    val output = StringBuilder()
    val drain = Thread {
      runCatching {
        process.inputStream.bufferedReader().use { reader ->
          while (true) {
            val line = reader.readLine() ?: break
            if (output.length < MAX_CAPTURED_CHARS) output.append(line).append('\n')
          }
        }
      }
    }.apply {
      isDaemon = true
      name = "ytdlp-compileall"
      start()
    }
    val finished = process.waitFor(COMPILE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    if (!finished) {
      process.destroyForcibly()
      drain.join(2000L)
      logger?.log("YtDlp", "Precompiling yt-dlp timed out after ${COMPILE_TIMEOUT_SECONDS}s")
      return@runCatching false
    }
    drain.join(2000L)
    if (process.exitValue() != 0) {
      logger?.log("YtDlp", "Precompiling yt-dlp exited with ${process.exitValue()}: ${output.toString().trim()}")
    }
    process.exitValue() == 0
  }.onFailure { error ->
    logger?.log("YtDlp", "Precompiling yt-dlp failed: ${error.message}")
  }.getOrDefault(false)

  /** Keeps only the tree for the release in use; a replaced release leaves the old one behind. */
  private fun prune(cacheRoot: File, keep: File) {
    cacheRoot.listFiles().orEmpty().forEach { candidate ->
      if (candidate.absolutePath != keep.absolutePath) {
        runCatching { candidate.deleteRecursively() }
      }
    }
  }
}
