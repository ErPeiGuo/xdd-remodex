package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.error.CodexServiceError
import com.remodex.mobile.core.model.RPCError
import com.remodex.mobile.core.transport.RelaySocketClosed
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TurnSendErrorFormattingTest {
    @Test
    fun relayCloseCodesProduceClearLocalizedMessagesWhilePreservingOriginalException() {
        val closed4004 = RelaySocketClosed(4004, "Mac temporarily unavailable")
        assertEquals("WebSocket closed (4004): Mac temporarily unavailable", closed4004.message)

        val zh4004 = formatTurnSendError(closed4004, locale = Locale.SIMPLIFIED_CHINESE)
        assertTrue(zh4004.contains("桥接服务暂时离线或正在重启"))
        assertTrue(zh4004.contains("4004"))
        assertFalse(zh4004.contains("Mac temporarily unavailable"))

        val en4004 = formatTurnSendError(closed4004, locale = Locale.US)
        assertTrue(en4004.contains("Host bridge is temporarily offline or restarting"))
        assertTrue(en4004.contains("4004"))

        val wrapped4004 = IOException("turn/start failed", closed4004)
        assertEquals(zh4004, formatTurnSendError(wrapped4004, locale = Locale.SIMPLIFIED_CHINESE))

        assertTrue(formatTurnSendError(RelaySocketClosed(4002, "Mac session not available"), locale = Locale.SIMPLIFIED_CHINESE).contains("4002"))
        assertTrue(formatTurnSendError(RelaySocketClosed(4003, "Replaced"), locale = Locale.SIMPLIFIED_CHINESE).contains("4003"))
        assertTrue(formatTurnSendError(RelaySocketClosed(4000, "Missing sessionId"), locale = Locale.SIMPLIFIED_CHINESE).contains("4000"))
        assertTrue(formatTurnSendError(RelaySocketClosed(1006, "Abnormal closure"), locale = Locale.SIMPLIFIED_CHINESE).contains("1006"))
    }

    @Test
    fun disconnectedTimeoutRpcAndUnknownErrorsStayDistinct() {
        assertTrue(formatTurnSendError(CodexServiceError.Disconnected, locale = Locale.SIMPLIFIED_CHINESE).contains("尚未连接到电脑端桥接服务"))
        assertTrue(formatTurnSendError(TimeoutException("rpc timeout"), locale = Locale.SIMPLIFIED_CHINESE).contains("请求超时"))
        assertTrue(formatTurnSendError(SocketTimeoutException("read timed out"), locale = Locale.SIMPLIFIED_CHINESE).contains("请求超时"))

        val rpc = CodexServiceError.RpcFailure(RPCError(-32000, "The requested mobile turn is no longer active"))
        assertEquals("-32000: The requested mobile turn is no longer active", formatTurnSendError(rpc, locale = Locale.SIMPLIFIED_CHINESE))

        val unknown = IllegalStateException("unexpected bridge state")
        assertEquals("unexpected bridge state", formatTurnSendError(unknown, locale = Locale.SIMPLIFIED_CHINESE))
    }
}
