package com.remodex.mobile.ui.turn

import kotlin.test.*
import org.junit.Test

class InteractivePageReferenceTest {
    private val marker = "\uE200visualize\uE202{\"path\":\"/root/.codex/visualizations/demo.html\",\"title\":\"油量交互\",\"mode\":\"wide\"}\uE201"

    @Test fun parsesNativeAndHistoricalVisualizeMarkers() {
        assertEquals(InteractivePageReference("/root/.codex/visualizations/demo.html", "油量交互"), InteractivePageReference.parse(marker))
        assertEquals("demo", InteractivePageReference.parse("visualize {\"path\":\"/tmp/demo.html\"}")?.title)
    }

    @Test fun preservesSurroundingProseAndMultiplePageOrder() {
        val segments = MarkdownFenceSegmentParser.parse("before\n$marker\nafter\nvisualize {\"path\":\"/tmp/second.html\"}")
        assertEquals(4, segments.size)
        assertEquals("before", assertIs<MarkdownFenceSegment.Text>(segments[0]).markdown)
        assertEquals("油量交互", assertIs<MarkdownFenceSegment.Interactive>(segments[1]).reference.title)
        assertEquals("after", assertIs<MarkdownFenceSegment.Text>(segments[2]).markdown)
        assertEquals("second", assertIs<MarkdownFenceSegment.Interactive>(segments[3]).reference.title)
    }

    @Test fun doesNotExecuteCodeExamplesOrPartialStreamMarkers() {
        for (text in listOf("```text\n$marker\n```", "~~~\n$marker\n~~~", "`$marker`", "visualize {\"path\":\"/tmp/unfinished")) {
            assertTrue(MarkdownFenceSegmentParser.parse(text).none { it is MarkdownFenceSegment.Interactive })
        }
    }

    @Test fun rejectsMalformedAndNonHtmlPaths() {
        for (path in listOf("https://example.com/demo.html", "//server/a.html", "/root/../secret.html", "/tmp/key.json", "relative.html")) {
            assertNull(InteractivePageReference.parse("visualize {\"path\":\"$path\"}"))
        }
        assertNull(InteractivePageReference.parse("visualize {bad}"))
        assertNull(InteractivePageReference.parse("visualize {\"path\":42}"))
    }

    @Test fun allowsStandardWebResourcesWhileBlockingDeviceFilesAndLoopback() {
        for (url in listOf(
            "file:///data/data/secrets",
            "content://secret",
            "https://127.0.0.1:10004/auth",
            "http://localhost:8080/api",
            "https://[::1]/secret",
            "https://0.0.0.0/internal",
            "https://${InteractivePagePolicy.HOST}/other",
        )) {
            assertFalse(InteractivePagePolicy.allowedResource(url), url)
        }
        for (url in listOf(
            "https://cdn.jsdelivr.net/npm/example@1/a.js",
            "https://cdn.tailwindcss.com",
            "https://example.com/assets/chart.png",
            "http://example.com/lib.js",
            "data:image/png;base64,AA==",
            "blob:https://remodex-preview.invalid/1234",
        )) {
            assertTrue(InteractivePagePolicy.allowedResource(url), url)
        }
    }

    @Test fun resolvesWorkspaceRelativeAssetsWithoutTraversal() {
        assertEquals(
            "/projects/demo/assets/app.js",
            InteractivePagePolicy.resolveWorkspaceRelativePath(
                "https://${InteractivePagePolicy.HOST}/assets/app.js?v=1",
                "/projects/demo/index.html",
            ),
        )
        assertNull(
            InteractivePagePolicy.resolveWorkspaceRelativePath(
                "https://${InteractivePagePolicy.HOST}/../secret.txt",
                "/projects/demo/index.html",
            ),
        )
        assertEquals("application/javascript", InteractivePagePolicy.mimeTypeForPath("/projects/demo/app.js"))
        assertEquals("text/css", InteractivePagePolicy.mimeTypeForPath("/projects/demo/style.css"))
    }

    @Test fun wrapperWrapsFragmentsAndPreservesCompleteHtmlVerbatim() {
        val fragment = "<button onclick=\"this.textContent='clicked'\">Click</button>"
        val wrapped = InteractivePagePolicy.document(fragment)
        assertTrue(wrapped.contains(fragment))
        assertTrue(wrapped.contains("<meta charset=\"UTF-8\">"))
        assertFalse(wrapped.contains("Content-Security-Policy"))
        assertFalse(wrapped.contains("addJavascriptInterface"))

        val fullDoc = "<!DOCTYPE html><html><head><title>Demo</title></head><body><h1>Hi</h1></body></html>"
        assertEquals(fullDoc, InteractivePagePolicy.document(fullDoc))
    }
}
