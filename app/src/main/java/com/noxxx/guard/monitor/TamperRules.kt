package com.noxxx.guard.monitor

/** What TamperGuard looks at for each on-screen element. */
data class NodeFacts(
    val text: String?,
    val description: String?,
    val checkable: Boolean = false,
    val editable: Boolean = false,
)

/**
 * Decides whether a system screen can switch NoXXX off. Pure logic so it can be unit-tested.
 *
 * Just showing the app's name (a row in the Accessibility list, an app list, a battery list) is
 * fine. A screen is blocked only when it is *about* NoXXX and can disable it:
 *  1. its title names the app (NoXXX's own Accessibility page, "Stop NoXXX?" dialogs),
 *  2. a toggle is labelled with the app's name ("Use NoXXX") on a page with only a few toggles. On a
 *     list of apps with a switch each (HyperOS Autostart, Lock apps) only NoXXX's row is covered, by
 *     RowLocks, so the rest of the list stays usable,
 *  3. the name appears together with an exact action button that stops, clears or removes an app
 *     (App info, its Storage page, device-admin deactivation),
 *  4. it is the package installer asking to uninstall it (installing an update stays allowed: Android
 *     only accepts one signed with the same key),
 *  5. an editable field holds the Private DNS hostname (the Private DNS dialog).
 */
object TamperRules {
    /** Exact button labels (lowercase) that stop, clear or remove an app. */
    val DANGEROUS_ACTIONS = setOf(
        "force stop", "uninstall", "uninstall updates", "disable", "clear storage", "clear data",
        "deactivate", "deactivate this device admin app", "stop", "turn off",
    )

