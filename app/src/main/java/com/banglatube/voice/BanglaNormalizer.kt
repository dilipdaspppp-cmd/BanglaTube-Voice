package com.banglatube.voice

import java.util.Locale

object BanglaNormalizer {

    private val TECH_WORDS = linkedMapOf(
        "AI" to "এ আই", "GPU" to "জিপিইউ", "GPUs" to "জিপিইউ", "CPU" to "সি পি ইউ", "CPUs" to "সি পি ইউ",
        "TPU" to "টি পি ইউ", "TPUs" to "টি পি ইউ", "NPU" to "এন পি ইউ", "ASIC" to "এ সিক",
        "RAM" to "র‍্যাম", "VRAM" to "ভি র‍্যাম", "ROM" to "রম", "SSD" to "এস এস ডি", "HDD" to "এইচ ডি ডি",
        "NVMe" to "এন ভি এম ই", "PCIe" to "পি সি আই ই", "NVLink" to "এন ভি লিংক", "CUDA" to "কুডা",
        "HGX" to "এইচ জি এক্স", "HDX" to "এইচ ডি এক্স", "DGX" to "ডি জি এক্স", "GB200" to "জি বি দুইশো",
        "LLM" to "এল এল এম", "LLMs" to "এল এল এম", "API" to "এ পি আই", "APIs" to "এ পি আই",
        "SDK" to "এস ডি কে", "UI" to "ইউ আই", "UX" to "ইউ এক্স", "OS" to "ও এস", "IT" to "আই টি",
        "IP" to "আই পি", "URL" to "ইউ আর এল", "HTTP" to "এইচ টি টি পি", "HTTPS" to "এইচ টি টি পি এস",
        "HTML" to "এইচ টি এম এল", "CSS" to "সি এস এস", "SQL" to "এস কিউ এল", "JSON" to "জেসন",
        "USB" to "ইউ এস বি", "HDMI" to "এইচ ডি এম আই", "Wi-Fi" to "ওয়াইফাই", "WiFi" to "ওয়াইফাই",
        "5G" to "ফাইভ জি", "4G" to "ফোর জি", "3G" to "থ্রি জি", "LED" to "এল ই ডি", "OLED" to "ও এল ই ডি",
        "LCD" to "এল সি ডি", "RGB" to "আর জি বি", "HDR" to "এইচ ডি আর", "FPS" to "এফ পি এস",
        "Tbps" to "টেরাবিট পার সেকেন্ড", "Gbps" to "গিগাবিট পার সেকেন্ড", "Mbps" to "মেগাবিট পার সেকেন্ড",
        "GHz" to "গিগাহার্টজ", "MHz" to "মেগাহার্টজ", "Hz" to "হার্টজ",
        "TB" to "টেরাবাইট", "GB" to "গিগাবাইট", "MB" to "মেগাবাইট", "KB" to "কিলোবাইট",
        "GW" to "গিগাওয়াট", "MW" to "মেগাওয়াট", "kW" to "কিলোওয়াট",
        "FP8" to "এফ পি আট", "FP16" to "এফ পি ষোলো", "BF16" to "বি এফ ষোলো", "INT8" to "ইন্ট আট",
        "x86" to "এক্স ছিয়াশি", "ARM" to "আর্ম",
        "NVIDIA" to "এনভিডিয়া", "AMD" to "এ এম ডি", "Intel" to "ইন্টেল", "Supermicro" to "সুপারমাইক্রো",
        "OpenAI" to "ওপেন এ আই", "Google" to "গুগল", "YouTube" to "ইউটিউব", "Meta" to "মেটা",
        "AWS" to "এ ডব্লিউ এস", "Tesla" to "টেসলা", "Python" to "পাইথন", "Colab" to "কোল্যাব",
        "NASA" to "নাসা", "USA" to "ইউ এস এ", "UK" to "ইউ কে", "CEO" to "সি ই ও", "CTO" to "সি টি ও",
        "PDF" to "পি ডি এফ", "MP4" to "এম পি ফোর", "SRT" to "এস আর টি"
    )

