package inc.`fun`.joyride.skydive

import java.util.Locale

/**
 * Wake/sleep phrase matching for hands-free Joyride.
 *
 * Speech recognizers rarely return the exact spelling of a short English or Thai
 * phrase, especially when a Thai phrase is heard by an English recognizer (or the
 * other way around). The normalizer removes spaces, punctuation, Thai filler
 * words and polite particles, rejects negated sentences, and accepts the common
 * transliterations plus short prefix/suffix variations such as "พักจอยก่อน".
 */
internal object WakePhrases {
    private val trailingFillers = listOf(
        "นะคะ", "นะครับ", "ครับ", "คับ", "ค่ะ", "คะ", "นะ", "หน่อย",
        "please", "จ้า", "จ๊ะ", "ด้วย", "krub", "krab", "ka", "na",
    )
    private val leadingFillers = listOf(
        "please", "hey", "help", "ช่วย", "ขอ", "กรุณา", "โอเค", "okay", "ok",
    )
    private val negations = listOf(
        "ไม่ต้อง", "ไม่", "อย่า", "ห้าม", "not", "dont", "donot", "never", "stopnot",
    )

    private val wakeAliases = setOf(
        "openjoy", "openjoyride", "openedjoy", "openingjoy", "openjoi", "openj",
        "openupjoy", "heyjoy", "heyjoyride", "joyopen", "joywake", "joywakeup",
        "wakejoy", "wakeupjoy", "startjoy", "startjoyride", "activatejoy",
        "โอเพนจอย", "โอเพ่นจอย", "โอเปนจอย", "โอเพนจอยด์", "โอเพ่นจอยด์",
        "โอเพนจอยน์", "โอเปนจอยน์", "โอเพนจอยย์", "โอเพนจอยท์",
        "เปิดจอย", "เปิดจอยด์", "เปิดจอยน์", "เปิดจอยย์", "เปิดจอยท์", "เปิดจ้อย",
        "ปลุกจอย", "ปลุกจอยด์", "ปลุกจอยน์", "ตื่นจอย", "ตื่นจอยด์",
        "จอยโอเพน", "จอยตื่น", "จอยเริ่ม", "เริ่มจอย", "เปิดงานจอย",
    )

    private val closeAliases = setOf(
        "closejoy", "closejoyride", "closedjoy", "closingjoy", "closejoi", "closej",
        "shutjoy", "shutdownjoy", "turnoffjoy", "offjoy", "exitjoy", "quitjoy",
        "killjoy", "stopjoy", "stopjoyride", "sleepjoy", "goodbyejoy", "goodbyjoy", "byejoy",
        "joyoff", "joyclose", "joyexit", "joyquit",
        "โคลสจอย", "โคลสจอยด์", "โคล๊สจอย", "โคลสจอยน์", "โกลสจอย",
        "ปิดจอย", "ปิดจอยด์", "ปิดจอยน์", "ปิดจอยย์", "ปิดจอยท์", "ปิดจอยล์",
        "ปิดจ้อย", "ปิดใจ", "ปีดจอย", "ปิดจอยก่อน", "ปิดจอยเลย",
        "ปิดการทำงาน", "ปิดงาน", "ปิดทั้งหมด", "ปิดเลย", "ปิดโปรแกรม", "ปิดแอป",
        "หลับจอย", "จอยหลับ", "จอยปิด", "พอแล้วจอย", "ปิดจอยด์",
    )

    private val pauseAliases = setOf(
        "pausejoy", "pausejoyride", "pausejoi", "pausej", "pausjoy", "pawjoy",
        "parjoy", "parkjoy", "parkjoyride", "parkjoi", "puckjoy", "pukjoy",
        "pakjoy", "pockjoy", "pokjoy", "partjoy", "porjoy", "posejoy", "posjoy",
        "paus", "pouse", "pause", "holdjoy", "holdonjoy", "holdjoyride",
        "standbyjoy", "standby", "mutejoy", "takebreak", "breakjoy",
        "พักจอย", "พักจอยด์", "พักจอยน์", "พักจอยย์", "พักจอยท์", "พักจอยล์",
        "พักจ้อย", "พักใจ", "พาจอย", "พักก่อนจอย", "พักก่อน", "พักก่อนนะ",
        "พักไว้", "พักไว้ก่อน", "พักการทำงาน", "พักงาน", "พักไมค์", "ปิดไมค์",
        "หยุดจอย", "หยุดจอยด์", "หยุดฟังจอย", "หยุดฟัง", "หยุดก่อน", "หยุดไว้",
        "หยุดทำงาน", "พอก่อน", "พอแล้ว", "พัก",
    )

