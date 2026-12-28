package inc.`fun`.joyride.skydive

import java.util.Locale

/**
 * Wake/sleep phrase matching for hands-free Joyride.
 *
 * Speech recognizers rarely return the exact spelling of a short English phrase,
 * especially while the active language is Thai, so the normalizer removes spaces,
 * punctuation and polite particles and accepts the common transliterations.
 */
internal object WakePhrases {
    private val trailingFillers = listOf("ครับ", "คับ", "ค่ะ", "คะ", "นะ", "หน่อย", "please", "จ้า", "จ๊ะ")
    private val leadingFillers = listOf("please", "hey", "help", "ช่วย")

    private val wakeAliases = setOf(
        "openjoy",
        "openjoyride",
        "openedjoy",
        "openingjoy",
        "openjoi",
        "openj",
        "heyjoy",
        "joyopen",
        "wakejoy",
        "startjoy",
        "activatejoy",
        "โอเพนจอย",
        "โอเพ่นจอย",
        "โอเปนจอย",
        "โอเพนจอยด์",
        "โอเพ่นจอยด์",
        "เปิดจอย",
        "เปิดจอยด์",
        "ปลุกจอย",
        "ปลุกจอยด์",
        "ตื่นจอย",
        "จอยโอเพน",
        "จอยตื่น",
    )

    private val closeAliases = setOf(
        "closejoy",
        "closejoyride",
        "closedjoy",
        "closingjoy",
        "closejoi",
        "closej",
        "sleepjoy",
        "stopjoy",
        "joyoff",
        "joyclose",
        "goodbyjoy",
        "goodbyejoy",
        "โคลสจอย",
        "โคลสจอยด์",
        "โคล๊สจอย",
        "โคลสจอยน์",
        "ปิดจอย",
        "ปิดจอยด์",
        "ปิดจอยน์",
        "หลับจอย",
        "จอยหลับ",
        "จอยปิด",
        "พอแล้วจอย",
        "ปิดการทำงาน",
    )

    private val pauseAliases = setOf(
        "pausejoy",
        "pausejoyride",
        "holdjoy",
        "holdonjoy",
        "standbyjoy",
        "พักจอย",
        "พักจอยด์",
        "พักก่อนจอย",
        "หยุดจอย",
        "หยุดฟังจอย",
        "หยุดฟัง",
        "พักการทำงาน",
    )

    fun isWake(raw: String): Boolean = matches(normalize(raw), wakeAliases)

    fun isPause(raw: String): Boolean = matches(normalize(raw), pauseAliases)

    fun isClose(raw: String): Boolean = matches(normalize(raw), closeAliases)

    private fun normalize(raw: String): String {
        var text = raw.lowercase(Locale.ROOT)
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

    private fun matches(text: String, aliases: Set<String>): Boolean {
        if (text.isEmpty()) return false
        return aliases.any { alias ->
            text == alias || (alias.length >= 7 && (text.startsWith(alias) || text.endsWith(alias)))
        }
    }
}
