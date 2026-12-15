package com.example.engine.ytdlp

import android.content.Context
import java.io.File

/**
 * The public API of this library.
 *
 * yt-dlp runs as a child process of a bundled CPython interpreter: the interpreter, QuickJS and
 * the LGPL FFmpeg build ship as executables in the app's native library directory, and the
 * standard library plus the yt-dlp release ship as assets that are unpacked into app storage on
 * first use. Nothing is linked into the app, so the app stays free of yt-dlp's licensing terms
 * (yt-dlp is Unlicense; the interpreter, JavaScript engine and FFmpeg are permissive or LGPL).
 *
 * Five entry points, and no more:
 *
 *  - [initialize] prepares the runtime once and throws [YtDlpException] if it cannot,
 *  - [version] returns the yt-dlp version the interpreter reports,
 *  - [extractInfo] returns the metadata document for a URL,
 *  - [download] runs one download and reports progress line by line,
 *  - [cancel] and [cancelAll] stop running downloads.
 *
 * Every suspend function does its work on [kotlinx.coroutines.Dispatchers.IO]; call them from
 * whatever scope fits the caller. Progress callbacks run on a background thread.
 *
 * One instance per process is enough: the runtime is resolved once and cached, and [cancel]
 * addresses downloads by the `taskId` given to [download].
 */
class YtDlp(
  context: Context,
  logger: YtDlpLogger? = null,
) {

  private val runtime = YtDlpRuntime(context.applicationContext, logger)
  private val runner = YtDlpProcessRunner(runtime, logger)

  /**
   * Resolves the interpreter, unpacks the assets and prepares the FFmpeg/QuickJS paths.
   * Safe to call repeatedly; the work happens once. Throws [YtDlpException] with
   * [YtDlpException.Kind.RUNTIME_UNAVAILABLE] when a shipped piece is missing.
   */
  fun initialize() {
    runtime.ensureReady()
  }

  /** `yt-dlp --version`, or null when the interpreter or the script cannot run. */
  suspend fun version(): String? = runner.version()

  /**
   * Runs `yt-dlp --dump-single-json` for [url] and returns the parsed document.
   *
   * [cacheDir] is yt-dlp's own `--cache-dir`; [fallbackYoutubeClients] switches to the
   * alternate YouTube player clients, which is the second attempt a caller makes when the
   * default clients come back without a usable audio-only stream.
   *
   * [timeoutMillis] is the budget for this one call, retries and socket waits included, so the
   * caller decides how long a page may take. [infoJsonFile] asks for the document yt-dlp printed
   * to be kept at that path; pass the file to [download] to skip the second extraction.
   */
  suspend fun extractInfo(
    url: String,
    cacheDir: File,
    fallbackYoutubeClients: Boolean = false,
    timeoutMillis: Long = DEFAULT_EXTRACT_TIMEOUT_MILLIS,
    infoJsonFile: File? = null,
  ): YtDlpInfo = runner.info(
    args = YtDlpArguments.extract(
      url = url,
      cacheDir = cacheDir,
      fallbackYoutubeClients = fallbackYoutubeClients,
    ),
    timeoutMillis = timeoutMillis,
    infoJsonFile = infoJsonFile,
  )

  /**
   * Runs one download and blocks until yt-dlp exits, forwarding progress as
   * `(percent, etaSeconds, line)`.
   *
   * [onProgress] receives a rebuilt `[download] 45.2% of 1.20GiB at 2.34MiB/s ETA 00:03:12`
   * line as well as yt-dlp's own post-processing lines, so a caller can drive a progress bar
   * and detect the merge step. Throws [YtDlpException] when yt-dlp reports a failure; the
   * message is yt-dlp's own error line.
   */
  suspend fun download(
    request: YtDlpDownloadRequest,
    onProgress: suspend (percent: Float, etaSeconds: Long, line: String) -> Unit,
  ): Int = runner.download(
    taskId = request.taskId,
    args = YtDlpArguments.download(
      url = request.url,
      formatSelector = request.formatSelector,
      outputTemplate = request.outputTemplate,
      cacheDir = request.cacheDir,
      concurrentFragments = request.concurrentFragments,
      fallbackYoutubeClients = request.fallbackYoutubeClients,
      mergeOutputFormat = request.mergeOutputFormat,
      infoJsonFile = request.infoJsonFile,
    ),
    onProgress = onProgress,
  )

  /**
   * Terminates the download started with this [taskId]. Returns true when a live process was
   * found. yt-dlp keeps its `.part` files, so a later run with `--continue` resumes.
   */
  fun cancel(taskId: String): Boolean = runner.destroy(taskId)

  /** Terminates every download this instance started. */
  fun cancelAll() {
    runner.destroyAll()
  }

  companion object {
    /**
     * Default budget for one metadata extraction, retries and socket waits included. It is
     * deliberately short: an extraction that has not produced a document in half a minute is
     * better abandoned and retried than allowed to run for minutes over the radio.
     */
    const val DEFAULT_EXTRACT_TIMEOUT_MILLIS = 28_000L
  }
}

/** Optional sink for the library's diagnostics. Never receives URLs' query strings or cookies. */
fun interface YtDlpLogger {
  fun log(tag: String, message: String)
}

/**
 * The one exception this library throws. [kind] says which stage failed; [message] is either
 * the missing piece or yt-dlp's own error line, so callers can map it to their own error codes
 * without losing the original text.
 */
class YtDlpException(
  val kind: Kind,
  message: String,
  cause: Throwable? = null,
) : Exception(message, cause) {

  enum class Kind {
    /** A shipped piece is missing: interpreter, shared library, or the bundled yt-dlp script. */
    RUNTIME_UNAVAILABLE,

    /** yt-dlp exited non-zero, or printed nothing usable. */
    EXECUTION_FAILED,

    /** yt-dlp did not finish inside the timeout for this call. */
    TIMEOUT,

    /** yt-dlp printed a metadata document this library could not parse. */
    BAD_OUTPUT,
  }
}

/** One download: the URL, how to select the format, and where yt-dlp may write. */
data class YtDlpDownloadRequest(
  /** Handle used by [YtDlp.cancel]; unique per running attempt. */
  val taskId: String,
  val url: String,
  /** A yt-dlp `-f` selector, for example `bestvideo[height<=?720]+bestaudio/best`. */
  val formatSelector: String,
  /** A yt-dlp `-o` template, for example `${dir}/%(title)s.%(ext)s`. */
  val outputTemplate: String,
  /** yt-dlp's `--cache-dir`. */
  val cacheDir: File,
  /** `--concurrent-fragments`. */
  val concurrentFragments: Int = 4,
  /** Use the alternate YouTube player clients for this attempt. */
  val fallbackYoutubeClients: Boolean = false,
  /** `--merge-output-format`, for downloads that need a merge. */
  val mergeOutputFormat: String? = null,
  /**
   * A document an earlier [YtDlp.extractInfo] kept, for `--load-info-json`. When set, yt-dlp
   * downloads straight from it and never touches [url]; the stream URLs inside it carry their
   * own expiry, so the caller is responsible for passing only a recent document.
   */
  val infoJsonFile: File? = null,
)
