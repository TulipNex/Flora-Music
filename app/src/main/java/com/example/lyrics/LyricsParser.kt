package com.example.lyrics

import java.util.regex.Pattern

object LyricsParser {
    // Regex to match timestamp patterns like [00:12.34], [0:12.3],
    // [00:12], [00:12:34] (colon fraction, the other common LRC
    // spelling), or [1:02:03.50] (hours, only with a fraction).
    // Reading [00:12:34] as hours:minutes:seconds put every such line
    // at 12:34 instead of 0:12.34; a three-group stamp without a
    // fraction is mm:ss:xx in LRC, and songs past an hour write
    // minutes past 59 ([62:03.00]).
    private val TIMESTAMP_PATTERN: Pattern =
        Pattern.compile(
            "\\[(?:(\\d{1,3}):(\\d{2}):(\\d{2})[.:](\\d{1,3})" +
                "|(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?)\\]"
        )

    // Enhanced-LRC word timestamps embedded in the line text, e.g.
    // "[00:12.00]<00:12.00>word <00:12.50>word"; they are timing, not text.
    private val WORD_TIMESTAMP_PATTERN =
        Regex("""<\d{1,3}:\d{1,2}(?::\d{1,2})?(?:[.:]\d{1,3})?>""")

    // Known LRC metadata keys only, any case: [Ti:...]/[length:...] were
    // not skipped by the old lowercase prefix check, and an any-key
    // pattern would eat sung lines like "[Chorus: la la la]".
    private val METADATA_PATTERN = Regex(
        """^\[(ti|ar|al|by|offset|length|re|ve|au|id|hash|sign|total|language|lang|created|editor|tool|version):.*]$""",
        RegexOption.IGNORE_CASE
    )

    // [offset:+500] shifts every timestamp by that many milliseconds.
    // It was only skipped as metadata, so LRC files carrying a nonzero
    // offset (KuGou/LRCLib/embedded) played permanently out of sync.
    private val OFFSET_PATTERN = Regex(
        """^\s*\[offset:\s*([+-]?\d+)\s*]""",
        RegexOption.IGNORE_CASE
    )

    private val AGENT_PATTERN = Regex("""\{agent:([^}]+)\}""")

