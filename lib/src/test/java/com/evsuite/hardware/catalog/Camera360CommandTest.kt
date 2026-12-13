package com.evsuite.hardware.catalog

import org.junit.Assert.assertEquals
import org.junit.Test

class Camera360CommandTest {
    @Test fun `a 1_24_0 rule keeps its takeover meaning`() {
        assertEquals(Camera360Command.TAKE_OVER, Camera360Command.fromLegacy(0, true))
        assertEquals(Camera360Command.GIVE_BACK, Camera360Command.fromLegacy(0, false))
    }

    @Test fun `a chosen command ignores the flag`() {
        assertEquals(Camera360Command.REARVIEW_OFF, Camera360Command.fromLegacy(Camera360Command.REARVIEW_OFF, true))
    }

    @Test fun `the action offers every command once, none at 0`() {
        val values = ActionType.SET_360_OEM_EXCLUSIVE.spec.options.map { it.value }
        assertEquals((1..12).toList(), values)
    }
}