    val INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
    )

    /** Which rule above marked a screen as able to switch NoXXX off. Logged to explain each block. */
    enum class Reason(val description: String) {
        TITLE("Screen title names NoXXX"),
        TOGGLE("A switch is labelled with NoXXX's name"),
        DNS_FIELD("Private DNS hostname field"),
        ACTION_BUTTON("Stop / uninstall / clear button on a page about NoXXX"),
        INSTALLER("Uninstall prompt for NoXXX"),
    }

    fun isSensitive(nodes: List<NodeFacts>, windowTitle: String?, appLabel: String, dnsHost: String?, pkg: String) =
        reason(nodes, windowTitle, appLabel, dnsHost, pkg) != null

    fun reason(nodes: List<NodeFacts>, windowTitle: String?, appLabel: String, dnsHost: String?, pkg: String): Reason? {
        val scan = Scan(windowTitle, appLabel, dnsHost, pkg)
        if (!scan.sensitive) nodes.any(scan::offer)
        return scan.finish()
    }

    /** A page with at least this many toggles is a list of apps, not a page about one app. */
    const val LIST_MIN_TOGGLES = 4

    /** Words (lowercase) on an uninstall prompt, in the languages NoXXX has users in. */
    val UNINSTALL_WORDS = listOf("uninstall", "désinstaller", "desinstalar", "deinstallieren", "disinstallare", "удалить")

    /**
     * Whether a screen opened from NoXXX's own setup buttons is the one that grace allows. Matched by
     * window class, or for device admin by its text, because some phones (Samsung, Android 16) show
     * activation as a plain dialog. Deactivation ("Deactivating this admin app…") never matches.
     */
    fun graceAllows(hint: String?, adminGrace: Boolean, windowClass: String?, title: String?): Boolean {
        if (hint != null && windowClass?.contains(hint) == true) return true
        if (!adminGrace) return false
        val t = title?.lowercase() ?: return false
        return "activating this admin app" in t && "deactivating" !in t
    }

    /** Window class of AOSP's device-admin screen (activation and deactivation both use it). */
    const val ADMIN_WINDOW_HINT = "DeviceAdminAdd"

    /** Text (lowercase) only shown on the screen that *adds* a device admin. */
    val ADMIN_ACTIVATION_PHRASES = listOf(
        "activating this admin app", "activate this device admin app", "activate device admin app",
    )

    /** Text (lowercase) that only appears where an admin is switched off. */
    private const val DEACTIVATION_MARK = "deactivat"

    /**
     * Whether the screen is the device-admin *activation* screen, which only ever adds protection.
     * Judged by what is on screen, not only by the window class or event title, because those can be
     * stale or missing (Samsung, Android 16, shows activation as a plain androidx AlertDialog).
     *  - any sign of deactivation or a stop/uninstall button: never,
     *  - activation text on screen: yes,
     *  - another page that names NoXXX: no,
     *  - nothing on screen yet (tree still loading): fall back to the window class / title.
     */
    fun isAdminActivation(nodes: List<NodeFacts>, windowTitle: String?, windowClass: String?, appLabel: String): Boolean {
        val texts = nodes.flatMap { listOfNotNull(it.text, it.description) }.map { it.lowercase() }
        if (texts.any { DEACTIVATION_MARK in it || it.trim() in DANGEROUS_ACTIONS }) return false
        if (texts.any { t -> ADMIN_ACTIVATION_PHRASES.any { it in t } }) return true
        val label = appLabel.lowercase()
        if (texts.any { label in it }) return false
        return graceAllows(ADMIN_WINDOW_HINT, adminGrace = true, windowClass, windowTitle)
    }

    /** What [reasonDuringAdminGrace] decided: the rule that still blocks (if any) and whether it is the activation screen. */
    data class AdminGraceVerdict(val reason: Reason?, val activation: Boolean)

    /**
     * Judges a screen while NoXXX's own "Turn on uninstall protection" grace is active. On the
     * activation screen only the title rule is waived (its title names NoXXX); every rule that looks
     * at the screen's controls (toggles, stop/uninstall buttons, the DNS field, the installer) still
     * applies, so the grace can't be used to reach anything that switches NoXXX off.
     */
    fun reasonDuringAdminGrace(
        nodes: List<NodeFacts>, windowTitle: String?, windowClass: String?, appLabel: String, dnsHost: String?, pkg: String,
    ): AdminGraceVerdict {
        val activation = isAdminActivation(nodes, windowTitle, windowClass, appLabel)
        return AdminGraceVerdict(reason(nodes, windowTitle.takeUnless { activation }, appLabel, dnsHost, pkg), activation)
    }

    fun mentions(text: CharSequence?, appLabel: String) = text?.toString()?.contains(appLabel, ignoreCase = true) == true

    /** Takes nodes one at a time so a screen walk can stop at the first node that settles it. */
    class Scan(windowTitle: String?, appLabel: String, dnsHost: String?, private val pkg: String) {
        private val label = appLabel.lowercase()
        private val host = dnsHost?.lowercase()
        private var labelSeen = false
        private var dangerousAction = false
        private var uninstallWording = false
        private var labelToggle = false
        private var toggles = 0

        var reason: Reason? = Reason.TITLE.takeIf { windowTitle?.lowercase()?.contains(label) == true }
            private set
        val sensitive get() = reason != null

        fun offer(n: NodeFacts): Boolean {
            if (sensitive) return true
            val text = n.text?.lowercase()
            val desc = n.description?.lowercase()
            if (n.checkable) toggles++
            if (text?.contains(label) == true || desc?.contains(label) == true) {
                labelSeen = true
                if (n.checkable) labelToggle = true
            }
            if (UNINSTALL_WORDS.any { w -> text?.contains(w) == true || desc?.contains(w) == true }) uninstallWording = true
            if (reason == null && host != null && n.editable && text?.contains(host) == true) reason = Reason.DNS_FIELD
            if (text?.trim() in DANGEROUS_ACTIONS || desc?.trim() in DANGEROUS_ACTIONS) dangerousAction = true
            if (reason == null && labelSeen) {
                if (pkg in INSTALLER_PACKAGES) { if (uninstallWording) reason = Reason.INSTALLER }
                else if (dangerousAction) reason = Reason.ACTION_BUTTON
            }
            return sensitive
        }

        /**
         * The verdict once every node has been offered. The toggle rule waits for the end because it
         * needs to know how many toggles the page has.
         */
        fun finish(): Reason? {
            if (reason == null && labelToggle && toggles < LIST_MIN_TOGGLES) reason = Reason.TOGGLE
            return reason
        }
    }
}
