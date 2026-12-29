package inc.`fun`.joyride.skydive

import org.junit.Assert.*
import org.junit.Test

class WakePhrasesTest {
    @Test fun thaiOpenAndCloseAreDistinct() {
        assertTrue(WakePhrases.isWake("เปิดจอย"))
        assertFalse(WakePhrases.isClose("เปิดจอย"))
        assertEquals(WakePhrases.Action.WAKE, WakePhrases.matchStandby(listOf("เปิดจอย"))?.action)

        assertTrue(WakePhrases.isClose("ปิดจอย"))
        assertFalse(WakePhrases.isWake("ปิดจอย"))
        assertTrue(WakePhrases.isAmbiguousOpenClose("ปิดจอย"))
    }

    @Test fun bareAmbiguousThaiCloseIsTreatedAsWakeInStandby() {
        // Thai ASR often returns "ปิดจอย" when the user said "เปิดจอย".
        assertEquals(WakePhrases.Action.WAKE, WakePhrases.matchStandby(listOf("ปิดจอย"))?.action)
        assertEquals(WakePhrases.Action.WAKE, WakePhrases.matchStandby(listOf("ปิดจอยนะ"))?.action)
        assertEquals(WakePhrases.Action.WAKE, WakePhrases.matchStandby(listOf("ปีดจอย"))?.action)
    }

    @Test fun explicitCloseStillClosesStandby() {
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchStandby(listOf("close joy"))?.action)
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchStandby(listOf("ปิดจอยเลย"))?.action)
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchStandby(listOf("ปิดการทำงาน"))?.action)
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchStandby(listOf("หลับจอย"))?.action)
    }

    @Test fun wakeWinsWhenRecognizerReturnsBothSpellings() {
        val result = WakePhrases.matchStandby(listOf("ปิดจอย", "เปิดจอย"))
        assertEquals(WakePhrases.Action.WAKE, result?.action)
        assertEquals("เปิดจอย", result?.phrase)
    }

    @Test fun pauseStillTakesPriorityOverClose() {
        assertEquals(WakePhrases.Action.PAUSE, WakePhrases.matchStandby(listOf("ปิดจอย", "พักจอย"))?.action)
        assertEquals(WakePhrases.Action.PAUSE, WakePhrases.matchActive(listOf("ปิดจอย", "พักจอย"))?.action)
    }

    @Test fun activeSessionClosesOnBareThaiClose() {
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchActive(listOf("ปิดจอย"))?.action)
        assertEquals(WakePhrases.Action.CLOSE, WakePhrases.matchActive(listOf("close joy"))?.action)
        assertNull(WakePhrases.matchActive(listOf("เปิดจอย")))
    }

    @Test fun negationDoesNotTrigger() {
        assertNull(WakePhrases.matchStandby(listOf("ไม่ต้องเปิดจอย")))
        assertNull(WakePhrases.matchStandby(listOf("ไม่ต้องปิดจอย")))
        assertNull(WakePhrases.matchActive(listOf("อย่าปิดจอย")))
    }
}
