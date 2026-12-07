package com.remodex.mobile.ui.settings

import com.remodex.mobile.services.FileTransferFailure
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.nio.ByteBuffer

internal fun validateAuthEditorBytes(bytes: ByteArray): String {
    if (bytes.isEmpty() || bytes.size > 65536) throw FileTransferFailure("auth_import_read", "invalid_size", "Authorization must be between 1 byte and 64 KiB")
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    val value = try { Json.parseToJsonElement(text) } catch (error: SerializationException) {
        // Serialization errors can quote the credential. Preserve type/location/stack,
        // but never carry the input excerpt into the page's diagnostic or Android log.
        val offset = Regex("offset (\\d+)").find(error.message.orEmpty())?.groupValues?.get(1)
        val clean = SerializationException("${error.javaClass.simpleName}: invalid JSON${offset?.let { " at offset $it" }.orEmpty()}; credential excerpt omitted")
        clean.stackTrace = error.stackTrace
        throw FileTransferFailure("auth_import_validate", "invalid_json", "Authorization is not valid JSON", clean)
    }
    val fields = value as? JsonObject
    val tokens = fields?.get("tokens") as? JsonObject
    fun string(value: JsonElement?) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (string(fields?.get("auth_mode")) != "chatgpt" ||
        listOf("access_token", "refresh_token", "account_id").any { string(tokens?.get(it)).isNullOrBlank() }) {
        throw FileTransferFailure("auth_import_validate", "invalid_structure", "Expected ChatGPT authorization with access_token, refresh_token and account_id")
    }
    return text
}
