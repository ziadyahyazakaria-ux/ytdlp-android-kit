package com.example.engine.ytdlp

import java.io.File

/**
 * Builds the command-line arguments handed to yt-dlp.
 *
 * The option set is the one the LOADERS app used through youtubedl-android's
 * `YoutubeDLRequest`, so extraction and download behaviour did not change when the wrapper was
 * removed. The additions are the machine-readable progress template and the absence of
 * `-U`/`--update`: yt-dlp is never allowed to replace itself.
 */
internal object YtDlpArguments {

  /**
   * Marker that prefixes every machine-readable progress line. The download loop keys on it,
   * so it must not appear anywhere else in yt-dlp's output. The prefix is unchanged from the
   * app's previous one so existing parsing keeps working.
   */
  const val PROGRESS_PREFIX = "__LOADERS_PROGRESS__|"

  /**
   * Player clients used for the second YouTube attempt when the default clients come back
   * without a usable audio-only stream.
   */
  const val FALLBACK_YOUTUBE_EXTRACTOR_ARGS =
    "youtube:player_client=android_vr,tv_simply,web_embedded,mweb"

  private const val PROGRESS_TEMPLATE = PROGRESS_PREFIX +
    "%(progress.status)s|%(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
    "%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s"

  fun version(): List<String> = listOf("--version")

  /** Metadata extraction: one JSON document on stdout, nothing else. */
  fun extract(
    url: String,
    cacheDir: File,
    fallbackYoutubeClients: Boolean,
  ): List<String> = buildList {
    add("--dump-single-json")
    // Keeps stdout to the JSON document alone; errors still reach stderr.
    add("--quiet")
    addAll(common(cacheDir))
    addAll(extractorOptions(fallbackYoutubeClients))
    add(url)
  }

  /** Download of one media item into [outputTemplate]. */
  fun download(
    url: String,
    formatSelector: String,
    outputTemplate: String,
    cacheDir: File,
    concurrentFragments: Int,
    fallbackYoutubeClients: Boolean,
    mergeOutputFormat: String?,
  ): List<String> = buildList {
    add(url)
    addAll(common(cacheDir))
    add("-f")
    add(formatSelector)
    add("-o")
    add(outputTemplate)
    add("--newline")
    add("--progress-template")
    add(PROGRESS_TEMPLATE)
    add("--continue")
    add("--no-mtime")
    add("--retries")
    add("3")
    add("--fragment-retries")
    add("3")
    add("--concurrent-fragments")
    add(concurrentFragments.toString())
    addAll(extractorOptions(fallbackYoutubeClients))
    if (!mergeOutputFormat.isNullOrBlank()) {
      add("--merge-output-format")
      add(mergeOutputFormat)
    }
  }

  private fun common(cacheDir: File): List<String> = listOf(
    "--no-playlist",
    "--no-warnings",
    "--socket-timeout",
    "25",
    "--cache-dir",
    cacheDir.absolutePath,
  )

  private fun extractorOptions(fallbackYoutubeClients: Boolean): List<String> =
    if (fallbackYoutubeClients) {
      listOf("--extractor-args", FALLBACK_YOUTUBE_EXTRACTOR_ARGS)
    } else {
      // yt-dlp's external JavaScript components; the runtime itself is supplied by
      // YtDlpRuntime through --js-runtimes.
      listOf("--remote-components", "ejs:github")
    }
}