    fun parse(lyricsText: String?): LyricState {
        if (lyricsText.isNullOrBlank()) return LyricState.None

        val lines = lyricsText.split("\n", "\r\n")
        val offsetMs = lines.mapNotNull { OFFSET_PATTERN.find(it) }
            .lastOrNull()?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val parsedLines = mutableListOf<LyricLine>()
        var hasTimestamp = false
        

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            // Skip metadata headers in LRC files like [ti:Title] [ar:Artist]
            if (trimmed.matches(METADATA_PATTERN)) {
                continue
            }

            if (trimmed.startsWith("<") && trimmed.endsWith(">") && parsedLines.isNotEmpty()) {
                val wordsContent = trimmed.substring(1, trimmed.length - 1)
                val wordTokens = wordsContent.split("|")
                val parsedWords = mutableListOf<LyricWord>()
                var validWordLine = wordTokens.isNotEmpty()
                for (token in wordTokens) {
                    val parts = token.split(":")
                    val startSec = if (parts.size >= 3) parts[parts.size - 2].trim().toDoubleOrNull() else null
                    val endSec = if (parts.size >= 3) parts[parts.size - 1].trim().toDoubleOrNull() else null
                    if (startSec == null || endSec == null) {
                        // A sung line in angle brackets ("<I love you: 3:16>")
                        // is not a word-timing line; defaulting the times
                        // to 0 ate it and attached bogus words to the
                        // previous line.
                        validWordLine = false
                        break
                    }
                    val wordText = parts.dropLast(2).joinToString(":")
                    parsedWords.add(
                        LyricWord(
                            wordText,
                            ((startSec * 1000).toLong() + offsetMs).coerceAtLeast(0),
                            ((endSec * 1000).toLong() + offsetMs).coerceAtLeast(0)
                        )
                    )
                }
                if (validWordLine && parsedWords.isNotEmpty()) {
                    val lastLine = parsedLines.removeAt(parsedLines.lastIndex)
                    parsedLines.add(lastLine.copy(words = parsedWords))
                    continue
                }
            }

            // Timestamps only count at the start of the line (possibly
            // several in a row): a bracketed time inside sung text
            // ("John [3:16] said…") previously turned plain lyrics
            // "synced", dropped the text before it, and duplicated the
            // text after a second mid-line timestamp.
            val matcher = TIMESTAMP_PATTERN.matcher(trimmed)
            val timestamps = mutableListOf<Long>()
            var lastMatchEnd = 0
            var pos = 0

            while (pos < trimmed.length) {
                matcher.region(pos, trimmed.length)
                if (!matcher.lookingAt()) break
                // Groups 1-4: h:mm:ss.frac; groups 5-7: mm:ss[.frac]
                // (the fraction separator may be ':' as in [00:12:34]).
                val hours = matcher.group(1)?.toLongOrNull() ?: 0L
                val minStr = matcher.group(2) ?: matcher.group(5) ?: "0"
                val secStr = matcher.group(3) ?: matcher.group(6) ?: "0"
                val msStr = matcher.group(4) ?: matcher.group(7) ?: "0"

                val minutes = minStr.toLongOrNull() ?: 0L
                val seconds = secStr.toLongOrNull() ?: 0L
                
                // Fraction digits scale by length: 1 = tenths, 2 =
                // centiseconds (common in LRC), 3 = milliseconds.
                val msVal = msStr.toLongOrNull() ?: 0L
                val ms = when (msStr.length) {
                    1 -> msVal * 100L
                    2 -> msVal * 10L
                    else -> msVal
                }

                val totalMs = ((hours * 60 + minutes) * 60 + seconds) * 1000L + ms
                timestamps.add((totalMs + offsetMs).coerceAtLeast(0))
                lastMatchEnd = matcher.end()
                pos = matcher.end()
                while (pos < trimmed.length && trimmed[pos] == ' ') pos++
            }

            if (timestamps.isNotEmpty()) {
                hasTimestamp = true
                var lyricText = trimmed.substring(lastMatchEnd)
                    .replace(WORD_TIMESTAMP_PATTERN, "")
                    .trim()
                
                var currentBg = false
                if (lyricText.contains("{bg}")) {
                    currentBg = true
                    lyricText = lyricText.replace("{bg}", "")
                }
                // Per line, not sticky: toLRC tags every agent line, so
                // an untagged line after a v2 line is the main vocalist,
                // not still v2.
                var lineAgent: String? = null
                if (lyricText.contains("{agent:")) {
                    // Raw string: the previous "\\\\{agent..." pattern
                    // matched a literal backslash, so the {agent:v2} tag
                    // TTMLParser.toLRC emits was never stripped and showed
                    // as lyric text on duet lines.
                    val agentMatch = AGENT_PATTERN.find(lyricText)
                    if (agentMatch != null) {
                        lineAgent = agentMatch.groupValues[1]
                        lyricText = lyricText.replace(agentMatch.value, "")
                    }
                }

                lyricText = lyricText.trim()

                for (time in timestamps) {
                    parsedLines.add(LyricLine(time, lyricText, isBackground = currentBg, agent = lineAgent))
                }
            } else {
                // An untimed sung line inside a synced file (continuation
                // line, section header, intro line before the first
                // timestamp) was silently dropped. Keep it at the
                // previous line's time (0 before the first). When the
                // file has no timestamps at all the Static branch below
                // still returns the original text untouched.
                val text = trimmed.replace(WORD_TIMESTAMP_PATTERN, "").trim()
                if (text.isNotEmpty()) {
                    parsedLines.add(
                        LyricLine(parsedLines.lastOrNull()?.timestampMs ?: 0L, text)
                    )
                }
            }
        }

        return if (hasTimestamp && parsedLines.isNotEmpty()) {
            // Sort by time in case there were multiple timestamps on different lines out of order
            val sortedLines = parsedLines.sortedBy { it.timestampMs }
            LyricState.Synced(sortedLines)
        } else {
            // If no timestamps detected, treat as Static lyrics
            LyricState.Static(lyricsText)
        }
    }

    /**
     * Helper to retrieve currently highlighted lyric line based on track play time
     */
    fun getActiveLineIndex(lines: List<LyricLine>, currentPositionMs: Long): Int {
        if (lines.isEmpty()) return -1
        
        // Find the last lyric line whose timestamp is <= currentPositionMs
        var activeIndex = -1
        for (i in lines.indices) {
            if (lines[i].timestampMs <= currentPositionMs) {
                activeIndex = i
            } else {
                break
            }
        }
        return activeIndex
    }
}
