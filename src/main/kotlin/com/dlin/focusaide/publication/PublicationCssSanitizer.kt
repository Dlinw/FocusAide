package com.dlin.focusaide.publication

import java.util.Locale

internal object PublicationCssSanitizer {
    private const val MAX_RULES = 5_000
    private const val MAX_SELECTOR_LENGTH = 512

    fun sanitizeStylesheet(css: String): String {
        val withoutImports = CSS_IMPORT.replace(CSS_COMMENT.replace(css, ""), "")
        return RULE.findAll(withoutImports)
            .take(MAX_RULES)
            .mapNotNull { match ->
                val selector = sanitizeSelector(match.groupValues[1]) ?: return@mapNotNull null
                val declarations = sanitizeDeclarations(match.groupValues[2])
                if (declarations.isEmpty()) null else "$selector{$declarations}"
            }
            .joinToString("")
    }

    fun sanitizeDeclarations(css: String): String = css.split(';')
        .mapNotNull { rawDeclaration ->
            val property = rawDeclaration.substringBefore(':', missingDelimiterValue = "")
                .trim()
                .lowercase(Locale.ROOT)
            val value = rawDeclaration.substringAfter(':', missingDelimiterValue = "").trim()
            val validator = ALLOWED_DECLARATIONS[property] ?: return@mapNotNull null
            if (!isLexicallySafe(value) || !validator(value.lowercase(Locale.ROOT))) return@mapNotNull null
            "$property:$value"
        }
        .joinToString(";")

    private fun sanitizeSelector(raw: String): String? {
        val selectors = raw.trim()
        if (
            selectors.isEmpty() ||
            selectors.length > MAX_SELECTOR_LENGTH ||
            selectors.startsWith('@') ||
            !SAFE_SELECTOR.matches(selectors) ||
            selectors.contains(":has", ignoreCase = true)
        ) {
            return null
        }
        return selectors.split(',').joinToString(",") { rawSelector ->
            val selector = rawSelector.trim()
            val bodySelector = ROOT_SELECTOR.find(selector)
            if (bodySelector != null) {
                ".focusaide-publication" + selector.removeRange(bodySelector.range)
            } else {
                ".focusaide-publication $selector"
            }
        }
    }

    private fun isLexicallySafe(value: String): Boolean =
        value.isNotEmpty() &&
            value.length <= 160 &&
            value.none { it == '\\' || it == '{' || it == '}' || it == '@' || it.code < 0x20 } &&
            !value.contains("url", ignoreCase = true) &&
            !value.contains("expression", ignoreCase = true) &&
            !value.contains("javascript", ignoreCase = true)

    private fun keyword(vararg allowed: String): (String) -> Boolean = { it in allowed }

    private fun numeric(minimum: Double, maximum: Double, units: Set<String>): (String) -> Boolean = { value ->
        val match = NUMBER_WITH_UNIT.matchEntire(value)
        val number = match?.groupValues?.get(1)?.toDoubleOrNull()
        val unit = match?.groupValues?.get(2).orEmpty()
        number != null && number in minimum..maximum && unit in units
    }

    private val ALLOWED_DECLARATIONS: Map<String, (String) -> Boolean> = mapOf(
        "text-align" to keyword("left", "right", "center", "justify", "start", "end"),
        "line-height" to {
            it == "normal" ||
                numeric(0.5, 3.0, setOf("", "em", "rem"))(it) ||
                numeric(50.0, 300.0, setOf("%"))(it)
        },
        "text-indent" to numeric(0.0, 100.0, setOf("px", "%", "em", "rem")),
        "white-space" to keyword("normal", "pre", "pre-wrap", "pre-line", "break-spaces"),
        "word-break" to keyword("normal", "break-all", "keep-all"),
        "overflow-wrap" to keyword("normal", "break-word", "anywhere"),
        "hyphens" to keyword("none", "manual", "auto"),
        "vertical-align" to keyword("baseline", "sub", "super", "top", "text-top", "middle", "bottom", "text-bottom"),
        "list-style-type" to { SAFE_KEYWORD.matches(it) },
        "border-collapse" to keyword("collapse", "separate"),
        "border-spacing" to numeric(0.0, 100.0, setOf("px", "em", "rem")),
        "caption-side" to keyword("top", "bottom"),
        "display" to keyword("block", "inline", "inline-block", "list-item", "table", "table-row", "table-cell"),
        "text-decoration" to keyword("none", "underline", "line-through", "overline"),
        "break-before" to keyword("auto", "avoid", "page", "column"),
        "break-after" to keyword("auto", "avoid", "page", "column"),
        "break-inside" to keyword("auto", "avoid"),
    )

    private val CSS_COMMENT = Regex("/\\*.*?\\*/", setOf(RegexOption.DOT_MATCHES_ALL))
    private val CSS_IMPORT = Regex("@import\\s+[^;{}]*;", setOf(RegexOption.IGNORE_CASE))
    private val RULE = Regex("([^{}]+)\\{([^{}]*)}")
    private val SAFE_SELECTOR = Regex("[A-Za-z0-9_#.,:()\\[\\]=~|^$*+>\\-\\s\"']+")
    private val SAFE_KEYWORD = Regex("[a-z][a-z0-9-]{0,40}")
    private val NUMBER_WITH_UNIT = Regex("([0-9]+(?:\\.[0-9]+)?)(px|%|em|rem)?")
    private val ROOT_SELECTOR = Regex("^(?:html\\s+)?body(?=($|[.#:\\s>+~]))", RegexOption.IGNORE_CASE)
}