    private val EN_LETTER_BN = mapOf(
        "a" to "এ", "b" to "বি", "c" to "সি", "d" to "ডি", "e" to "ই", "f" to "এফ", "g" to "জি",
        "h" to "এইচ", "i" to "আই", "j" to "জে", "k" to "কে", "l" to "এল", "m" to "এম", "n" to "এন",
        "o" to "ও", "p" to "পি", "q" to "কিউ", "r" to "আর", "s" to "এস", "t" to "টি", "u" to "ইউ",
        "v" to "ভি", "w" to "ডব্লিউ", "x" to "এক্স", "y" to "ওয়াই", "z" to "জেড"
    )

    private val SFX_KEYWORDS = listOf(
        "হাসি", "হাসছে", "হাসির", "অট্টহাসি", "মুচকি", "কান্না", "কাঁদ", "চিৎকার", "চিল্লা", "চেঁচা",
        "আর্তনাদ", "গোঙানি", "সংগীত", "সঙ্গীত", "মিউজিক", "গান", "গাইছে", "সুর", "বাজনা",
        "করতালি", "হাততালি", "তালি", "দীর্ঘশ্বাস", "নিঃশ্বাস", "হাঁপা", "কাশি", "হাঁচি", "গর্জন",
        "শিস", "ফিসফিস", "কোলাহল", "উল্লাস", "হইচই", "শব্দ", "আওয়াজ", "আওয়াজ", "নীরবতা",
        "laugh", "chuckle", "giggle", "snicker", "cry", "sob", "weep", "scream", "shout", "yell",
        "shriek", "roar", "groan", "moan", "gasp", "sigh", "pant", "cough", "sneeze", "whisper",
        "music", "singing", "song", "applause", "clap", "cheer", "crowd", "noise", "sound",
        "silence", "beep", "bell", "alarm", "horn", "explosion", "thunder", "rain", "wind", "bark"
    )

    private val SFX_BRACKET_RE = Regex("[\\[\\(]([^\\]\\)]{1,60})[\\]\\)]")
    private val MUSIC_NOTE_RE = Regex("[♪♫♬]+[^♪♫♬]*[♪♫♬]+|[♪♫♬]+")
    private val PUNCT_ONLY_RE = Regex("[\\s\\-–—,.।!?;:*\"'()\\[\\]]+")

    private val BN_0_99 = arrayOf(
        "শূন্য", "এক", "দুই", "তিন", "চার", "পাঁচ", "ছয়", "সাত", "আট", "নয়",
        "দশ", "এগারো", "বারো", "তেরো", "চৌদ্দ", "পনেরো", "ষোলো", "সতেরো", "আঠারো", "উনিশ",
        "বিশ", "একুশ", "বাইশ", "তেইশ", "চব্বিশ", "পঁচিশ", "ছাব্বিশ", "সাতাশ", "আটাশ", "ঊনত্রিশ",
        "ত্রিশ", "একত্রিশ", "বত্রিশ", "তেত্রিশ", "চৌত্রিশ", "পঁয়ত্রিশ", "ছত্রিশ", "সাঁইত্রিশ", "আটত্রিশ", "ঊনচল্লিশ",
        "চল্লিশ", "একচল্লিশ", "বিয়াল্লিশ", "তেতাল্লিশ", "চুয়াল্লিশ", "পঁয়তাল্লিশ", "ছেচল্লিশ", "সাতচল্লিশ", "আটচল্লিশ", "ঊনপঞ্চাশ",
        "পঞ্চাশ", "একান্ন", "বাহান্ন", "তিপ্পান্ন", "চুয়ান্ন", "পঞ্চান্ন", "ছাপ্পান্ন", "সাতান্ন", "আটান্ন", "ঊনষাট",
        "ষাট", "একষট্টি", "বাষট্টি", "তেষট্টি", "চৌষট্টি", "পঁয়ষট্টি", "ছেষট্টি", "সাতষট্টি", "আটষট্টি", "ঊনসত্তর",
        "সত্তর", "একাত্তর", "বাহাত্তর", "তিয়াত্তর", "চুয়াত্তর", "পঁচাত্তর", "ছিয়াত্তর", "সাতাত্তর", "আটাত্তর", "ঊনআশি",
        "আশি", "একাশি", "বিরাশি", "তিরাশি", "চুরাশি", "পঁচাশি", "ছিয়াশি", "সাতাশি", "আটাশি", "ঊননব্বই",
        "নব্বই", "একানব্বই", "বিরানব্বই", "তিরানব্বই", "চুরানব্বই", "পঁচানব্বই", "ছিয়ানব্বই", "সাতানব্বই", "আটানব্বই", "নিরানব্বই"
    )