    // Thai speech recognizers frequently transcribe "เปิดจอย" (open joy) as "ปิดจอย"
    // (close joy) because the two vowels sound almost identical in fast, short speech.
    // These bare forms are therefore ambiguous while Joyride is already in standby:
    // treating them as close would make waking impossible for Thai speakers.
    private val ambiguousOpenClose = setOf(
        "ปิดจอย", "ปิดจอยด์", "ปิดจอยน์", "ปิดจอยย์", "ปิดจอยท์", "ปิดจอยล์",
        "ปิดจ้อย", "ปิดใจ", "ปีดจอย",
    )

    enum class Action { WAKE, PAUSE, CLOSE }

    data class Command(val action: Action, val phrase: String)

    fun isWake(raw: String): Boolean = matches(normalize(raw), wakeAliases)

    fun isPause(raw: String): Boolean = matches(normalize(raw), pauseAliases)

    fun isClose(raw: String): Boolean = matches(normalize(raw), closeAliases)

    fun isAmbiguousOpenClose(raw: String): Boolean = normalize(raw) in ambiguousOpenClose

    /**
     * Resolves the recognizer's candidate list while in standby. Wake candidates win over
     * close candidates (the recognizer can return both spellings), and bare ambiguous Thai
     * "close joy" forms are treated as the wake phrase they are most often meant to be.
     * Explicit close phrases ("ปิดจอยเลย", "ปิดการทำงาน", "close joy") still close standby,
     * and the notification Stop action is always available.
     */
    fun matchStandby(texts: List<String>): Command? {
        val pause = texts.firstOrNull { isPause(it) }
        if (pause != null) return Command(Action.PAUSE, pause)
        val wake = texts.firstOrNull { isWake(it) }
        if (wake != null) return Command(Action.WAKE, wake)
        val close = texts.firstOrNull { isClose(it) }
        if (close != null) {
            return if (isAmbiguousOpenClose(close)) Command(Action.WAKE, close)
            else Command(Action.CLOSE, close)
        }
        return null
    }

    /** Resolves candidate phrases during an active session: pause takes priority over close. */
    fun matchActive(texts: List<String>): Command? {
        val pause = texts.firstOrNull { isPause(it) }
        if (pause != null) return Command(Action.PAUSE, pause)
        val close = texts.firstOrNull { isClose(it) }
        if (close != null) return Command(Action.CLOSE, close)
        return null
    }

    private fun normalize(raw: String): String {
        var text = raw.lowercase(Locale.ROOT)
            .replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
            .replace(Regex("[\\s\\p{Punct}ๆฯ]+"), "")
        var changed = true
        while (changed && text.isNotEmpty()) {
            changed = false
            for (token in trailingFillers) {
                if (text.length > token.length && text.endsWith(token)) {
                    text = text.removeSuffix(token)
                    changed = true
                }
            }
            for (token in leadingFillers) {
                if (text.length > token.length && text.startsWith(token)) {
                    text = text.removePrefix(token)
                    changed = true
                }
            }
        }
        return text
    }

    private fun isNegated(text: String): Boolean =
        negations.any { text.startsWith(it) || (it.length >= 4 && text.contains(it)) }

    private fun matches(text: String, aliases: Set<String>): Boolean {
        if (text.isEmpty() || isNegated(text)) return false
        return aliases.any { alias ->
            if (text == alias) return@any true
            when {
                alias.length >= 5 -> {
                    // Short command phrases are often wrapped in a few extra words by ASR.
                    val extra = text.length - alias.length
                    extra <= 10 && (text.startsWith(alias) || text.endsWith(alias) || text.contains(alias))
                }
                alias.length >= 3 -> {
                    // Exact for short aliases like "พัก"/"pause"; a tiny suffix is allowed.
                    text.length <= alias.length + 2 && (text.startsWith(alias) || text.endsWith(alias))
                }
                else -> false
            }
        }
    }
}
