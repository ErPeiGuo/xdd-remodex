package com.remodex.mobile.data

import com.remodex.mobile.core.model.CodexImageAttachment

internal object UserChatAttachmentMatcher {
    fun compatible(
        existing: List<CodexImageAttachment>,
        incoming: List<CodexImageAttachment>,
        sameTurn: Boolean = false,
    ): Boolean {
        if (existing == incoming || existing.isEmpty() || incoming.isEmpty()) return true
        if (existing.contentKeys() == incoming.contentKeys()) return true
        if (!sameTurn || existing.size != incoming.size) return false
        return existing.zip(incoming).all { (a, b) -> isCompatibleSameTurnVariant(a, b) }
    }

    fun merge(
        existing: List<CodexImageAttachment>,
        incoming: List<CodexImageAttachment>,
    ): List<CodexImageAttachment> =
        when {
            existing.isNotEmpty() -> existing.mapIndexed { index, saved ->
                val refreshed =
                    incoming.firstOrNull { candidate ->
                        saved.normalizedKey().isNotEmpty() && saved.normalizedKey() == candidate.normalizedKey()
                    } ?: incoming.getOrNull(index)?.takeIf { existing.size == incoming.size }
                if (refreshed == null) {
                    saved
                } else {
                    saved.copy(
                        mimeType = refreshed.mimeType?.takeIf { it.isNotBlank() } ?: saved.mimeType,
                        thumbnailBase64JPEG =
                            saved.thumbnailBase64JPEG.ifBlank { refreshed.thumbnailBase64JPEG },
                        payloadDataURL = saved.payloadDataURL ?: refreshed.payloadDataURL,
                        remotePath = saved.remotePath ?: refreshed.remotePath,
                        sourceURL = saved.sourceURL ?: refreshed.sourceURL,
                    )
                }
            }
            incoming.isNotEmpty() -> incoming
            else -> emptyList()
        }

    private fun List<CodexImageAttachment>.contentKeys(): List<String> =
        map { it.normalizedKey() }

    private fun CodexImageAttachment.normalizedKey(): String {
        val raw =
            payloadDataURL?.trim()?.takeIf { it.isNotEmpty() }
                ?: remotePath?.trim()?.takeIf { it.isNotEmpty() }
                ?: sourceURL?.trim()?.takeIf { it.isNotEmpty() }
                ?: thumbnailBase64JPEG.trim()
        return if (raw.startsWith("file://", ignoreCase = true)) raw.removePrefix("file://") else raw
    }

    private fun isCompatibleSameTurnVariant(
        a: CodexImageAttachment,
        b: CodexImageAttachment,
    ): Boolean {
        val keyA = a.normalizedKey()
        val keyB = b.normalizedKey()
        if (keyA.isNotEmpty() && keyA == keyB) return true
        val inlineA = a.isInlineDataImage()
        val inlineB = b.isInlineDataImage()
        val pathA = a.isPathBased()
        val pathB = b.isPathBased()
        if ((inlineA && pathB) || (inlineB && pathA)) return true
        if (pathA && pathB && (a.isManagedAttachmentPath() || b.isManagedAttachmentPath())) return true
        return false
    }

    private fun CodexImageAttachment.isInlineDataImage(): Boolean =
        payloadDataURL?.trim()?.startsWith("data:image", ignoreCase = true) == true ||
            sourceURL?.trim()?.startsWith("data:image", ignoreCase = true) == true

    private fun CodexImageAttachment.isPathBased(): Boolean =
        !remotePath.isNullOrBlank() ||
            sourceURL?.trim()?.let { it.startsWith("/") || it.startsWith("file://", ignoreCase = true) } == true

    private fun CodexImageAttachment.isManagedAttachmentPath(): Boolean {
        val path = (remotePath ?: sourceURL).orEmpty()
        return path.contains("/remodex_uploads/") ||
            path.contains("/.user_uploaded/") ||
            path.contains("/.codex/attachments/")
    }
}
