package com.remodex.mobile.ui.settings

import com.remodex.mobile.services.FileTransferFailure
import org.junit.Test
import kotlin.test.*

class AuthEditorValidationTest {
    private val json = """{"auth_mode":"chatgpt","tokens":{"access_token":"private-access","refresh_token":"private-refresh","account_id":"account"}}"""
    @Test fun fileAndTextUseIdenticalValidationAndPreserveContent() {
        assertEquals(json, validateAuthEditorBytes(readAuthImport(json.byteInputStream())))
        assertEquals(json, validateAuthEditorBytes(json.toByteArray()))
    }
    @Test fun malformedOrIncompleteInputCannotPassAndDiagnosticsDoNotQuoteCredentials() {
        val failure = assertFailsWith<FileTransferFailure> { validateAuthEditorBytes((json.dropLast(1)+", private-secret").toByteArray()) }
        assertEquals("invalid_json", failure.code)
        assertEquals("auth_import_validate", failure.stage)
        assertNotNull(failure.cause)
        assertTrue(failure.cause!!.stackTrace.isNotEmpty())
        assertFalse(failure.stackTraceToString().contains("private-secret"))
        assertFalse(failure.stackTraceToString().contains("private-access"))
        for (bad in listOf("[]", "{}", json.replace("\"private-refresh\"", "null"), json.replace("chatgpt", "api_key"))) {
            assertEquals("invalid_structure", assertFailsWith<FileTransferFailure> { validateAuthEditorBytes(bad.toByteArray()) }.code)
        }
    }
    @Test fun byteLimitAndUtf8AreCheckedBeforeUpload() {
        assertEquals("invalid_size", assertFailsWith<FileTransferFailure> { validateAuthEditorBytes(ByteArray(65537)) }.code)
        assertFailsWith<java.nio.charset.CharacterCodingException> { validateAuthEditorBytes(byteArrayOf(0xC3.toByte())) }
    }
}