    private const val NUM_PAT = "[0-9০-৯]+(?:(?:,[0-9০-৯]{2,3})*,[0-9০-৯]{3})?(?:\\.[0-9০-৯]+)?"

    private val BN_ORD_MAP = mapOf(
        "1ম" to "প্রথম", "2য়" to "দ্বিতীয়", "2য়" to "দ্বিতীয়", "3য়" to "তৃতীয়", "3য়" to "তৃতীয়",
        "4র্থ" to "চতুর্থ", "5ম" to "পঞ্চম", "6ষ্ঠ" to "ষষ্ঠ", "7ম" to "সপ্তম", "8ম" to "অষ্টম",
        "9ম" to "নবম", "10ম" to "দশম", "1লা" to "পহেলা", "2রা" to "দোসরা", "3রা" to "তেসরা", "4ঠা" to "চৌঠা",
        "1st" to "প্রথম", "2nd" to "দ্বিতীয়", "3rd" to "তৃতীয়", "4th" to "চতুর্থ", "5th" to "পঞ্চম",
        "6th" to "ষষ্ঠ", "7th" to "সপ্তম", "8th" to "অষ্টম", "9th" to "নবম", "10th" to "দশম"
    )

    private val BN_CURR = mapOf(
        "\u0024" to "ডলার", "₹" to "রুপি", "৳" to "টাকা", "€" to "ইউরো", "£" to "পাউন্ড"
    )

    private val BN_SUFFIX_RE = Regex("^(?:টার|টির|টায়|টায়|টাতে|টিতে|টাকে|টিকে|গুলো|গুলি|জনের|জন|টি|টা|তম|শে|বার|গুণ|ই|তে|কে|এর|র|য়|য়)(?![\\u0980-\\u09FF])")

    private val EN_UNIT_MAP = mapOf(
        "u" to "ইউ", "k" to "কে", "m" to "মিলিয়ন", "b" to "বিলিয়ন", "t" to "টি",
        "gb" to "গিগাবাইট", "tb" to "টেরাবাইট", "mb" to "মেগাবাইট", "kb" to "কিলোবাইট",
        "tbps" to "টেরাবিট পার সেকেন্ড", "gbps" to "গিগাবিট পার সেকেন্ড", "mbps" to "মেগাবিট পার সেকেন্ড",
        "ghz" to "গিগাহার্টজ", "mhz" to "মেগাহার্টজ", "hz" to "হার্টজ", "fps" to "এফ পি এস",
        "km" to "কিলোমিটার", "cm" to "সেন্টিমিটার", "mm" to "মিলিমিটার", "kg" to "কেজি",
        "kw" to "কিলোওয়াট", "mw" to "মেগাওয়াট", "gw" to "গিগাওয়াট", "w" to "ওয়াট", "v" to "ভোল্ট", "p" to "পি"
    )

