package com.example.lyrics

import java.util.regex.Pattern

object LyricsParser {
    // Regex to match timestamp patterns like [00:12.34], [0:12.3],
    // [00:12], or [1:02:03] (optional hours). One-digit minutes/fractions
    // and hour forms occur in real LRC files and previously made those
    // lines (or the whole file) unparseable.
    private val TIMESTAMP_PATTERN: Pattern =
        Pattern.compile("\\[(?:(\\d{1,3}):)?(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]")

    // Enhanced-LRC word timestamps embedded in the line text, e.g.
    // "[00:12.00]<00:12.00>word <00:12.50>word"; they are timing, not text.
    private val WORD_TIMESTAMP_PATTERN = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")

    fun parse(lyricsText: String?): LyricState {
        if (lyricsText.isNullOrBlank()) return LyricState.None

        val lines = lyricsText.split("\n", "\r\n")
        val parsedLines = mutableListOf<LyricLine>()
        var hasTimestamp = false
        
        var currentAgent: String? = null

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            // Skip common metadata headers in LRC files like [ti:Title] [ar:Artist]
            if (trimmed.startsWith("[ti:") || trimmed.startsWith("[ar:") || 
                trimmed.startsWith("[al:") || trimmed.startsWith("[by:") || 
                trimmed.startsWith("[offset:")) {
                continue
            }

            if (trimmed.startsWith("<") && trimmed.endsWith(">") && parsedLines.isNotEmpty()) {
                val wordsContent = trimmed.substring(1, trimmed.length - 1)
                val wordTokens = wordsContent.split("|")
                val parsedWords = mutableListOf<LyricWord>()
                for (token in wordTokens) {
                    val parts = token.split(":")
                    if (parts.size >= 3) {
                        val wordText = parts.dropLast(2).joinToString(":")
                        val startSec = parts[parts.size - 2].toDoubleOrNull() ?: 0.0
                        val endSec = parts[parts.size - 1].toDoubleOrNull() ?: 0.0
                        parsedWords.add(LyricWord(wordText, (startSec * 1000).toLong(), (endSec * 1000).toLong()))
                    }
                }
                if (parsedWords.isNotEmpty()) {
                    val lastLine = parsedLines.removeAt(parsedLines.lastIndex)
                    parsedLines.add(lastLine.copy(words = parsedWords))
                }
                continue
            }

            val matcher = TIMESTAMP_PATTERN.matcher(trimmed)
            val timestamps = mutableListOf<Long>()
            var lastMatchEnd = 0

            while (matcher.find()) {
                val hours = matcher.group(1)?.toLongOrNull() ?: 0L
                val minStr = matcher.group(2) ?: "0"
                val secStr = matcher.group(3) ?: "0"
                val msStr = matcher.group(4) ?: "0"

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
                timestamps.add(totalMs)
                lastMatchEnd = matcher.end()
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
                } else if (lyricText.contains("{agent:")) {
                    val agentRegex = Regex("\\\\{agent:([^}]+)\\\\}")
                    val agentMatch = agentRegex.find(lyricText)
                    if (agentMatch != null) {
                        currentAgent = agentMatch.groupValues[1]
                        lyricText = lyricText.replace(agentMatch.value, "")
                    }
                }

                lyricText = lyricText.trim()

                for (time in timestamps) {
                    parsedLines.add(LyricLine(time, lyricText, isBackground = currentBg, agent = currentAgent))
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
