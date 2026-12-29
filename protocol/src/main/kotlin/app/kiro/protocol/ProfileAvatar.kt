package app.kiro.protocol

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.actualBoolean(key: String) = (this[key] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true

/** In-band raster bytes from `profiles.get_asset`; the Android decoder must still verify the image and its bounds. */
class ProfileAvatar private constructor(val mime: String, val bytes: ByteArray) {
    companion object {
        private const val MAX_BYTES = 2_000_000 // matches Hermes' write limit
        private const val MAX_BASE64 = ((MAX_BYTES + 2) / 3) * 4
        private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        private val JPEG = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
        private val RIFF = "RIFF".encodeToByteArray()
        private val WEBP = "WEBP".encodeToByteArray()
        private val MIMES = listOf("image/png", "image/jpeg", "image/webp")
        private val HEADERS = MIMES.associateWith { "data:$it;base64," }

        fun parse(result: JsonObject): ProfileAvatar? {
            if (!result.actualBoolean("found")) return null
            val url = (result["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val (mime, header) = HEADERS.entries.firstOrNull { url.startsWith(it.value) } ?: return null
            if (url.length - header.length !in 1..MAX_BASE64) return null
            val bytes = try {
                Base64.getDecoder().decode(url.substring(header.length))
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (bytes.size > MAX_BYTES || !hasSignature(mime, bytes)) return null
            return ProfileAvatar(mime, bytes)
        }

        private fun hasSignature(mime: String, bytes: ByteArray) = when (mime) {
            "image/png" -> bytes.has(PNG)
            "image/jpeg" -> bytes.has(JPEG)
            "image/webp" -> bytes.has(RIFF) && bytes.has(WEBP, offset = 8)
            else -> false
        }

        private fun ByteArray.has(signature: ByteArray, offset: Int = 0): Boolean =
            size >= offset + signature.size && signature.indices.all { this[offset + it] == signature[it] }
    }
}
