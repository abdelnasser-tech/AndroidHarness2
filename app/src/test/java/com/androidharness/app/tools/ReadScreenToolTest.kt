package com.androidharness.app.tools

import com.androidharness.app.core.ImageRef
import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReadScreenToolTest {
    private val ref = ImageRef("shot.jpg", "image/jpeg", caption = "Screenshot")
    private val ctx = ToolContext(FileFs(File(".")), sessionId = "s1", imageInputAllowed = false)

    @After
    fun clear() = SharedScreens.clear("s1")

    private fun put(described: String?, ocrCalls: IntArray, describeCalls: IntArray) {
        SharedScreens.put("s1", SharedScreen {
            SharedScreen.Content(
                text = "Screen text",
                saveShot = { ref },
                readShot = { ocrCalls[0]++; "ocr words" },
                describeShot = { describeCalls[0]++; described },
            )
        })
    }

    @Test
    fun `vision description replaces ocr and is asked once`() = runBlocking {
        val ocr = intArrayOf(0)
        val describe = intArrayOf(0)
        put("[Screenshot described]", ocr, describe)
        val first = ReadScreenTool().execute(JsonObject(emptyMap()), ctx)
        val second = ReadScreenTool().execute(JsonObject(emptyMap()), ctx)
        assertTrue(first.output.contains("[Screenshot described]"))
        assertFalse(first.output.contains("ocr words"))
        assertEquals(0, ocr[0])
        assertEquals(1, describe[0])
        assertTrue(second.output.contains("[Screenshot described]"))
    }

    @Test
    fun `failed description falls back to ocr`() = runBlocking {
        val ocr = intArrayOf(0)
        val describe = intArrayOf(0)
        put(null, ocr, describe)
        val result = ReadScreenTool().execute(JsonObject(emptyMap()), ctx)
        assertTrue(result.output.contains("ocr words"))
        assertEquals(1, describe[0])
        assertEquals(1, ocr[0])
    }

    @Test
    fun `seeing model gets pixels and no description call`() = runBlocking {
        val ocr = intArrayOf(0)
        val describe = intArrayOf(0)
        put("[Screenshot described]", ocr, describe)
        val result = ReadScreenTool().execute(
            JsonObject(emptyMap()), ctx.copy(imageInputAllowed = true),
        )
        assertEquals(ref, result.image)
        assertEquals(0, describe[0])
        assertEquals(0, ocr[0])
    }
}
