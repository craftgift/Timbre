package voice.features.playbackScreen

import voice.core.collectionSave.id3ArtworkAndLyrics
import voice.core.data.TrackSidecars
import voice.core.online.OnlineSubtitleCue

internal data class TrackDisplay(
  val cover: ByteArray? = null,
  val cues: List<OnlineSubtitleCue> = emptyList(),
)

internal fun TrackSidecars.display(): TrackDisplay {
  val frames = mp3Header?.let(::id3ArtworkAndLyrics).orEmpty()
  val external = lyrics?.let { bytes ->
    val bom = bytes.take(2)
    val charset = if (bom == listOf<Byte>(-1, -2) || bom == listOf<Byte>(-2, -1)) Charsets.UTF_16 else Charsets.UTF_8
    parseLyrics(bytes.toString(charset))
  }.orEmpty()
  return TrackDisplay(
    cover = cover ?: frames["APIC"]?.picture(),
    cues = external.ifEmpty { frames["USLT"]?.lyricText()?.let(::parseLyrics).orEmpty() },
  )
}

private fun ByteArray.afterDescription(start: Int): Int? {
  val width = when (firstOrNull()?.toInt()) {
    0, 3 -> 1
    1, 2 -> 2
    else -> return null
  }
  for (index in start..size - width step width) {
    if (this[index].toInt() == 0 && this[index + width - 1].toInt() == 0) return index + width
  }
  return null
}

private fun ByteArray.picture(): ByteArray? {
  val mimeEnd = (1 until size).firstOrNull { this[it].toInt() == 0 } ?: return null
  val offset = afterDescription(mimeEnd + 2) ?: return null
  return if (offset < size) copyOfRange(offset, size) else null
}

private fun ByteArray.lyricText(): String? {
  val offset = afterDescription(4) ?: return null
  val charset = when (this[0].toInt()) {
    0 -> Charsets.ISO_8859_1
    1 -> Charsets.UTF_16
    2 -> Charsets.UTF_16BE
    else -> Charsets.UTF_8
  }
  return String(this, offset, size - offset, charset).trimEnd('\u0000')
}

private val stamp = Regex("""\[(\d{1,6}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
private val offsetTag = Regex("""\[offset:([+-]?\d{1,9})]""", RegexOption.IGNORE_CASE)

internal fun parseLyrics(text: String): List<OnlineSubtitleCue> {
  val offset = offsetTag.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
  val lines = sortedMapOf<Long, MutableList<String>>()
  var count = 0
  var total = 0
  for (line in text.removePrefix("\uFEFF").lineSequence()) {
    val times = stamp.findAll(line).take(64).toList()
    if (times.isEmpty()) continue
    val lyric = line.substring(times.last().range.last + 1).trim()
    if (lyric.isEmpty()) continue
    for (match in times) {
      total += lyric.length
      if (++count > 10000 || total > 1024 * 1024) return emptyList()
      val (minutes, seconds, fraction) = match.destructured
      val time = minutes.toLong() * 60000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toLong() - offset
      lines.getOrPut(time.coerceAtLeast(0)) { mutableListOf() }.add(lyric)
    }
  }
  val starts = lines.keys.toList()
  return starts.mapIndexed { index, start ->
    OnlineSubtitleCue(start, starts.getOrNull(index + 1) ?: Long.MAX_VALUE, lines.getValue(start).joinToString("\n"))
  }
}