    private val EN_UNIT_RE = Regex("^([A-Za-z]+)(?![A-Za-z])")
    private val ORD_RE = Regex("(?<![0-9০-৯A-Za-z])([0-9০-৯]{1,2}(?:ম|য়|য়|র্থ|ষ্ঠ|লা|রা|ঠা|st|nd|rd|th))(?![\\u0980-\\u09FFA-Za-z])", RegexOption.IGNORE_CASE)
    private val CURR_RE = Regex("([\u0024₹৳€£])\\s*($NUM_PAT)")
    private val TEMP_RE = Regex("($NUM_PAT)\\s*°\\s*([CcFf])?")
    private val PCT_RE = Regex("($NUM_PAT)\\s*%")
    private val RANGE_RE = Regex("(?<![0-9০-৯.])($NUM_PAT)\\s*[-–—]\\s*($NUM_PAT)(?![0-9০-৯.])")
    private val NEG_RE = Regex("(^|[\\s(])-\\s*($NUM_PAT)")
    private val LETTER_NUM_RE = Regex("(?<![A-Za-z0-9])([A-Za-z])([0-9]+)(?:'s|s)?(?![A-Za-z0-9])")
    private val GEN_NUM_RE = Regex(NUM_PAT)
    private val EN_ALNUM_RE = Regex("[A-Za-z0-9]")
    private val BN_CHAR_RE = Regex("[\\u0980-\\u09FF]")
    private val MULTI_SPACE_RE = Regex("\\s+")

    fun stripSfxTags(input: String): String {
        var text = MUSIC_NOTE_RE.replace(input, " ")
        text = SFX_BRACKET_RE.replace(text) { m ->
            val inner = m.groupValues[1].trim().lowercase(Locale.ROOT)
            if (SFX_KEYWORDS.any { inner.contains(it) }) " " else m.value
        }
        return PUNCT_ONLY_RE.replace(text, " ").trim()
    }

    fun removeInlineSfx(input: String): String {
        var text = MUSIC_NOTE_RE.replace(input, " ")
        text = SFX_BRACKET_RE.replace(text) { m ->
            val inner = m.groupValues[1].trim().lowercase(Locale.ROOT)
            if (SFX_KEYWORDS.any { inner.contains(it) }) " " else m.value
        }
        return MULTI_SPACE_RE.replace(text, " ").trim()
    }

