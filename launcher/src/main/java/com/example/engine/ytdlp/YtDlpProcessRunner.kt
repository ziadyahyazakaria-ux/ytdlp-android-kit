package com.example.engine.ytdlp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Runs yt-dlp as a child process of the bundled CPython interpreter and turns its output back
 * into the values the engine needs.
 *
 * The public surface mirrors what the app used from youtubedl-android: a blocking download that
 * reports progress line by line and can be killed from another thread, plus a blocking metadata
 * call that returns parsed JSON.
 */
internal class YtDlpProcessRunner(
  private val runtime: YtDlpRuntime,
  private val logger: YtDlpLogger? = null,
) {

  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  private val activeProcesses = ConcurrentHashMap<String, Process>()

  /** `yt-dlp --version`, or null when the interpreter or script cannot run. */
  suspend fun version(): String? = withContext(Dispatchers.IO) {
    runCatching {
      val result = runCapture(YtDlpArguments.version(), VERSION_TIMEOUT_MILLIS)
      result.stdout.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() && !it.startsWith("[") }
    }.getOrNull()
  }

  /**
   * Runs a metadata extraction and parses the JSON document yt-dlp prints.
   * Throws [YtDlpException] carrying yt-dlp's own error text, so a caller's error mapping
   * keeps working exactly as it did with the plain error strings.
   *
   * [timeoutMillis] is the whole call's budget, retries included. When [infoJsonFile] is given,
   * the document yt-dlp printed is also written there so a later download can hand it back with
   * `--load-info-json` instead of extracting the page again.
   */
  suspend fun info(
    args: List<String>,
    timeoutMillis: Long = YtDlp.DEFAULT_EXTRACT_TIMEOUT_MILLIS,
    infoJsonFile: File? = null,
  ): YtDlpInfo =
    withContext(Dispatchers.IO) {
      val result = runCapture(args, timeoutMillis)
      val payload = result.stdout.trim()
      if (payload.isEmpty()) {
        throw YtDlpException(
          YtDlpException.Kind.EXECUTION_FAILED,
          describeFailure(result.exitCode, result.stderr, result.stdout),
        )
      }
      val document = extractJsonDocument(payload)
        ?: throw YtDlpException(
          YtDlpException.Kind.EXECUTION_FAILED,
          describeFailure(result.exitCode, result.stderr, result.stdout),
        )
      if (infoJsonFile != null) {
        persistInfoJson(document, infoJsonFile)
      }
      runCatching { json.decodeFromString(YtDlpInfo.serializer(), document) }
        .getOrElse { error ->
          throw YtDlpException(
            YtDlpException.Kind.BAD_OUTPUT,
            "ERROR: unreadable yt-dlp JSON (${error.message})",
            error,
          )
        }
    }

  /**
   * Runs one download attempt. Blocks until yt-dlp exits, forwarding progress to [onProgress]
   * as `(percent, etaSeconds, line)`. Throws when yt-dlp reports a failure so the engine's
   * existing retry, fallback and error mapping keep working.
   *
   * [taskId] is the handle used by [destroy] for pause and cancel.
   */
  suspend fun download(
    taskId: String,
    args: List<String>,
    onProgress: suspend (percent: Float, etaSeconds: Long, line: String) -> Unit,
  ): Int = withContext(Dispatchers.IO) {
    val paths = runtime.ensureReady()
    val builder = ProcessBuilder(buildCommand(paths, args))
    builder.directory(paths.workingDir)
    builder.environment().putAll(runtime.environment(paths))

    val process = builder.start()
    activeProcesses[taskId] = process
    runCatching { process.outputStream.close() }

    val stderrText = StringBuilder()
    val stderrThread = drain(process.errorStream.bufferedReader(), stderrText, "ytdlp-stderr-$taskId")
    val recentStdout = ArrayDeque<String>()
    var lastPercent = 0f

    try {
      val reader = process.inputStream.bufferedReader()
      try {
        while (true) {
          val line = reader.readLine() ?: break
          rememberRecent(recentStdout, line)
          val update = YtDlpProgressParser.parse(line)
          if (update != null) {
            lastPercent = update.percent
            onProgress(update.percent, update.etaSeconds, update.describe())
          } else if (YtDlpProgressParser.isPostProcessing(line)) {
            // yt-dlp announces muxing/extraction on ordinary lines; keep the bar where it was
            // and let the engine flip the task to MERGING from the line text.
            onProgress(lastPercent, 0L, line)
          } else if (YtDlpProgressParser.isResumeHint(line)) {
            onProgress(lastPercent, 0L, line)
          }
        }
      } finally {
        runCatching { reader.close() }
      }

      val exitCode = process.waitFor()
      stderrThread.join(STREAM_JOIN_MS)
      if (exitCode != 0) {
        throw YtDlpException(
          YtDlpException.Kind.EXECUTION_FAILED,
          describeFailure(
            exitCode,
            synchronized(stderrText) { stderrText.toString() },
            recentStdout.joinToString("\n"),
          ),
        )
      }
      exitCode
    } finally {
      activeProcesses.remove(taskId, process)
      if (process.isAlive) {
        runCatching { process.destroyForcibly() }
      }
    }
  }

  /**
   * Terminates the process behind [taskId]. Returns true when a live process was found.
   * yt-dlp keeps its `.part` files, so a later resume continues where it stopped.
   */
  fun destroy(taskId: String): Boolean {
    val process = activeProcesses.remove(taskId) ?: return false
    return runCatching {
      process.destroy()
      if (!process.waitFor(DESTROY_GRACE_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
      }
      logger?.log("YtDlp", "Process $taskId terminated")
      true
    }.getOrDefault(false)
  }

  fun destroyAll() {
    activeProcesses.keys.toList().forEach { destroy(it) }
  }

  private fun buildCommand(paths: YtDlpRuntime.Paths, args: List<String>): List<String> = buildList {
    add(paths.pythonExecutable.absolutePath)
    addAll(paths.pythonFlags)
    add(runtime.runnableScript(paths).absolutePath)
    addAll(runtime.runtimeOptions(paths))
    addAll(args)
  }

  /**
   * Writes the document beside its final name and renames it, so a download never reads a half
   * written file. A failure here only costs the caller the shortcut; the extraction still
   * returns normally and the download falls back to the page URL.
   */
  private fun persistInfoJson(document: String, target: File) {
    runCatching {
      target.parentFile?.mkdirs()
      val staging = File(target.parentFile, "${target.name}.part")
      staging.writeText(document)
      if (!staging.renameTo(target)) {
        target.delete()
        staging.renameTo(target)
      }
    }.onFailure { error ->
      logger?.log("YtDlp", "Could not keep the extraction document: ${error.message}")
    }
  }

  private class CaptureResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
  )

  private fun runCapture(args: List<String>, timeoutMillis: Long): CaptureResult {
    val paths = runtime.ensureReady()
    val builder = ProcessBuilder(buildCommand(paths, args))
    builder.directory(paths.workingDir)
    builder.environment().putAll(runtime.environment(paths))

    val process = builder.start()
    runCatching { process.outputStream.close() }

    val stdoutText = StringBuilder()
    val stderrText = StringBuilder()
    val stdoutThread = drain(process.inputStream.bufferedReader(), stdoutText, "ytdlp-out")
    val stderrThread = drain(process.errorStream.bufferedReader(), stderrText, "ytdlp-err")

    val finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
    if (!finished) {
      process.destroyForcibly()
      stdoutThread.join(STREAM_JOIN_MS)
      stderrThread.join(STREAM_JOIN_MS)
      throw YtDlpException(
        YtDlpException.Kind.TIMEOUT,
        "ERROR: yt-dlp did not finish within ${timeoutMillis}ms",
      )
    }
    stdoutThread.join(STREAM_JOIN_MS)
    stderrThread.join(STREAM_JOIN_MS)
    return CaptureResult(
      exitCode = process.exitValue(),
      stdout = synchronized(stdoutText) { stdoutText.toString() },
      stderr = synchronized(stderrText) { stderrText.toString() },
    )
  }

  /**
   * Reads a stream to completion on its own thread so a process that writes a lot to one
   * stream cannot deadlock on a full pipe while we read the other.
   */
  private fun drain(
    reader: BufferedReader,
    sink: StringBuilder,
    threadName: String,
  ): Thread = Thread {
    runCatching {
      reader.use { input ->
        while (true) {
          val line = input.readLine() ?: break
          synchronized(sink) {
            if (sink.length < MAX_CAPTURED_CHARS) {
              sink.append(line).append('\n')
            }
          }
        }
      }
    }
  }.apply {
    isDaemon = true
    name = threadName
    start()
  }

  /**
   * yt-dlp is asked for `--quiet` with `--dump-single-json`, so stdout should be the document
   * alone. If a build ever slips a log line in front of it, take the outermost JSON object
   * instead of failing the extraction.
   */
  private fun extractJsonDocument(stdout: String): String? {
    val trimmed = stdout.trim()
    if (trimmed.startsWith("{")) return trimmed
    val start = trimmed.indexOf('{')
    val end = trimmed.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    return trimmed.substring(start, end + 1)
  }

  private fun rememberRecent(recent: ArrayDeque<String>, line: String) {
    if (line.isBlank()) return
    if (recent.size >= MAX_RECENT_LINES) recent.removeFirst()
    recent.addLast(line)
  }

  private fun describeFailure(exitCode: Int, stderr: String, stdout: String): String {
    val errorLine = sequenceOf(stderr, stdout)
      .flatMap { it.lineSequence() }
      .map { it.trim() }
      .filter { it.startsWith("ERROR", ignoreCase = true) }
      .lastOrNull()
    if (errorLine != null) return errorLine
    val fallbackLine = sequenceOf(stderr, stdout)
      .flatMap { it.lineSequence() }
      .map { it.trim() }
      .lastOrNull { it.isNotEmpty() }
    return fallbackLine ?: "ERROR: yt-dlp exited with code $exitCode"
  }

  companion object {
    private const val VERSION_TIMEOUT_MILLIS = 20_000L
    private const val DESTROY_GRACE_SECONDS = 2L
    private const val STREAM_JOIN_MS = 2000L
    private const val MAX_CAPTURED_CHARS = 64 * 1024
    private const val MAX_RECENT_LINES = 40
  }
}

