package com.remodex.mobile.services

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.RPCError
import com.remodex.mobile.core.model.RPCMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class AntigravityInterruptTurnTest {
    @Test
    fun desktopStopWithoutTurnId_sendsThreadIdOnly_andMarksFinishedOnlyWhenConfirmed() = runBlocking {
        val sent = mutableListOf<Pair<String, JSONValue.Obj>>()
        val finished = mutableListOf<String>()

        val result =
            interruptAntigravityTurn(
                threadId = "antigravity:desktop:conv-1",
                requestedTurnId = null,
                currentRunningTurnId = { null },
                sendRequest = { method, params ->
                    sent.add(method to params)
                    RPCMessage(
                        result =
                            JSONValue.Obj(
                                mapOf(
                                    "status" to JSONValue.Str("stopped"),
                                    "confirmed" to JSONValue.Bool(true),
                                    "scope" to JSONValue.Str("desktop"),
                                ),
                            ),
                    )
                },
                onConfirmedFinished = { finished.add(it) },
            )

        assertTrue(result)
        assertEquals(1, sent.size)
        assertEquals("turn/interrupt", sent[0].first)
        assertEquals("antigravity:desktop:conv-1", sent[0].second.map["threadId"]?.stringValue)
        assertNull(sent[0].second.map["turnId"])
        assertEquals(listOf("antigravity:desktop:conv-1"), finished)
    }

    @Test
    fun acceptedWithoutConfirmation_keepsRunningIndicatorActive() = runBlocking {
        val finished = mutableListOf<String>()

        val result =
            interruptAntigravityTurn(
                threadId = "antigravity:desktop:conv-1",
                requestedTurnId = null,
                currentRunningTurnId = { null },
                sendRequest = { _, _ ->
                    RPCMessage(
                        result =
                            JSONValue.Obj(
                                mapOf(
                                    "status" to JSONValue.Str("accepted"),
                                    "confirmed" to JSONValue.Bool(false),
                                    "scope" to JSONValue.Str("desktop"),
                                ),
                            ),
                    )
                },
                onConfirmedFinished = { finished.add(it) },
            )

        assertFalse(result)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun emptyLegacyResponse_doesNotFakeCompletionForAntigravity() = runBlocking {
        val finished = mutableListOf<String>()

        val result =
            interruptAntigravityTurn(
                threadId = "antigravity:desktop:conv-1",
                requestedTurnId = null,
                currentRunningTurnId = { null },
                sendRequest = { _, _ -> RPCMessage(result = JSONValue.Obj(emptyMap())) },
                onConfirmedFinished = { finished.add(it) },
            )

        assertFalse(result)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun mobileAcpStopWithTurnId_sendsTurnId_andWaitsForTurnCompletedWhenAccepted() = runBlocking {
        val sent = mutableListOf<JSONValue.Obj>()
        val finished = mutableListOf<String>()

        val result =
            interruptAntigravityTurn(
                threadId = "antigravity:conv-2",
                requestedTurnId = "agy-turn:turn-1",
                currentRunningTurnId = { "agy-turn:turn-1" },
                sendRequest = { _, params ->
                    sent.add(params)
                    RPCMessage(
                        result =
                            JSONValue.Obj(
                                mapOf(
                                    "status" to JSONValue.Str("accepted"),
                                    "confirmed" to JSONValue.Bool(false),
                                    "scope" to JSONValue.Str("acp"),
                                    "turnId" to JSONValue.Str("agy-turn:turn-1"),
                                ),
                            ),
                    )
                },
                onConfirmedFinished = { finished.add(it) },
            )

        assertFalse(result)
        assertEquals("antigravity:conv-2", sent[0].map["threadId"]?.stringValue)
        assertEquals("agy-turn:turn-1", sent[0].map["turnId"]?.stringValue)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun lateConfirmedResponse_doesNotClearNewerTurnStartedConcurrently() = runBlocking {
        var currentTurnId: String? = null
        val finished = mutableListOf<String>()

        val result =
            interruptAntigravityTurn(
                threadId = "antigravity:desktop:conv-1",
                requestedTurnId = null,
                currentRunningTurnId = { currentTurnId },
                sendRequest = { _, _ ->
                    // Simulate a new mobile turn starting before the desktop interrupt response returns.
                    currentTurnId = "agy-turn:new-turn"
                    RPCMessage(
                        result =
                            JSONValue.Obj(
                                mapOf(
                                    "status" to JSONValue.Str("stopped"),
                                    "confirmed" to JSONValue.Bool(true),
                                ),
                            ),
                    )
                },
                onConfirmedFinished = { finished.add(it) },
            )

        assertFalse(result)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun rpcFailure_propagatesDirectlyWithoutMarkingFinished() = runBlocking {
        val finished = mutableListOf<String>()

        val err =
            assertFailsWith<CodexServiceError.RpcFailure> {
                interruptAntigravityTurn(
                    threadId = "antigravity:desktop:conv-1",
                    requestedTurnId = null,
                    currentRunningTurnId = { null },
                    sendRequest = { _, _ ->
                        throw CodexServiceError.RpcFailure(
                            RPCError(code = -32000, message = "AMBIGUOUS_DESKTOP_OWNER"),
                        )
                    },
                    onConfirmedFinished = { finished.add(it) },
                )
            }

        assertEquals("AMBIGUOUS_DESKTOP_OWNER", err.rpcError.message)
        assertTrue(finished.isEmpty())
    }
}
