package app.kiro.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelLinesTest {
    @Test fun `Claude keeps the latest of all four families independently`() {
        val ids = listOf(
            "claude-sonnet-5-5[1m]", "claude-haiku-5-5[1m]", "claude-opus-5-5[1m]", "claude-fable-5-2[1m]",
            "claude-sonnet-5-6[1m]", "claude-opus-5-6[1m]", "claude-haiku-4-5-20251001",
        )
        val newest = ModelLines.newest(ids)
        assertEquals(listOf(ids[1], ids[3], ids[4], ids[5]), newest)
        assertEquals(ids[4], ModelLines.successor(ids[0], newest))
    }

    @Test fun `versions are numeric and distinct model lines are not merged`() {
        val ids = listOf("openai/gpt-6.2-sol", "openai/gpt-6.10-sol", "openai/gpt-6.2-sol-pro", "openai/gpt-6.3-astra", "other/gpt-6.2-sol")
        assertEquals(ids.drop(1), ModelLines.newest(ids))
    }

    @Test fun `size variants stay and opaque identifiers never disappear`() {
        val ids = listOf("gpt-oss:20b", "gpt-oss:120b", "acme/river", "acme/river-preview", "z".repeat(400) + "1", "z".repeat(400) + "2")
        assertEquals(ids, ModelLines.newest(ids))
        assertNull(ModelLines.successor("acme/river-10", ids))
        assertEquals(listOf("gemma4:12b", "gemma4:31b"), ModelLines.newest(listOf("gemma3:12b", "gemma4:12b", "gemma4:31b")))
    }

    @Test fun `plain ids beat speed variants and newer dated snapshots beat older ones`() {
        val ids = listOf("deepseek-v4-1-flash-1017", "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214:free")
        assertEquals(listOf(ids[1]), ModelLines.newest(ids))
        assertEquals(listOf("grok-4.3"), ModelLines.newest(listOf("grok-4.20", "grok-4.3")))
    }
}