/**
 * Turns the progress lines produced by [YtDlpArguments] into numbers, and rebuilds a
 * human-readable line in the shape the engine's existing parser expects.
 */
internal object YtDlpProgressParser {

  data class Update(
    val percent: Float,
    val etaSeconds: Long,
    val totalBytes: Long?,
    val speedBytesPerSecond: Double?,
  ) {
    fun describe(): String {
      val percentText = String.format(Locale.US, "%.1f%%", percent)
      val totalText = totalBytes?.let { formatBytes(it) } ?: "NA"
      val speedText = speedBytesPerSecond?.let { "${formatBytes(it.toLong())}/s" } ?: "NA"
      return "[download]  $percentText of $totalText at $speedText ETA ${formatEta(etaSeconds)}"
    }
  }

  fun parse(line: String): Update? {
    val trimmed = line.trim()
    if (!trimmed.startsWith(YtDlpArguments.PROGRESS_PREFIX)) return null
    val fields = trimmed.removePrefix(YtDlpArguments.PROGRESS_PREFIX).split('|')
    val downloaded = fields.getOrNull(1)?.toLongOrNull()
    val total = fields.getOrNull(2)?.toLongOrNull() ?: fields.getOrNull(3)?.toLongOrNull()
    val speed = fields.getOrNull(4)?.toDoubleOrNull()
    val eta = fields.getOrNull(5)?.toLongOrNull() ?: 0L
    val percent = if (total != null && total > 0L && downloaded != null) {
      ((downloaded.toDouble() * 100.0) / total.toDouble()).toFloat().coerceIn(0f, 100f)
    } else {
      0f
    }
    return Update(percent = percent, etaSeconds = eta, totalBytes = total, speedBytesPerSecond = speed)
  }

  fun isPostProcessing(line: String): Boolean {
    val lower = line.lowercase(Locale.US)
    return "[merger]" in lower ||
      "[extractaudio]" in lower ||
      "[fixup" in lower ||
      "merging formats" in lower
  }

  fun isResumeHint(line: String): Boolean =
    "resuming download at byte" in line.lowercase(Locale.US)

  fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes}B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var value = bytes.toDouble() / 1024.0
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
      value /= 1024.0
      unitIndex++
    }
    return String.format(Locale.US, "%.2f%s", value, units[unitIndex])
  }

  fun formatEta(seconds: Long): String {
    if (seconds <= 0L) return "NA"
    val hours = seconds / 3600L
    val minutes = (seconds % 3600L) / 60L
    val remaining = seconds % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, remaining)
  }
}
