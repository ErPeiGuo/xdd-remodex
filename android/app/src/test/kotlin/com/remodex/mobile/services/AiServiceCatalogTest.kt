package com.remodex.mobile.services

import com.remodex.mobile.core.model.CodexTrustedMacRecord
import com.remodex.mobile.core.model.JSONValue
import java.time.Instant
import kotlin.test.*

class AiServiceCatalogTest {
    private fun device(id: String) = CodexTrustedMacRecord(id, "PRIVATE_IDENTITY", Instant.EPOCH,
        relayURL="wss://private/relay", displayName="server-$id", lastResolvedSessionId="BEARER")

    @Test fun publishesExplicitSelectionAndNicknamesWithoutCredentialsOrRelayAddresses() {
        val value=aiServiceCatalogPayload(listOf(device("other"),device("current")),"current","thread") { "我的电脑" }
        val text=JSONValue.toJsonElement(value).toString()
        assertEquals("current",value.objectValue?.get("currentDeviceId")?.stringValue)
        assertEquals("thread",value.objectValue?.get("currentThreadId")?.stringValue)
        assertTrue(text.contains("我的电脑"))
        listOf("PRIVATE_IDENTITY","BEARER","wss:","lastPairedAt").forEach { assertFalse(text.contains(it)) }
    }
    @Test fun neverChoosesTheFirstDeviceWhenCurrentDeviceIsMissing() {
        assertFailsWith<IllegalArgumentException> { aiServiceCatalogPayload(listOf(device("other")),"missing",null) }
        assertFailsWith<IllegalArgumentException> { aiServiceCatalogPayload(listOf(device("current"),device("current")),"current",null) }
        val value=aiServiceCatalogPayload(listOf(device("current")),"current",null)
        assertEquals(JSONValue.Null,value.objectValue?.get("currentThreadId"))
    }
}
