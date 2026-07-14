package com.dlin.focusaide.platform.ui

import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

internal object ExternalLinkSupport {
    data class SpineLinkTarget(
        val spineItemId: SpineItemId,
        val fragment: String?,
    )

    private const val EXTERNAL_SCHEME = "focusaide-external"
    private const val SPINE_SCHEME = "focusaide-spine"
    private val browserSchemes = setOf("http", "https", "mailto")

    fun confirmedTarget(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme in browserSchemes) return rawUrl
        if (scheme != EXTERNAL_SCHEME) return null
        val encoded = uri.rawQuery
            ?.split('&')
            ?.firstOrNull { it.substringBefore('=') == "url" }
            ?.substringAfter('=', missingDelimiterValue = "")
            ?.takeIf(String::isNotBlank)
            ?: return null
        val decoded = runCatching { URLDecoder.decode(encoded, StandardCharsets.UTF_8) }.getOrNull()
            ?: return null
        val decodedScheme = runCatching { URI(decoded).scheme?.lowercase(Locale.ROOT) }.getOrNull()
        return decoded.takeIf { decodedScheme in browserSchemes }
    }

    fun confirmAndBrowse(project: Project?, rawUrl: String) {
        val target = confirmedTarget(rawUrl) ?: return
        val answer = Messages.showYesNoDialog(
            project,
            FocusAideBundle.message("externalLink.confirm", target),
            FocusAideBundle.message("externalLink.title"),
            Messages.getQuestionIcon(),
        )
        if (answer == Messages.YES) BrowserUtil.browse(target)
    }

    fun spineTarget(rawUrl: String): SpineLinkTarget? {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        if (!uri.scheme.equals(SPINE_SCHEME, ignoreCase = true)) return null
        val id = uri.decodedQueryParameter("id")
            ?.takeIf(String::isNotBlank)
            ?: return null
        val spineItemId = runCatching { SpineItemId(id) }.getOrNull() ?: return null
        return SpineLinkTarget(spineItemId, uri.decodedQueryParameter("fragment")?.takeIf(String::isNotBlank))
    }

    private fun URI.decodedQueryParameter(name: String): String? {
        val encoded = rawQuery
            ?.split('&')
            ?.firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', missingDelimiterValue = "")
            ?: return null
        return runCatching { URLDecoder.decode(encoded, StandardCharsets.UTF_8) }.getOrNull()
    }
}
