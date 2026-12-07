package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCError
import com.remodex.mobile.core.model.RPCMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.*

class WorkspaceFileUploadServiceTest {
    private fun response(fields: Map<String, JSONValue>) = RPCMessage.success(JSONValue.Str("r"), JSONValue.Obj(fields))
    private fun begin(maxBytes: Long = MAX_FILE_UPLOAD_BYTES, chunkBytes: Long = 262144) = response(mapOf("uploadId" to JSONValue.Str("test-upload"), "chunkBytes" to JSONValue.NumLong(chunkBytes), "maxBytes" to JSONValue.NumLong(maxBytes)))

    @Test fun maximum500MiBDeclarationReachesStreamingReadWithoutAllocatingTheWholeFile() = runTest {
        assertEquals(500L * 1024 * 1024, MAX_FILE_UPLOAD_BYTES)
        val sourceFailure = IOException("source unavailable")
        val methods = mutableListOf<String>()
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, params ->
            methods.add(method)
            when (method) {
                "workspace/uploadBegin" -> {
                    assertEquals(MAX_FILE_UPLOAD_BYTES, params!!.objectValue!!["byteLength"]?.longValue)
                    assertEquals(1048576L, params.objectValue!!["maxChunkBytes"]?.longValue)
                    begin()
                }
                "workspace/uploadAbort" -> response(emptyMap())
                else -> error("Unexpected method $method")
            }
        })
        val input = object : InputStream() {
            override fun read(): Int = error("Expected bounded read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                assertTrue(buffer.size <= 262144)
                throw sourceFailure
            }
        }
        val failure = assertFailsWith<FileTransferFailure> { service.upload("large.zip", MAX_FILE_UPLOAD_BYTES, input) {} }
        assertEquals("upload_read", failure.stage)
        assertEquals("source_read_failed", failure.code)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === sourceFailure })
        assertEquals(listOf("workspace/uploadBegin", "workspace/uploadAbort"), methods)
    }

    @Test fun unknownLengthStillRespectsLowerBridgeLimitAndAborts() = runTest {
        var aborted = false
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, _ ->
            when (method) {
                "workspace/uploadBegin" -> begin(maxBytes = 2)
                "workspace/uploadAbort" -> { aborted = true; response(emptyMap()) }
                else -> error("Oversize chunk must not be sent")
            }
        })
        val failure = assertFailsWith<FileTransferFailure> {
            service.upload("unknown.bin", null, ByteArrayInputStream(byteArrayOf(1, 2, 3))) {}
        }
        assertEquals("upload_read", failure.stage)
        assertEquals("upload_too_large", failure.code)
        assertTrue(failure.message!!.contains("2 bytes"))
        assertTrue(aborted)
    }

    @Test fun binaryFileAboveOldLimitArrivesCompletelyInBoundedVerifiedChunks() = runTest {
      for (chunkBytes in listOf(262144, 524288, 1048576)) {
        val bytes = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
        var received = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val progress = mutableListOf<Long>()
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, params ->
            val p = params!!.objectValue!!
            when (method) {
                "workspace/uploadBegin" -> begin(chunkBytes = chunkBytes.toLong())
                "workspace/uploadChunk" -> {
                    assertEquals(received, p["offset"]?.longValue)
                    val data = Base64.getDecoder().decode(p["dataBase64"]!!.stringValue)
                    assertTrue(data.size in 1..chunkBytes)
                    assertContentEquals(bytes.copyOfRange(received.toInt(), received.toInt() + data.size), data)
                    assertEquals(hash(data), p["sha256"]?.stringValue)
                    received += data.size; digest.update(data)
                    response(mapOf("nextOffset" to JSONValue.NumLong(received)))
                }
                "workspace/uploadFinish" -> {
                    assertEquals(bytes.size.toLong(), received)
                    assertEquals(digest.digest().hex(), p["sha256"]?.stringValue)
                    response(p + ("path" to JSONValue.Str("/computer/upload/archive.zip")))
                }
                else -> error("Unexpected method $method")
            }
        })
        val result = service.upload("archive.zip", bytes.size.toLong(), ByteArrayInputStream(bytes)) { progress.add(it) }
        assertEquals(bytes.size.toLong(), result.byteLength)
        assertEquals(hash(bytes), result.sha256)
        val expectedProgress = generateSequence(chunkBytes.toLong()) { it + chunkBytes }
            .takeWhile { it < bytes.size }.toList() + bytes.size.toLong()
        assertEquals(expectedProgress, progress)
      }
    }

    @Test fun bridgeCannotExceedAdvertisedChunkLimit() = runTest {
        var aborted = false
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, _ ->
            when (method) {
                "workspace/uploadBegin" -> begin(chunkBytes = 1048577)
                "workspace/uploadAbort" -> { aborted = true; response(emptyMap()) }
                else -> error("No data should be sent")
            }
        })
        val failure = assertFailsWith<FileTransferFailure> {
            service.upload("a", 1, ByteArrayInputStream(byteArrayOf(1))) {}
        }
        assertEquals("upload_begin", failure.stage)
        assertEquals("invalid_response", failure.code)
        assertTrue(aborted)
    }

    @Test fun failedChunkKeepsCauseAndSuppressedCleanupFailure() = runTest {
        val primary = IOException("disk write rejected", IllegalStateException("original cause"))
        primary.addSuppressed(IOException("earlier evidence"))
        val cleanup = IOException("abort failed")
        val methods = mutableListOf<String>()
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, _ ->
            methods.add(method)
            when (method) {
                "workspace/uploadBegin" -> begin()
                "workspace/uploadAbort" -> throw cleanup
                else -> throw primary
            }
        })
        val actual = assertFailsWith<IOException> { service.upload("a", 1, ByteArrayInputStream(byteArrayOf(1))) {} }
        val chain = generateSequence<Throwable>(actual) { it.cause }.toList()
        assertTrue(chain.any { it === primary })
        assertEquals("original cause", primary.cause?.message)
        val suppressed = chain.flatMap { it.suppressed.toList() }.map { it.message }
        assertTrue("earlier evidence" in suppressed)
        assertTrue("abort failed" in suppressed)
        assertEquals(listOf("workspace/uploadBegin", "workspace/uploadChunk", "workspace/uploadAbort"), methods)
    }

    @Test fun cancellationAbortsPartialUploadAndRemainsCancellation() = runTest {
        val cancellation = CancellationException("attachment removed")
        var aborted = false
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, _ ->
            when (method) {
                "workspace/uploadBegin" -> begin()
                "workspace/uploadAbort" -> { aborted = true; response(emptyMap()) }
                else -> throw cancellation
            }
        })
        val actual = assertFailsWith<CancellationException> { service.upload("a", null, ByteArrayInputStream(byteArrayOf(1))) {} }
        assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === cancellation })
        assertTrue(aborted)
    }

    @Test fun oversizeMetadataIsRejectedBeforeStartingUpload() = runTest {
        val service = WorkspaceFileUploadService(MinimalSendRepository { _, _ -> error("No network call expected") })
        val error = assertFailsWith<FileTransferFailure> { service.upload("a", MAX_FILE_UPLOAD_BYTES + 1, ByteArrayInputStream(byteArrayOf())) {} }
        assertEquals("upload_too_large", error.code)
        assertEquals("upload_begin", error.stage)
    }

    @Test fun incorrectAcknowledgementFailsAndAborts() = runTest {
        var aborted = false
        val service = WorkspaceFileUploadService(MinimalSendRepository { method, _ ->
            when (method) {
                "workspace/uploadBegin" -> begin()
                "workspace/uploadAbort" -> { aborted = true; response(emptyMap()) }
                else -> response(mapOf("nextOffset" to JSONValue.NumLong(999)))
            }
        })
        val error = assertFailsWith<FileTransferFailure> { service.upload("a", 1, ByteArrayInputStream(byteArrayOf(1))) {} }
        assertEquals("invalid_offset", error.code); assertEquals("upload_verify", error.stage); assertTrue(aborted)
    }

    @Test fun bridgeRejectionKeepsItsOperationCodeAndCause() = runTest {
        val rejection = RPCError(-32000, "Invalid upload filename", JSONValue.Obj(mapOf(
            "errorCode" to JSONValue.Str("invalid_upload_name"),
            "diagnostic" to JSONValue.Obj(mapOf("stage" to JSONValue.Str("workspace_file_transfer"))),
        )))
        val service = WorkspaceFileUploadService(MinimalSendRepository { _, _ -> RPCMessage.failure(null, rejection) })
        val failure = assertFailsWith<FileTransferFailure> { service.upload("bad", null, ByteArrayInputStream(byteArrayOf())) {} }
        assertEquals("invalid_upload_name", failure.code)
        assertEquals("workspace/uploadBegin", failure.stage)
        assertEquals(rejection, (failure.cause as CodexServiceError.RpcFailure).rpcError)
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
