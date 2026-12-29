package app.kiro.protocol

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileAvatarTest {
    private fun result(data: String, found: Boolean = true) = buildJsonObject {
        put("found", found)
        put("data", data)
    }

    @Test fun `only an in-band base64 raster with an exact type is considered`() {
        val valid = "data:image/png;base64,iVBORw0KGgo="
        assertNotNull(ProfileAvatar.parse(result(valid)))
        assertNull(ProfileAvatar.parse(result(valid, found = false)))
        assertNull(ProfileAvatar.parse(buildJsonObject { put("found", "true"); put("data", valid) }))
        listOf("https://example.invalid/a.png", "//example.invalid/a.png", "data:image/svg+xml;base64,AAAA",
            "data:text/plain;base64,AAAA", "data:image/png;base64,%69VBORw0KGgo=", "data:image/png;base64,", "data:image/png;base64, AA==",
            "data:image/png;base64,AAAA", "data:image/jpeg;base64,iVBORw0KGgo=").forEach {
            assertNull(it, ProfileAvatar.parse(result(it)))
        }
    }

    @Test fun `oversized raster payload is rejected`() {
        assertNull(ProfileAvatar.parse(result("data:image/png;base64,iVBORw0KGgoA" + "AAAA".repeat(666_667))))
    }
}
