package com.remodex.mobile.ui.turn

import kotlin.test.*
import org.junit.Test

class InteractivePageRequestRouterTest {
    private val html = InteractivePagePolicy.document("<button>油量 20%</button><script>window.ready=true</script>")
    private val router = InteractivePageRequestRouter(html)

    @Test fun mainDocumentIsServedLocallyAsUtf8HtmlInsteadOf403() {
        val response = assertNotNull(router.intercept(InteractivePagePolicy.URL, true, "GET"))
        assertEquals(200, response.status)
        assertEquals("text/html", response.mime)
        assertEquals(html, response.bytes.toString(Charsets.UTF_8))
        assertTrue(response.bytes.toString(Charsets.UTF_8).contains("<button>油量 20%</button>"))
    }

    @Test fun reloadingGetsCompleteDocumentAndNewPreviewDoesNotReuseOldContent() {
        val first = assertNotNull(router.intercept(InteractivePagePolicy.URL, true, "GET"))
        val reload = assertNotNull(router.intercept(InteractivePagePolicy.URL, true, "GET"))
        assertContentEquals(first.bytes, reload.bytes)
        val other = InteractivePageRequestRouter("new document").intercept(InteractivePagePolicy.URL, true, "GET")
        assertEquals("new document", assertNotNull(other).bytes.toString(Charsets.UTF_8))
    }

    @Test fun onlyKnownMainDocumentIsServedWithoutBroadeningNavigation() {
        assertEquals(200, assertNotNull(router.intercept(InteractivePagePolicy.URL + "?tab=1#top", true, "GET")).status)
        for (url in listOf("data:text/html;charset=utf-8;base64,", "https://unpkg.com/lib.js", "file:///data/private.html",
            InteractivePagePolicy.URL + "/other")) {
            assertEquals(403, assertNotNull(router.intercept(url, true, "GET")).status, url)
        }
        assertEquals(403, assertNotNull(router.intercept(InteractivePagePolicy.URL, true, "POST")).status)
        assertEquals(403, assertNotNull(router.intercept(InteractivePagePolicy.URL, false, "GET")).status)
    }

    @Test fun allowsWebSubresourcesAndWorkspaceRelativeAssetsWhileBlockingLoopback() {
        assertNull(router.intercept("data:image/png;base64,AA==", false, "GET"))
        assertNull(router.intercept("https://unpkg.com/lucide@1.17.0/dist/umd/lucide.js", false, "GET"))
        assertNull(router.intercept("https://cdn.tailwindcss.com", false, "GET"))
        assertNull(router.intercept("https://api.example.com/data", false, "POST"))
        assertEquals(403, assertNotNull(router.intercept("https://127.0.0.1:10004/auth", false, "GET")).status)
        assertEquals(403, assertNotNull(router.intercept("file:///data/private.js", false, "GET")).status)

        val assetRouter = InteractivePageRequestRouter(
            document = html,
            baseDocumentPath = "/projects/demo/index.html",
            loadRelativeAsset = { path -> if (path == "/projects/demo/style.css") "body{color:red}".toByteArray() else null },
        )
        val css = assertNotNull(assetRouter.intercept("https://${InteractivePagePolicy.HOST}/style.css", false, "GET"))
        assertEquals(200, css.status)
        assertEquals("text/css", css.mime)
        assertEquals("body{color:red}", css.bytes.toString(Charsets.UTF_8))
        assertEquals(404, assertNotNull(assetRouter.intercept("https://${InteractivePagePolicy.HOST}/missing.js", false, "GET")).status)
    }
}
