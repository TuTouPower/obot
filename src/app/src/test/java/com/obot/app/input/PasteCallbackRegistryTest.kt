package com.obot.app.input

import org.junit.Assert.assertEquals
import org.junit.Test

class PasteCallbackRegistryTest {

    @Test
    fun `callbacks are keyed by request id and do not overwrite each other`() {
        PasteCallbackRegistry.fire(-1)
        assertEquals(0, PasteCallbackRegistry.pendingCount())

        val fired = mutableListOf<String>()
        val first = PasteCallbackRegistry.register { fired.add("first") }
        val second = PasteCallbackRegistry.register { fired.add("second") }
        assertEquals(2, PasteCallbackRegistry.pendingCount())

        PasteCallbackRegistry.fire(first)
        assertEquals(listOf("first"), fired)
        assertEquals(1, PasteCallbackRegistry.pendingCount())

        PasteCallbackRegistry.fire(second)
        assertEquals(listOf("first", "second"), fired)
        assertEquals(0, PasteCallbackRegistry.pendingCount())
    }

    @Test
    fun `fired callback is removed and cannot fire twice`() {
        var count = 0
        val id = PasteCallbackRegistry.register { count++ }
        PasteCallbackRegistry.fire(id)
        PasteCallbackRegistry.fire(id)
        assertEquals(1, count)
        assertEquals(0, PasteCallbackRegistry.pendingCount())
    }
}
