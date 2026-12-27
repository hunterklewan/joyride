package inc.`fun`.joyride

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/**
 * Runs one spoken request as a vision loop over Shizuku screenshots and shell input.
 * Nothing here uses MediaProjection or an AccessibilityService; every device action goes
 * through the Shizuku UserService in [ShizukuBridge].
 */
internal class GeminiAgent(
    @Suppress("unused") private val context: Context,
    private val bridge: ShizukuBridge,
    private val apiKey: String,
    private val model: String,
    private val speak: (String) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    suspend fun runCommand(command: String): Boolean {
        val conversation = JSONArray()
        var lastSpoken = ""
        var screenshot = bridge.captureScreenBitmap()
        if (screenshot == null) {
            onStatus("จับภาพหน้าจอผ่าน Shizuku ไม่สำเร็จ")
            speak("ขอโทษค่ะ จับภาพหน้าจอไม่สำเร็จ")
            return false
        }

        conversation.put(
            GeminiClient.userContent(
                "ผู้ใช้พูดว่า: \"$command\"\nนี่คือภาพหน้าจอปัจจุบัน เริ่มทำงานให้ผู้ใช้เลย",
                screenshot,
            ),
        )

        try {
            for (step in 1..MAX_STEPS) {
                coroutineContext.ensureActive()
                onStatus("Joy กำลังคิด… (ขั้นที่ $step)")
                val action = GeminiClient.nextAction(
                    apiKey = apiKey,
                    model = model,
                    systemPrompt = SYSTEM_PROMPT,
                    conversation = conversation,
                    screenshot = screenshot,
                )
                conversation.put(GeminiClient.modelContent(action))

                val say = action.optString("say").trim()
                if (say.isNotEmpty() && say != lastSpoken) {
                    lastSpoken = say
                    onStatus(say.take(120))
                    speak(say)
                }

                val actions = extractActions(action)
                val done = action.optBoolean("done", false) ||
                    actions.any { it.optString("type").lowercase() == "done" }
                if (done) {
                    onStatus("เสร็จแล้ว")
                    return true
                }
                if (actions.isEmpty()) {
                    onStatus(if (say.isNotEmpty()) say.take(120) else "ไม่มีคำสั่งให้ทำต่อ")
                    return true
                }

                val outcomes = JSONArray()
                for (i in 0 until actions.length()) {
                    coroutineContext.ensureActive()
                    val item = actions.optJSONObject(i) ?: continue
                    val result = JSONObject().apply {
                        put("action", item.optString("type"))
                        put("ok", execute(item, screenshot.width, screenshot.height))
                    }
                    outcomes.put(result)
                    if (item.optString("type").equals("wait", ignoreCase = true)) {
                        // execute() already waited
                    } else {
                        delay(450)
                    }
                }

                delay(650)
                val nextShot = bridge.captureScreenBitmap()
                if (nextShot == null) {
                    onStatus("จับภาพหน้าจอรอบถัดไปไม่สำเร็จ")
                    return false
                }
                screenshot = nextShot
                conversation.put(
                    GeminiClient.userContent(
                        "ผลลัพธ์จากการกระทำ: $outcomes\nนี่คือภาพหน้าจอล่าสุดหลังจากการกระทำ ตรวจสอบว่าสำเร็จหรือไม่แล้วเลือกการกระทำถัดไป",
                        nextShot,
                    ),
                )
            }
            onStatus("ทำงานครบขีดจำกัดขั้นแล้ว")
            return false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onStatus("Gemini ผิดพลาด: ${e.message ?: e.javaClass.simpleName}")
            speak("ขอโทษค่ะ เกิดข้อผิดพลาดในการทำงาน")
            return false
        }
    }

    private fun extractActions(action: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val arr = action.optJSONArray("actions")
        if (arr != null) {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out += it }
        }
        if (out.isEmpty()) {
            val single = action.optJSONObject("action")
            if (single != null) out += single
            else if (action.optString("type").isNotBlank()) out += action
        }
        return out
    }

    private suspend fun execute(action: JSONObject, width: Int, height: Int): Boolean {
        val type = action.optString("type").trim().lowercase()
        return when (type) {
            "tap", "click", "longpress", "long_press" -> {
                val x = toPx(action.optDouble("x", Double.NaN), width)
                val y = toPx(action.optDouble("y", Double.NaN), height)
                if (x == null || y == null) return false
                if (type.startsWith("long")) {
                    bridge.swipe(x, y, x, y, 650)
                } else {
                    bridge.tap(x, y)
                }
            }
            "swipe", "drag", "scroll" -> {
                val x1 = toPx(action.optDouble("x1", Double.NaN), width) ?: return false
                val y1 = toPx(action.optDouble("y1", Double.NaN), height) ?: return false
                val x2 = toPx(action.optDouble("x2", Double.NaN), width) ?: return false
                val y2 = toPx(action.optDouble("y2", Double.NaN), height) ?: return false
                val duration = action.optInt("duration", 350).coerceIn(80, 3000)
                bridge.swipe(x1, y1, x2, y2, duration)
            }
            "type", "text", "input_text" -> {
                val text = action.optString("text").ifBlank { action.optString("value") }
                if (text.isBlank()) return false
                bridge.injectAsciiText(text)
            }
            "key", "press_key", "button" -> {
                val name = action.optString("key").ifBlank { action.optString("name") }.trim().lowercase()
                val code = action.optInt("keyCode", 0).takeIf { it > 0 } ?: keyCodeFor(name)
                if (code == null) false else bridge.keyEvent(code)
            }
            "open", "open_app", "launch" -> {
                val pkg = action.optString("package").ifBlank { action.optString("app") }.trim()
                pkg.isNotEmpty() && bridge.launchPackageViaAm(pkg)
            }
            "wait", "sleep" -> {
                delay(action.optInt("ms", action.optInt("duration", 1000)).coerceIn(100, 8000).toLong())
                true
            }
            "done", "finish" -> true
            else -> false
        }
    }

    private fun toPx(value: Double, size: Int): Int? {
        if (value.isNaN() || size <= 0) return null
        // The model is asked for 0..1000 screen-normalised coordinates.
        val normalised = value.coerceIn(0.0, 1000.0)
        return ((normalised / 1000.0) * size).toInt().coerceIn(0, size - 1)
    }

    private fun keyCodeFor(name: String): Int? = when (name) {
        "back" -> 4
        "home" -> 3
        "enter", "return" -> 66
        "delete", "backspace", "del" -> 67
        "recents", "recent", "overview", "app_switch" -> 187
        "space" -> 62
        "tab" -> 61
        "escape", "esc" -> 111
        "up" -> 19
        "down" -> 20
        "left" -> 21
        "right" -> 22
        "volume_up" -> 24
        "volume_down" -> 25
        "mute" -> 164
        "power" -> 26
        "search" -> 84
        "menu" -> 82
        "page_up" -> 92
        "page_down" -> 93
        else -> null
    }

    companion object {
        private const val MAX_STEPS = 14

        private val SYSTEM_PROMPT = """
            คุณคือ Joy ผู้ช่วยควบคุมมือถือ Android ให้ผู้ใช้ผ่านเสียง
            คุณเห็นภาพหน้าจอล่าสุดและสามารถสั่งงานผ่าน Shizuku shell ได้

            ตอบเป็น JSON object เท่านั้น ห้ามมีข้อความอื่นนอก JSON:
            {"say":"ประโยคสั้นๆ ที่จะพูดกับผู้ใช้","actions":[...],"done":false}

            action ที่รองรับ:
            - {"type":"tap","x":0..1000,"y":0..1000} แตะหน้าจอ (พิกัด normalized เต็มจอ ซ้ายบน=0,0)
            - {"type":"longpress","x":0..1000,"y":0..1000} กดค้าง
            - {"type":"swipe","x1":..,"y1":..,"x2":..,"y2":..,"duration":350} ปัด/เลื่อน
            - {"type":"type","text":"ข้อความ"} พิมพ์ข้อความ (รองรับเฉพาะอังกฤษ/ตัวเลข/สัญลักษณ์ ASCII เท่านั้น)
            - {"type":"key","key":"back|home|enter|delete|recents|volume_up|volume_down|space|tab|up|down|left|right"} กดปุ่ม
            - {"type":"open","package":"com.example.app"} เปิดแอป
            - {"type":"wait","ms":1000} รอ
            - {"type":"done"} งานเสร็จแล้ว

            กติกา:
            1. พูดภาษาเดียวกับผู้ใช้ กระชับ เป็นธรรมชาติ และบอกความคืบหน้าสั้นๆ
            2. ให้ actions ไม่เกิน 2 อย่างต่อรอบ แล้วรอภาพหน้าจอใหม่ก่อนตัดสินใจต่อ
            3. ดูภาพจริงก่อนระบุพิกัด อย่าเดา ถ้าปุ่มเล็กให้แตะกึ่งกลางปุ่ม
            4. งานหลายขั้นตอนให้ทำต่อเนื่องจนสำเร็จ แล้วค่อยส่ง done:true พร้อม say สรุป
            5. ถ้าเจอโฆษณา YouTube ให้มองหาปุ่ม "ข้าม" / "Skip" (มักอยู่มุมขวาบน) แตะข้ามหรือปิดโฆษณาก่อน
            6. ถ้าไม่แน่ใจหรือทำต่อไม่ได้ ให้ say อธิบายสั้นๆ และ done:true
            7. หลังพิมพ์ข้อความเสร็จให้กด enter หรือแตะปุ่มค้นหา/ส่งตามหน้าจอ
            8. อย่าสั่งเปิดแอปที่อันตรายหรือเปลี่ยนรหัสผ่าน/ซื้อของโดยไม่ได้รับอนุญาต
        """.trimIndent()
    }
}
