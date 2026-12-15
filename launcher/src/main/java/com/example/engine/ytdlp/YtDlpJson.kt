package com.example.engine.ytdlp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Models for the document yt-dlp prints for `--dump-single-json`.
 *
 * Only the fields a consumer needs are modelled; every other key is ignored by the parser.
 * Field names mirror yt-dlp's own JSON keys so the mapping stays obvious when yt-dlp adds
 * or renames something.
 */
@Serializable
data class YtDlpInfo(
  val id: String? = null,
  val title: String? = null,
  val uploader: String? = null,
  val thumbnail: String? = null,
  val duration: Double? = null,
  @SerialName("extractor_key") val extractorKey: String? = null,
  val extractor: String? = null,
  val formats: List<YtDlpFormat> = emptyList(),
)

@Serializable
data class YtDlpFormat(
  @SerialName("format_id") val formatId: String? = null,
  val ext: String? = null,
  val width: Int? = null,
  val height: Int? = null,
  val fps: Double? = null,
  val vcodec: String? = null,
  val acodec: String? = null,
  val abr: Double? = null,
  val asr: Int? = null,
  val tbr: Double? = null,
  @SerialName("filesize") val fileSize: Long? = null,
  @SerialName("filesize_approx") val fileSizeApproximate: Long? = null,
  @SerialName("format_note") val formatNote: String? = null,
  val url: String? = null,
)
