package com.dlin.focusaide.platform.ui

import org.jsoup.Jsoup

/** Builds a complete reader document while keeping publication CSS out of the visible body. */
internal object ReaderHtmlComposer {
    fun compose(
        contentHtml: String,
        themeCss: String,
    ): String {
        val fragment = Jsoup.parseBodyFragment(contentHtml)
        fragment.outputSettings().prettyPrint(false)
        val publicationStyles = fragment.select("style").map { it.data() }
        fragment.select("style").remove()

        return buildString(contentHtml.length + themeCss.length + 128) {
            append("<html><head>")
            append(CONTENT_SECURITY_POLICY)
            append("<style>")
            append(themeCss)
            append("</style>")
            publicationStyles.forEach { stylesheet ->
                append("<style>")
                append(stylesheet)
                append("</style>")
            }
            append("</head><body>")
            append(fragment.body().html())
            append("</body></html>")
        }
    }

    private const val CONTENT_SECURITY_POLICY =
        "<meta http-equiv=\"Content-Security-Policy\" " +
            "content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'; " +
            "base-uri 'none'; object-src 'none'; form-action 'none'\">"
}
