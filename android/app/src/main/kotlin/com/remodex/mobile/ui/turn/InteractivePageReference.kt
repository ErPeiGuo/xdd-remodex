package com.remodex.mobile.ui.turn

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.net.URI

internal data class InteractivePageReference(val path: String, val title: String) {
    companion object {
        private val marker = Regex("""^\s*(?:\uE200visualize\uE202(\{.*\})\uE201|visualize\s+(\{.*\}))\s*$""")

        fun parse(line: String): InteractivePageReference? {
            val match = marker.matchEntire(line) ?: return null
            val json = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val obj = try { Json.parseToJsonElement(json) as? JsonObject }
            catch (_: SerializationException) { null } ?: return null // Incomplete live markers remain visible prose.
            val path = (obj["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (!path.startsWith('/') || path.startsWith("//") || path.any { it.code < 32 } ||
                path.split('/').any { it == ".." } || !path.endsWith(".html", true)) return null
            val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() } ?: path.substringAfterLast('/').removeSuffix(".html")
            return InteractivePageReference(path, title)
        }
    }
}

/**
 * Lightweight browser preview policy: allow normal web/CDN resources, inline scripts, styles,
 * data/blob URIs, and workspace-relative assets while still blocking Android device files and
 * loopback host endpoints.
 */
internal object InteractivePagePolicy {
    const val HOST = "remodex-preview.invalid"
    const val BASE_URL = "https://$HOST/"
    const val URL = "https://$HOST/page"

    private val completeDocumentMarker = Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""", RegexOption.IGNORE_CASE)

    fun allowedResource(raw: String): Boolean {
        val uri = try { URI(raw) } catch (_: java.net.URISyntaxException) { return false }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "data" || scheme == "blob") return true
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        if (host == HOST || isLoopbackOrUnspecifiedHost(host)) return false
        return true
    }

    fun resolveWorkspaceRelativePath(requestUrl: String, baseDocumentPath: String?): String? {
        val docPath = baseDocumentPath?.takeIf { it.startsWith("/") } ?: return null
        val uri = try { URI(requestUrl) } catch (_: java.net.URISyntaxException) { return null }
        if (!uri.scheme.equals("https", ignoreCase = true) || !uri.host.equals(HOST, ignoreCase = true)) return null
        val rawPath = uri.path?.takeIf { it.isNotEmpty() && it != "/page" } ?: return null
        val segments = rawPath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == ".." || it == "." || it.any { c -> c.code < 32 } }) return null
        val parentDir = docPath.substringBeforeLast('/', "").ifEmpty { "/" }
        val normalizedParent = if (parentDir == "/") "" else parentDir.trimEnd('/')
        return "$normalizedParent/${segments.joinToString("/")}"
    }

    fun mimeTypeForPath(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs", "cjs" -> "application/javascript"
        "json", "map" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "wasm" -> "application/wasm"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "txt", "md", "csv" -> "text/plain"
        "xml" -> "application/xml"
        else -> "application/octet-stream"
    }

    private fun isLoopbackOrUnspecifiedHost(host: String): Boolean {
        val unwrapped = host.removePrefix("[").removeSuffix("]")
        return unwrapped == "localhost" ||
            unwrapped.endsWith(".localhost") ||
            unwrapped == "::1" ||
            unwrapped == "0:0:0:0:0:0:0:1" ||
            unwrapped == "::" ||
            unwrapped == "0.0.0.0" ||
            unwrapped.startsWith("127.")
    }

    fun document(fragment: String): String {
        // Preserve complete HTML documents verbatim so author styles, scripts, and layout stay intact.
        if (completeDocumentMarker.containsMatchIn(fragment)) return fragment
        return """<!doctype html><html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>:root{color-scheme:light;--background:#fff;--foreground:#202124;--card:#fff;--card-foreground:#202124;--primary:#215ea6;--primary-foreground:#fff;--secondary:#eef1f5;--secondary-foreground:#202124;--muted:#f3f4f6;--muted-foreground:#626873;--accent:#e9f0fb;--accent-foreground:#202124;--border:#dedfe3;--input:#dedfe3;--ring:#215ea6;--radius:12px;--font-sans:system-ui,sans-serif;--font-mono:monospace;--viz-series-1:#477dbb;--viz-series-2:#bb7750;--viz-series-3:#5e997d;--viz-series-4:#947bc3;--viz-series-5:#b79a49;--viz-series-6:#b56b87}*{box-sizing:border-box}body{margin:0;padding:16px;font:15px/1.5 system-ui,sans-serif;background:var(--background);color:var(--foreground)}button,input,select,textarea{font:inherit}button{cursor:pointer}img,svg,canvas{max-width:100%}.muted{color:var(--muted-foreground)}.card{background:var(--card);border:1px solid var(--border);border-radius:var(--radius);padding:16px}</style>
            <script>window.openai={widgetState:null,setWidgetState:function(s){this.widgetState=s;}};</script>
            </head><body>""".trimIndent() + fragment + """
            </body></html>""".trimIndent()
    }
}
