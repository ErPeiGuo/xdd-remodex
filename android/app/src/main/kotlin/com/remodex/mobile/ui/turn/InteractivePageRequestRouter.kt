package com.remodex.mobile.ui.turn

/**
 * Serves the downloaded HTML document and optional workspace-relative assets on a synthetic origin,
 * allowing standard web subresources while blocking local device file schemes and loopback hosts.
 */
internal class InteractivePageRequestRouter(
    document: String,
    private val baseDocumentPath: String? = null,
    private val loadRelativeAsset: ((String) -> ByteArray?)? = null,
) {
    private val documentBytes = document.toByteArray(Charsets.UTF_8)

    data class Response(val status: Int, val reason: String, val mime: String, val bytes: ByteArray)

    fun intercept(url: String, isMainFrame: Boolean, method: String): Response? {
        val cleanUrl = url.substringBefore('#')
        if (method.equals("GET", ignoreCase = true) && isMainFrame &&
            (cleanUrl == InteractivePagePolicy.URL || cleanUrl.startsWith("${InteractivePagePolicy.URL}?"))
        ) {
            return Response(200, "OK", "text/html", documentBytes)
        }
        if (isMainFrame) {
            return Response(403, "Blocked", "text/plain", byteArrayOf())
        }
        val loader = loadRelativeAsset
        if (method.equals("GET", ignoreCase = true) && loader != null) {
            val workspacePath = InteractivePagePolicy.resolveWorkspaceRelativePath(cleanUrl, baseDocumentPath)
            if (workspacePath != null) {
                val bytes = runCatching { loader.invoke(workspacePath) }.getOrNull()
                return if (bytes != null) {
                    Response(200, "OK", InteractivePagePolicy.mimeTypeForPath(workspacePath), bytes)
                } else {
                    Response(404, "Not Found", "text/plain", byteArrayOf())
                }
            }
        }
        if (InteractivePagePolicy.allowedResource(cleanUrl)) return null
        return Response(403, "Blocked", "text/plain", byteArrayOf())
    }
}
