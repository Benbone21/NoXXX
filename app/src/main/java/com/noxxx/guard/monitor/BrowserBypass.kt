package com.noxxx.guard.monitor

/**
 * Browser settings that route around the family filter. Firefox's "DNS over HTTPS" page can send
 * lookups to its own resolver instead of Android's Private DNS, so that page is closed while
 * settings are locked. Matched by its text because Firefox gives the page no stable id.
 */
object BrowserBypass {
    val FIREFOX_PACKAGES = setOf(
        "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix", "org.mozilla.focus",
    )

    /** Shown in Firefox's settings list too, so the page itself needs the option names as well. */
    const val DOH_TITLE = "DNS over HTTPS"
    val DOH_OPTIONS = listOf("Increased Protection", "Max Protection")

    /**
     * The settings row that opens the DNS over HTTPS page, in any language: "DNS" and "HTTPS" are
     * left untranslated ("DNS via HTTPS", "DNS über HTTPS"). Covered so the page can't be opened.
     */
    fun isDohRow(text: String) = "DNS" in text && "HTTPS" in text

    /** True for the page where DNS over HTTPS is chosen, not the settings row that leads to it. */
    fun isDohPage(texts: List<String>): Boolean {
        val lower = texts.map { it.lowercase() }
        return lower.any { DOH_TITLE.lowercase() in it } && DOH_OPTIONS.all { o -> lower.any { o.lowercase() in it } }
    }
}
