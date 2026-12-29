package com.operax.browser.navigation

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil

object DownloadManagerHelper {
    private val invalidFilenameChars = Regex("[\\\\/:*?\"<>|]")

    fun sanitizeFilename(raw: String): String {
        val cleaned = raw.replace(invalidFilenameChars, "_").trim()
        return cleaned.ifBlank { "download" }
    }

    fun isHttpUrl(url: String): Boolean {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        return scheme == "http" || scheme == "https"
    }

    fun enqueueDownload(
        context: Context,
        url: String,
        mimeType: String,
        contentDisposition: String? = null,
        userAgent: String? = null
    ): Long {
        if (!isHttpUrl(url)) return -1L
        val safeMime = mimeType.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val filename = sanitizeFilename(URLUtil.guessFileName(url, contentDisposition, safeMime))
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(filename)
            setDescription("Baixando via OPeRaX")
            setMimeType(safeMime)
            runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { addRequestHeader("Cookie", it) }
            userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
        }
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return dm.enqueue(request)
    }
}