    private fun bnDigitsToAscii(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            if (c in '০'..'৯') sb.append(('0'.code + (c.code - '০'.code)).toChar())
            else sb.append(c)
        }
        return sb.toString()
    }

    private fun intToBn(num: Long): String {
        if (num < 0L) return "মাইনাস " + intToBn(-num)
        if (num < 100L) return BN_0_99[num.toInt()]
        var n = num
        val parts = mutableListOf<String>()
        val crore = n / 10000000L
        n %= 10000000L
        if (crore > 0L) parts.add(intToBn(crore) + " কোটি")
        val lakh = n / 100000L
        n %= 100000L
        if (lakh > 0L) parts.add(BN_0_99[lakh.toInt()] + " লাখ")
        val thou = n / 1000L
        n %= 1000L
        if (thou > 0L) parts.add(BN_0_99[thou.toInt()] + " হাজার")
        val hund = n / 100L
        n %= 100L
        if (hund > 0L) parts.add(BN_0_99[hund.toInt()] + "শো")
        if (n > 0L) parts.add(BN_0_99[n.toInt()])
        return parts.joinToString(" ")
    }

    private fun numStrToBn(raw: String): String {
        val s = bnDigitsToAscii(raw).replace(",", "")
        if (s.contains(".")) {
            val parts = s.split(".", limit = 2)
            val left = parts[0].toLongOrNull()?.let { intToBn(it) } ?: "শূন্য"
            val right = parts[1].filter { it.isDigit() }.map { BN_0_99[it - '0'] }.joinToString(" ")
            return if (right.isNotEmpty()) "$left দশমিক $right" else left
        }
        if (s.isEmpty() || !s.all { it.isDigit() }) return raw
        if (s.length >= 10 && (s.startsWith("0") || s.length > 12)) {
            return s.map { BN_0_99[it - '0'] }.joinToString(" ")
        }
        val v = s.toLongOrNull() ?: return s.map { BN_0_99[it - '0'] }.joinToString(" ")
        return intToBn(v)
    }

    private fun applyWordMap(input: String, mapping: Map<String, String>): String {
        var text = input
        val keys = mapping.keys.sortedByDescending { it.length }
        for (k in keys) {
            val v = mapping[k] ?: continue
            if (k.isBlank() || v.isBlank()) continue
            val pat = if (EN_ALNUM_RE.containsMatchIn(k) && !BN_CHAR_RE.containsMatchIn(k)) {
                Regex("(?<![A-Za-z0-9])" + Regex.escape(k) + "(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
            } else {
                Regex("(?<![\\u0980-\\u09FF])" + Regex.escape(k) + "(?![\\u0980-\\u09FF])")
            }
            text = pat.replace(text) { v }
        }
        return text
    }

    fun normalize(input: String, customWords: Map<String, String>): String {
        var text = input
        if (customWords.isNotEmpty()) {
            text = applyWordMap(text, customWords)
        }
        text = applyWordMap(text, TECH_WORDS)

        text = ORD_RE.replace(text) { m ->
            val key = bnDigitsToAscii(m.groupValues[1]).lowercase(Locale.ROOT)
            BN_ORD_MAP[key] ?: m.value
        }

        text = CURR_RE.replace(text) { m ->
            val sym = m.groupValues[1]
            val num = numStrToBn(m.groupValues[2])
            val unit = BN_CURR[sym] ?: ""
            " $num $unit "
        }

        text = TEMP_RE.replace(text) { m ->
            val u = m.groupValues[2].lowercase(Locale.ROOT)
            val suf = when (u) {
                "c" -> " ডিগ্রি সেলসিয়াস"
                "f" -> " ডিগ্রি ফারেনহাইট"
                else -> " ডিগ্রি"
            }
            " " + numStrToBn(m.groupValues[1]) + suf + " "
        }

        text = PCT_RE.replace(text) { m ->
            " " + numStrToBn(m.groupValues[1]) + " শতাংশ "
        }

        text = RANGE_RE.replace(text) { m ->
            numStrToBn(m.groupValues[1]) + " থেকে " + numStrToBn(m.groupValues[2])
        }

        text = NEG_RE.replace(text) { m ->
            m.groupValues[1] + "মাইনাস " + numStrToBn(m.groupValues[2])
        }

        text = LETTER_NUM_RE.replace(text) { m ->
            val ch = m.groupValues[1].lowercase(Locale.ROOT)
            (EN_LETTER_BN[ch] ?: m.groupValues[1]) + " " + m.groupValues[2]
        }

        val out = StringBuilder()
        var last = 0
        for (m in GEN_NUM_RE.findAll(text)) {
            val start = m.range.first
            var end = m.range.last + 1
            if (start < last) continue
            out.append(text.substring(last, start))
            var word = numStrToBn(m.value)
            val prevCh = if (start > 0) text[start - 1] else ' '
            if (prevCh.isLetter() || prevCh in '\u0980'..'\u09FF') {
                word = " $word"
            }
            var after = text.substring(end)
            if (after.startsWith("+")) {
                word += " প্লাস"
                end += 1
                after = text.substring(end)
            }
            val enU = EN_UNIT_RE.find(after)
            if (enU != null && EN_UNIT_MAP.containsKey(enU.groupValues[1].lowercase(Locale.ROOT))) {
                val uWord = EN_UNIT_MAP[enU.groupValues[1].lowercase(Locale.ROOT)]!!
                word = "$word $uWord"
                end += enU.groupValues[1].length
                if (end < text.length && (text[end].isLetter() || text[end] in '\u0980'..'\u09FF')) {
                    word += " "
                }
            } else if (after.isNotEmpty()) {
                val nxt = after[0]
                if (BN_SUFFIX_RE.find(after) == null && (nxt.isLetter() || nxt in '\u0980'..'\u09FF')) {
                    word += " "
                }
            }
            out.append(word)
            last = end
        }
        out.append(text.substring(last))
        return MULTI_SPACE_RE.replace(out.toString(), " ").trim()
    }
}
