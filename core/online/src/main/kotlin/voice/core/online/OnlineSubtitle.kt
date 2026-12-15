package voice.core.online

/**
 * One subtitle cue of an online chapter, relative to the chapter start.
 * [endMs] is exclusive and defaults to the next cue's start when a source
 * cannot provide it.
 */
public data class OnlineSubtitleCue(
  val startMs: Long,
  val endMs: Long,
  val text: String,
)

/**
 * Parses WebVTT and SRT subtitle documents into [OnlineSubtitleCue]s.
 * Used by backends that hand out a transcript file (e.g. the podcast
 * namespace `<podcast:transcript>`); extension sources return structured
 * JSON cues instead and never need this.
 */
public object SubtitleTextParser {

  private const val TIMESTAMP = """(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})"""
  private val timingRegex = Regex("""$TIMESTAMP\s*-->\s*$TIMESTAMP""")

  /** Returns the cues in document order; an empty list when nothing parses. */
  public fun parse(content: String): List<OnlineSubtitleCue> {
    val cues = ArrayList<OnlineSubtitleCue>(64)
    val lines = content.lineSequence().toList()
    var index = 0
    while (index < lines.size) {
      val match = timingRegex.find(lines[index])
      if (match == null) {
        index++
        continue
      }
      val startMs = toMillis(match, 1)
      val endMs = toMillis(match, 5)
      index++
      val text = buildList {
        while (index < lines.size && lines[index].isNotBlank()) {
          add(lines[index].trim())
          index++
        }
      }.joinToString("\n")
      if (text.isNotBlank() && endMs > startMs) {
        cues += OnlineSubtitleCue(startMs = startMs, endMs = endMs, text = text)
      }
    }
    return cues
  }

  /** Fills gaps with the previous cue's end so highlighting never stalls. */
  public fun withFilledGaps(cues: List<OnlineSubtitleCue>): List<OnlineSubtitleCue> {
    return cues.mapIndexed { i, cue ->
      if (i == cues.lastIndex) {
        cue
      } else {
        val nextStart = cues[i + 1].startMs
        if (cue.endMs < nextStart) cue.copy(endMs = nextStart) else cue
      }
    }
  }

  private fun toMillis(
    match: MatchResult,
    offset: Int,
  ): Long {
    val hours = match.groups[offset]?.value?.toLong() ?: 0L
    val minutes = match.groupValues[offset + 1].toLong()
    val seconds = match.groupValues[offset + 2].toLong()
    val fraction = match.groupValues[offset + 3].padEnd(3, '0').toLong()
    return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + fraction
  }
}
