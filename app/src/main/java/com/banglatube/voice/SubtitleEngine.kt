package com.banglatube.voice

import org.json.JSONObject

data class Cue(
    val start: Double,
    val end: Double,
    val displayText: String,
    val spokenText: String,
    var slotEnd: Double = end,
    val readyToSpeak: Boolean = true
)

private data class RawCue(val start: Double, val end: Double, val text: String)

object SubtitleEngine {

    private val HTML_TAG_RE = Regex("<[^>]+>|\\{[^}]*\\}")
    private val LEAD_DASH_RE = Regex("^\\s*-\\s*")
    private val MULTI_SPACE_RE = Regex("\\s+")
    private val TIME_RE = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})\\s*-->\\s*(?:(\\d+):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})")
    private val XML_TEXT_RE = Regex("<text[^>]*start=\"([0-9.]+)\"(?:[^>]*dur=\"([0-9.]+)\")?[^>]*>(.*?)</text>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val XML_P_RE = Regex("<p[^>]*t=\"(\\d+)\"(?:[^>]*d=\"(\\d+)\")?[^>]*>(.*?)</p>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val SENTENCE_END_RE = Regex("[।.?!؟…\"'”’)\\]]\\s*$")
    private val CLAUSE_STARTER_RE = Regex(
        "^(?:and|but|so|because|however|then|now|actually|well|also|while|although|whereas|meanwhile|therefore|otherwise|instead|still|yet|or)\\b",
        RegexOption.IGNORE_CASE
    )
    private val DEC_ENTITY_RE = Regex("&#(\\d+);")
    private val HEX_ENTITY_RE = Regex("&#x([0-9a-fA-F]+);")

    fun isMostlyBangla(cues: List<Cue>): Boolean {
        if (cues.isEmpty()) return false
        var bnChars = 0
        var totalLetters = 0
        val sampleLimit = minOf(cues.size, 25)
        for (i in 0 until sampleLimit) {
            for (ch in cues[i].displayText) {
                if (ch in '\u0980'..'\u09FF') {
                    bnChars++
                    totalLetters++
                } else if (ch.isLetter()) {
                    totalLetters++
                }
            }
        }
        return totalLetters > 0 && (bnChars.toDouble() / totalLetters.toDouble()) >= 0.35
    }

    fun parseJson3(payload: String, customWords: Map<String, String>): List<Cue> {
        val raw = mutableListOf<RawCue>()
        try {
            val root = JSONObject(payload)
            val events = root.optJSONArray("events") ?: return emptyList()
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                // tStartMs না থাকলে সেটি ফাঁকা উইন্ডো ইভেন্ট — বাদ দেওয়া হচ্ছে যাতে ০:০০-এ জমা না হয়
                if (!ev.has("tStartMs")) continue
                val segs = ev.optJSONArray("segs") ?: continue
                val sb = StringBuilder()
                var maxOffsetMs = -1L
                for (j in 0 until segs.length()) {
                    val seg = segs.optJSONObject(j) ?: continue
                    val u = seg.optString("utf8", "")
                    if (u.isNotEmpty()) {
                        sb.append(u)
                        if (u.isNotBlank() && seg.has("tOffsetMs")) {
                            val off = seg.optLong("tOffsetMs", -1L)
                            if (off > maxOffsetMs) maxOffsetMs = off
                        }
                    }
                }
                val txt = cleanLine(sb.toString())
                if (txt.isEmpty()) continue
                val startMs = ev.optLong("tStartMs", -1L)
                if (startMs < 0L) continue
                val rawDurMs = ev.optLong("dDurationMs", 2500L).coerceAtLeast(300L)
                // ইউটিউব ASR-এ স্ক্রলিংয়ের কারণে dDurationMs দ্বিগুণ থাকে; tOffsetMs দিয়ে আসল বলার শেষ সময় নেওয়া হচ্ছে
                val speechDurMs = if (maxOffsetMs > 0L) {
                    minOf(rawDurMs, maxOffsetMs + 420L).coerceAtLeast(350L)
                } else {
                    rawDurMs
                }
                val startSec = startMs / 1000.0
                raw.add(RawCue(startSec, startSec + speechDurMs / 1000.0, txt))
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return mergeAndNormalize(raw, customWords)
    }

    fun parseXmlTimedText(payload: String, customWords: Map<String, String>): List<Cue> {
        val raw = mutableListOf<RawCue>()
        for (m in XML_TEXT_RE.findAll(payload)) {
            val start = m.groupValues[1].toDoubleOrNull() ?: continue
            val dur = m.groupValues[2].toDoubleOrNull() ?: 2.5
            val txt = cleanLine(unescapeHtml(m.groupValues[3]))
            if (txt.isNotEmpty()) {
                raw.add(RawCue(start, start + dur.coerceAtLeast(0.3), txt))
            }
        }
        if (raw.isEmpty()) {
            for (m in XML_P_RE.findAll(payload)) {
                val start = (m.groupValues[1].toLongOrNull() ?: continue) / 1000.0
                val dur = (m.groupValues[2].toLongOrNull() ?: 2500L) / 1000.0
                val txt = cleanLine(unescapeHtml(m.groupValues[3]))
                if (txt.isNotEmpty()) {
                    raw.add(RawCue(start, start + dur.coerceAtLeast(0.3), txt))
                }
            }
        }
        return mergeAndNormalize(raw, customWords)
    }

    fun parseSrtOrVtt(payload: String, customWords: Map<String, String>): List<Cue> {
        val raw = mutableListOf<RawCue>()
        val clean = payload.replace("\uFEFF", "").replace("\r", "")
        val blocks = clean.split(Regex("\\n\\s*\\n"))
        for (block in blocks) {
            val rows = block.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            for (k in rows.indices) {
                val m = TIME_RE.find(rows[k]) ?: continue
                val g = m.groupValues
                val s = toSec(g[1], g[2], g[3], g[4])
                val e = toSec(g[5], g[6], g[7], g[8])
                val body = cleanLine(rows.drop(k + 1).joinToString(" "))
                if (body.isNotEmpty()) {
                    raw.add(RawCue(s, maxOf(e, s + 0.35), body))
                }
                break
            }
        }
        return mergeAndNormalize(raw, customWords)
    }

    private fun toSec(h: String, m: String, s: String, ms: String): Double {
        val hh = h.toIntOrNull() ?: 0
        val mm = m.toIntOrNull() ?: 0
        val ss = s.toIntOrNull() ?: 0
        val mss = ms.padEnd(3, '0').take(3).toIntOrNull() ?: 0
        return hh * 3600.0 + mm * 60.0 + ss + mss / 1000.0
    }

    private fun unescapeHtml(s: String): String {
        var t = s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        t = DEC_ENTITY_RE.replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null) code.toChar().toString() else m.value
        }
        t = HEX_ENTITY_RE.replace(t) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null) code.toChar().toString() else m.value
        }
        return t
    }

    private fun cleanLine(raw: String): String {
        var t = raw.replace("\\N", " ").replace("\n", " ")
        t = HTML_TAG_RE.replace(t, " ")
        t = LEAD_DASH_RE.replace(t, "")
        return MULTI_SPACE_RE.replace(t, " ").trim()
    }

    private fun dedupAppend(prev: String, next: String): String {
        if (prev.isEmpty()) return next
        if (next.isEmpty()) return prev
        if (prev.endsWith(next)) return prev
        if (next.startsWith(prev)) return next
        val pWords = prev.split(" ")
        val nWords = next.split(" ")
        val maxOv = minOf(pWords.size, nWords.size, 6)
        for (k in maxOv downTo 1) {
            val tail = pWords.takeLast(k).joinToString(" ")
            val head = nWords.take(k).joinToString(" ")
            if (tail.equals(head, ignoreCase = true)) {
                val rem = nWords.drop(k).joinToString(" ")
                return if (rem.isEmpty()) prev else "$prev $rem"
            }
        }
        return "$prev $next"
    }

    private fun mergeAndNormalize(rawInput: List<RawCue>, customWords: Map<String, String>): List<Cue> {
        val filtered = rawInput
            .sortedBy { it.start }
            .mapNotNull { rc ->
                if (BanglaNormalizer.stripSfxTags(rc.text).isEmpty()) return@mapNotNull null
                val clean = BanglaNormalizer.removeInlineSfx(rc.text)
                if (clean.isEmpty()) return@mapNotNull null
                RawCue(rc.start, maxOf(rc.end, rc.start + 0.25), clean)
            }

        if (filtered.isEmpty()) return emptyList()

        // ওভারল্যাপিং সময় কেটে দেওয়া যাতে আগের লাইনের বাড়তি সময় পরের লাইনের বিরতি ঢেকে না দেয়
        val trimmed = mutableListOf<RawCue>()
        for (i in filtered.indices) {
            val cur = filtered[i]
            val nextStart = if (i + 1 < filtered.size) filtered[i + 1].start else Double.MAX_VALUE
            val clampedEnd = if (cur.end > nextStart && nextStart > cur.start + 0.15) {
                nextStart
            } else {
                cur.end
            }
            trimmed.add(RawCue(cur.start, maxOf(clampedEnd, cur.start + 0.2), cur.text))
        }

        // পূর্ণ ও অর্থবহ একটি করে বাক্য তৈরি (৩-৪টি বাক্য একসাথে জমে ৯.৫ সেকেন্ডের বড় ব্লক হবে না)
        val merged = mutableListOf<RawCue>()
        var curStart = trimmed[0].start
        var curEnd = trimmed[0].end
        var curText = trimmed[0].text

        for (i in 1 until trimmed.size) {
            val nxt = trimmed[i]
            val gap = nxt.start - curEnd
            val combinedDur = nxt.end - curStart
            val endsSentence = SENTENCE_END_RE.containsMatchIn(curText)
            val naturalClauseBreak = (combinedDur >= 3.8 || curText.length >= 60) &&
                CLAUSE_STARTER_RE.containsMatchIn(nxt.text)

            val canMerge = !endsSentence &&
                !naturalClauseBreak &&
                gap < 0.45 &&
                combinedDur <= 6.2 &&
                (curText.length + nxt.text.length) <= 115

            if (canMerge) {
                curText = dedupAppend(curText, nxt.text)
                curEnd = maxOf(curEnd, nxt.end)
            } else {
                merged.add(RawCue(curStart, curEnd, curText))
                curStart = nxt.start
                curEnd = nxt.end
                curText = nxt.text
            }
        }
        merged.add(RawCue(curStart, curEnd, curText))

        val result = mutableListOf<Cue>()
        for (m in merged) {
            val spoken = BanglaNormalizer.normalize(m.text, customWords)
            if (spoken.isNotBlank()) {
                result.add(Cue(m.start, m.end, m.text, spoken, m.end, true))
            }
        }

        for (i in result.indices) {
            val cur = result[i]
            val nextStart = if (i + 1 < result.size) result[i + 1].start else cur.end + 2.5
            val minEnd = maxOf(cur.end, cur.start + 0.5)
            cur.slotEnd = if (nextStart > cur.start + 0.35) {
                minOf(nextStart - 0.04, minEnd + 0.65)
            } else {
                minEnd
            }
        }
        return result
    }
}
