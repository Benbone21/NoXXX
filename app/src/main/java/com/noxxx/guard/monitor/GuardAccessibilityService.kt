package com.noxxx.guard.monitor

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.noxxx.guard.BuildConfig
import com.noxxx.guard.NoXXXApp
import com.noxxx.guard.R
import com.noxxx.guard.data.BlockKind
import com.noxxx.guard.data.DetectionArchive
import com.noxxx.guard.data.DiagEntry
import com.noxxx.guard.policy.Policy
import com.noxxx.guard.policy.Sensitivity
import com.noxxx.guard.vision.Scores
import com.noxxx.guard.vision.ScanResult
import com.noxxx.guard.vision.ScreenScanner
import com.noxxx.guard.web.KeywordMatcher
import com.noxxx.guard.web.PrivateDns
import com.noxxx.guard.web.UrlChecker
import com.noxxx.guard.web.Verdict

/**
 * The always-on guard. Watches which app is in front and what browsers show in their address bar,
 * periodically classifies the screen on-device, and protects NoXXX's own settings.
 */
class GuardAccessibilityService : AccessibilityService() {
    private val app get() = NoXXXApp.instance
    private val policy: Policy get() = app.store.policy

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var overlay: BlockOverlay
    private lateinit var shield: TamperShield
    private lateinit var rowLocks: RowLocks
    private lateinit var browsers: BrowserRegistry
    private lateinit var power: PowerManager
    private var scanner: ScreenScanner? = null

    private var foreground: String? = null
    /** Class name of the last window that came to the front, used to scope setup grace. */
    private var lastWindowClass: String? = null
    /** Latest screen/pane title announced by each package (e.g. "Accessibility", "NoXXX"). */
    private val titleByPackage = HashMap<String, String>()
    /**
     * Latest window class announced by each package. Grace is judged per package, so a keyboard or
     * system UI window popping up can't replace the class of the Settings screen underneath.
     */
    private val classByPackage = HashMap<String, String>()
    /** Windows that pop over the real foreground app (keyboard, system UI). */
    private var transient: Set<String> = emptySet()
    /** Apps never screen-scanned (launcher, keyboard, system UI, NoXXX). */
    private var scanExempt: Set<String> = emptySet()
    /** Essential apps that can never be app-blocked (phone, texts, settings, launcher, keyboard…). */
    private var essential: Set<String> = emptySet()

    private var flaggedFrames = 0
    private var blankFrames = 0
    private var lastWindowCheck = 0L
    private var windowCheckPosted = false
    private var watchdogTicks = 0
    private val appLabel by lazy { getString(R.string.app_name) }

    private var tamperCheckPosted = false
    private var shieldSince = 0L
    /** Raised by a tap on NoXXX's name: hold the shield until the screen that tap opens can be judged. */
    private var awaitingNextScreen = false
    /** One clear check has passed; lower the shield if the next one passes too. */
    private var clearPending = false
    private var shieldBacks = 0
    private var shieldReset = false
    private var shieldLogged = false
    /** Identity (rule, window, title) of the last block written to the diagnostics log. */
    private var lastLoggedBlock: String? = null
    private var lastShieldActionAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        TamperNotifier.dismiss(this)
        overlay = BlockOverlay(this)
        shield = TamperShield(this)
        rowLocks = RowLocks(this)
        browsers = BrowserRegistry(this)
        power = getSystemService(PowerManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) scanner = ScreenScanner(this)
        refreshPackageSets()
        app.startClock()
        scheduleScan(0)
        handler.post(watchdog)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) foreground = pkg
            if (rowLocks.isShowing) refreshRowLocks()
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastWindowClass = event.className?.toString()
            lastWindowClass?.let { classByPackage[pkg] = it } ?: classByPackage.remove(pkg)
            // Always replace, so a stale "NoXXX" title can't outlive the screen it came from.
            val title = event.text?.joinToString(" ")?.takeIf { it.isNotBlank() }
            if (title != null) titleByPackage[pkg] = title else titleByPackage.remove(pkg)
            if (pkg !in transient && pkg != foreground) {
                foreground = pkg
                flaggedFrames = 0
                blankFrames = 0
            }
            onForegroundApp(pkg)
            scanSoon(SCAN_AFTER_CHANGE_MS)
        } else if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg == foreground) {
            scanSoon(SCAN_AFTER_CHANGE_MS)
        }
        if (pkg in TamperGuard.GUARDED_PACKAGES) runCatching { onGuardedEvent(event, pkg) }
        if (pkg in TamperGuard.GUARDED_PACKAGES || pkg in BrowserBypass.FIREFOX_PACKAGES || rowLocks.isShowing) refreshRowLocks()
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && !isIgnored(pkg)) runCatching { checkSearchField(event, pkg) }
        scheduleWindowCheck()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        if (::overlay.isInitialized) overlay.dismiss()
        if (::shield.isInitialized) shield.hide()
        if (::rowLocks.isInitialized) rowLocks.clear()
        // Switched off while locked: put it straight back if this phone lets NoXXX repair itself.
        runCatching { if (tamperLocked()) GuardRepair.reEnable(this) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) scanner?.close()
        super.onDestroy()
    }

    // --- App-level rules (no window content needed) ---

    private fun onForegroundApp(pkg: String) {
        if (overlay.isShowing || pkg in transient) return
        val state = app.store.state.value
        val p = state.policy
        if (pkg in p.blockedApps && pkg !in essential && pkg !in p.neverBlockApps) {
            return block(BlockKind.APP, label(pkg), pkg, "On your blocked apps list")
        }
        if (browsers.isBrowser(pkg)) {
            if (p.blockUnsupportedBrowsers && !browsers.isSupported(pkg)) {
                return block(BlockKind.BROWSER, label(pkg), pkg, "A browser NoXXX can't check (\"Block unsupported browsers\" is on)")
            }
            if (state.committed && p.requirePrivateDns && !privateDnsOk(p)) {
                // Re-check shortly: Private DNS briefly reads as inactive while switching networks.
                handler.postDelayed({
                    if (foreground == pkg && !overlay.isShowing && !privateDnsOk(policy)) {
                        val dns = PrivateDns.status(this)
                        block(BlockKind.DNS_OFF, label(pkg), pkg, "Private DNS wasn't filtering when the browser opened",
                            mapOf("dnsOnline" to "${dns.online}", "dnsActive" to "${dns.active}", "dnsHost" to "${dns.host}",
                                "expectedHost" to policy.privateDnsHost))
                    }
                }, DNS_RECHECK_MS)
            }
        }
    }

    private fun privateDnsOk(p: Policy): Boolean {
        if (PrivateDns.isCompliant(this)) return true
        // With the optional adb grant, repair it silently and re-check.
        return PrivateDns.enforce(this, p.privateDnsHost) && PrivateDns.isCompliant(this)
    }

    // --- Window content rules (throttled) ---

    private fun scheduleWindowCheck() {
        if (windowCheckPosted) return
        windowCheckPosted = true
        val wait = (lastWindowCheck + WINDOW_CHECK_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        handler.postDelayed({
            windowCheckPosted = false
            lastWindowCheck = SystemClock.uptimeMillis()
            runCatching { checkActiveWindow() }
        }, wait)
    }

    private fun checkActiveWindow() {
        if (overlay.isShowing || shield.isShowing) return
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg in TamperGuard.GUARDED_PACKAGES) {
            if (isLockedScreen(root, pkg)) onLockedScreen(pkg)
            return
        }
        if (isIgnored(pkg)) return
        val p = policy

        if (pkg in BrowserBypass.FIREFOX_PACKAGES && p.requirePrivateDns && !app.store.state.value.settingsEditable && isDohPage(root)) {
            return block(BlockKind.SETTINGS, label(pkg), pkg,
                "Firefox's DNS over HTTPS setting can bypass the family filter", mapOf("rule" to "FIREFOX_DOH"))
        }

        if (p.urlFilter && browsers.isSupported(pkg)) {
            val keywords = app.keywords.matcherFor(p)
            var barsSeen = 0
            for (id in browsers.addressBarIds(pkg)) {
                for (node in root.findAccessibilityNodeInfosByViewId(id)) {
                    barsSeen++
                    val text = node.text?.toString() ?: continue
                    when (val v = UrlChecker.check(text, p, app.blocklist, keywords)) {
                        is Verdict.Domain -> return block(BlockKind.WEBSITE, v.host, pkg,
                            (if (v.custom) "On your blocked sites" else "On the built-in adult-site list") + " (matched ${v.matched})",
                            mapOf("host" to v.host, "matched" to v.matched, "list" to if (v.custom) "custom" else "built-in"))
                        is Verdict.Keyword -> {
                            if (node.isEditable) clearText(node)
                            return block(BlockKind.SEARCH, label(pkg), pkg, "Blocked word in the address bar (${wordSource(v.term, p)})",
                                mapOf("term" to v.term, "list" to wordSource(v.term, p), "field" to id, "text" to text.take(200)))
                        }
                        null -> Unit
                    }
                }
            }
            val semantic = browsers.semanticAddressBarIds(pkg)
            if (barsSeen == 0 && semantic.isNotEmpty()) {
                for (node in findBySemanticId(root, semantic)) {
                    barsSeen++
                    val raw = node.text?.toString()?.takeIf { it.isNotBlank() } ?: node.contentDescription?.toString() ?: continue
                    // The bar can hold a search term (check it whole) or an address followed by words.
                    val text = BrowserRegistry.urlFromSemanticText(raw) ?: continue
                    val verdict = UrlChecker.check(raw, p, app.blocklist, keywords) ?: UrlChecker.check(text, p, app.blocklist, keywords)
                    when (val v = verdict) {
                        is Verdict.Domain -> return block(BlockKind.WEBSITE, v.host, pkg,
                            (if (v.custom) "On your blocked sites" else "On the built-in adult-site list") + " (matched ${v.matched})",
                            mapOf("host" to v.host, "matched" to v.matched, "list" to if (v.custom) "custom" else "built-in", "field" to "compose"))
                        is Verdict.Keyword -> return block(BlockKind.SEARCH, label(pkg), pkg, "Blocked word in the address bar (${wordSource(v.term, p)})",
                            mapOf("term" to v.term, "list" to wordSource(v.term, p), "field" to "compose", "text" to text.take(200)))
                        null -> Unit
                    }
                }
            }
            if (barsSeen == 0) noteMissingAddressBar(pkg, root)
        }
    }

    /** Nodes whose bare resource name (a Compose test tag) is in [ids], breadth first. */
    private fun findBySemanticId(root: AccessibilityNodeInfo, ids: Set<String>): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < SEMANTIC_SEARCH_NODES) {
            val n = queue.removeFirst()
            if (n.viewIdResourceName in ids) out += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return out
    }

    private fun isDohPage(root: AccessibilityNodeInfo): Boolean {
        fun texts(q: String) = root.findAccessibilityNodeInfosByText(q).mapNotNull { it.text?.toString() ?: it.contentDescription?.toString() }
        return BrowserBypass.isDohPage(texts(BrowserBypass.DOH_TITLE) + BrowserBypass.DOH_OPTIONS.flatMap(::texts))
    }

    private val missingBarNoted = HashMap<String, Long>()

    /**
     * A supported browser is in front but none of its known address-bar ids are on screen, so sites
     * can't be checked. Normal on some screens (settings, tab switcher); logged at most once an hour
     * per browser, with its version, so a browser update that renames the bar shows up in diagnostics.
     */
    private fun noteMissingAddressBar(pkg: String, root: AccessibilityNodeInfo) {
        val now = SystemClock.uptimeMillis()
        if (now - (missingBarNoted[pkg] ?: -MISSING_BAR_SPACING_MS) < MISSING_BAR_SPACING_MS) return
        missingBarNoted[pkg] = now
        val version = runCatching { packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull().orEmpty()
        val editableIds = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 400 && editableIds.size < 8) {
            val n = queue.removeFirst()
            if (n.isEditable || n.viewIdResourceName?.contains("ADDRESS", ignoreCase = true) == true) n.viewIdResourceName?.let(editableIds::add)
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        app.diagnostics.write(DiagEntry(System.currentTimeMillis(), "URL_BAR_MISSING", BlockKind.WEBSITE.name, pkg, label(pkg),
            "No known address bar on screen", mapOf("version" to version, "window" to classByPackage[pkg].orEmpty(),
                "editableIds" to editableIds.joinToString())))
    }

    // --- Search boxes in any app ---

    /** Checks text typed into search-like fields (not messages or passwords) against the word list. */
    private fun checkSearchField(event: AccessibilityEvent, pkg: String) {
        val p = policy
        if (!p.checkSearchBoxes || event.isPassword || overlay.isShowing || pkg in transient) return
        val node = event.source ?: return
        if (!node.isEditable || node.isPassword || node.isShowingHintText) return
        if (!looksLikeSearch(node)) return
        val text = node.text?.toString() ?: return
        val term = app.keywords.matcherFor(p).firstMatch(text) ?: return
        clearText(node)
        block(BlockKind.SEARCH, label(pkg), pkg, "Blocked word in a search box (${wordSource(term, p)})",
            mapOf("term" to term, "list" to wordSource(term, p), "field" to node.viewIdResourceName.orEmpty(),
                "hint" to node.hintText?.toString().orEmpty(), "text" to text.take(200)))
    }

    /**
     * True for search boxes and address bars only. Anything that looks like a place to write to people
     * (messages, replies, comments, captions, posts, notes) is skipped even if it also mentions search,
     * so normal conversation is never checked.
     */
    private fun looksLikeSearch(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName?.lowercase().orEmpty()
        val hint = node.hintText?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val cls = node.className?.toString().orEmpty()
        if (CONVERSATION_HINTS.any { it in id || it in hint || it in desc }) return false
        return SEARCH_ID_HINTS.any { it in id } || "search" in hint || "search" in desc || "SearchView" in cls
    }

    private fun clearText(node: AccessibilityNodeInfo) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // --- Screen scanning ---

    private val scanLoop = object : Runnable {
        override fun run() {
            lastScanAt = SystemClock.uptimeMillis()
            runCatching { maybeScan() }
            scheduleScan(SCAN_INTERVAL_MS)
        }
    }

    private var lastScanAt = 0L
    private var nextScanAt = 0L

    private fun scheduleScan(delayMs: Long) {
        handler.removeCallbacks(scanLoop)
        nextScanAt = SystemClock.uptimeMillis() + delayMs
        handler.postDelayed(scanLoop, delayMs)
    }

    /**
     * Brings the next scan forward: after the screen changes (a new page, the end of a scroll) or to
     * confirm a first hit, instead of waiting out the regular interval. Never pushes a scan later,
     * and keeps scans at least [MIN_SCAN_GAP_MS] apart so steady scrolling can't run them back to back.
     */
    private fun scanSoon(delayMs: Long) {
        val now = SystemClock.uptimeMillis()
        val at = maxOf(now + delayMs, lastScanAt + MIN_SCAN_GAP_MS)
        if (at < nextScanAt) scheduleScan(at - now)
    }

    private fun maybeScan() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val sc = scanner ?: return
        val pkg = foreground ?: return
        if (overlay.isShowing || !power.isInteractive || pkg in scanExempt || isIgnored(pkg)) return
        val p = policy
        val wantImage = p.imageScan && pkg !in p.imageScanExemptApps &&
            (p.scanMessagingApps || !CommApps.isCommApp(pkg))
        // A hidden (FLAG_SECURE) screen only means a private tab in a browser. Other apps hide their
        // screens for ordinary reasons (chats, banking, calls), which used to cause random blocks.
        val wantPrivate = p.blockPrivateBrowsing && browsers.isBrowser(pkg) &&
            !SecureScreenExemptions.isExempt(pkg, isSystemApp(pkg), browsers.isBrowser(pkg), p.secureScreenAllowedApps)
        if (!wantImage && !wantPrivate) return
        val sensitivity = p.sensitivity
        sc.scan(sensitivity) { result ->
            handler.post { onScanResult(pkg, result, wantImage, wantPrivate, sensitivity) }
        }
    }

    private fun onScanResult(pkg: String, r: ScanResult, wantImage: Boolean, wantPrivate: Boolean, s: Sensitivity) {
        if (pkg != foreground || overlay.isShowing) return
        if (r.blank) {
            blankFrames++
            flaggedFrames = 0
        } else {
            blankFrames = 0
            flaggedFrames = if (r.flagged) flaggedFrames + 1 else 0
        }
        // Consecutive flagged scans before blocking, so one odd frame while scrolling can't. The
        // confirming scans follow a first hit straight away instead of a whole interval later.
        val needed = if (s == Sensitivity.RELAXED) 3 else 2
        // Android 14+ says outright that a window is secure; older phones guess from a black screen.
        val blanksNeeded = if (r.secureExact) 2 else 3
        val confirming = (wantImage && r.flagged && flaggedFrames < needed) || (wantPrivate && r.blank && blankFrames < blanksNeeded)
        if (confirming) scanSoon(SCAN_CONFIRM_MS)
        val top = r.top
        val imageData = top?.toLog().orEmpty() + mapOf(
            "sensitivity" to s.name, "rule" to (top?.ruleText(s) ?: ""),
            "flaggedScansInARow" to "$flaggedFrames", "scansNeeded" to "$needed", "closerLook" to "${r.tiled}",
            "drawnExplicit" to "%.2f".format(r.drawn),
        )
        when {
            wantImage && flaggedFrames >= needed && top != null -> {
                val hit = top.trigger(s)
                val what = if (hit == null && r.drawnFlagged) "Drawn explicit image" else hit?.part?.name ?: "Explicit"
                val score = hit?.score ?: if (r.drawnFlagged) r.drawn else top.explicit
                block(BlockKind.IMAGE, label(pkg), pkg,
                    "%s %.2f (%s), %d scans in a row".format(what, score, s.name.lowercase(), flaggedFrames), imageData)
                saveDetection("BLOCK", pkg, s, top, r)
            }
            wantPrivate && blankFrames >= blanksNeeded -> block(BlockKind.PRIVATE_BROWSING, label(pkg), pkg,
                r.secureCheck ?: "Secure screen", mapOf("method" to r.secureCheck.orEmpty(), "blankScansInARow" to "$blankFrames"))
            wantImage && top != null && (r.flagged || top.explicit >= NEAR_MISS_EXPLICIT) -> {
                logNearMiss(pkg, s, top, imageData)
                // Saved on every near miss, not just the logged one a minute, for more tuning examples.
                saveDetection("NEAR_MISS", pkg, s, top, r)
            }
        }
    }

    /** Dev builds: keeps the screen as the model saw it, with its detections in detections/index.jsonl. */
    private fun saveDetection(type: String, pkg: String, s: Sensitivity, top: Scores, r: ScanResult) {
        if (!BuildConfig.DEBUG || !DetectionArchive.worthKeeping(top, s)) return
        runCatching { DetectionArchive.save(this, type, pkg, top, s, r.topPixels, r.side) }
    }

    private val lastNearMiss = HashMap<String, Long>()

    /** Images that scored high but didn't block, at most one per app per minute: shows how close normal content gets. */
    private fun logNearMiss(pkg: String, s: Sensitivity, top: Scores, data: Map<String, String>) {
        val now = SystemClock.uptimeMillis()
        if (now - (lastNearMiss[pkg] ?: -NEAR_MISS_SPACING_MS) < NEAR_MISS_SPACING_MS) return
        lastNearMiss[pkg] = now
        val why = if (top.isFlagged(s)) "Flagged, but not on enough scans in a row" else "Below the ${s.name.lowercase()} threshold"
        app.diagnostics.write(DiagEntry(System.currentTimeMillis(), "NEAR_MISS", BlockKind.IMAGE.name, pkg, label(pkg),
            "$why (explicit %.2f)".format(top.explicit), data))
    }

    /** Which list a matched word came from, for logs. */
    private fun wordSource(term: String, p: Policy) =
        if (p.customKeywords.any { KeywordMatcher.tokens(it).joinToString(" ") == term }) "your words" else "built-in list"

    // --- Housekeeping ---

    private val watchdog = object : Runnable {
        override fun run() {
            runCatching {
                val s = app.store.state.value
                if (!s.settingsEditable && s.policy.requirePrivateDns) PrivateDns.enforce(this@GuardAccessibilityService, s.policy.privateDnsHost)
                if (++watchdogTicks % 10 == 0) {
                    browsers.refresh()
                    refreshPackageSets()
                }
            }
            handler.postDelayed(this, 30_000)
        }
    }

    private val systemApps = HashMap<String, Boolean>()

    /** On the user's "ignore completely" list. Blocked-app rules still apply; browsers and settings are never ignored. */
    private fun isIgnored(pkg: String) = IgnoredApps.isIgnored(pkg, policy.ignoredApps, browsers.isBrowser(pkg))

    private fun isSystemApp(pkg: String) = systemApps.getOrPut(pkg) {
        runCatching { packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }
            .getOrDefault(false)
    }

    private fun refreshPackageSets() {
        val imes = runCatching {
            getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName }
        }.getOrDefault(emptyList())
        @Suppress("DEPRECATION")
        val homes = runCatching {
            packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                .map { it.activityInfo.packageName }
        }.getOrDefault(emptyList())
        transient = (imes + "com.android.systemui").toSet()
        scanExempt = transient + homes + packageName
        essential = EssentialApps.protectedSet(this)
    }

    private fun block(kind: BlockKind, detail: String, pkg: String?, reason: String, data: Map<String, String> = emptyMap()) {
        if (overlay.isShowing) return
        app.blockLog.add(kind, detail, reason, pkg, data)
        when (kind) {
            BlockKind.WEBSITE, BlockKind.SEARCH, BlockKind.IMAGE, BlockKind.PRIVATE_BROWSING -> performGlobalAction(GLOBAL_ACTION_BACK)
            else -> performGlobalAction(GLOBAL_ACTION_HOME)
        }
        flaggedFrames = 0
        blankFrames = 0
        overlay.show(kind, detail, streakDays()) { performGlobalAction(GLOBAL_ACTION_HOME) }
    }

    // --- Tamper protection ---
    // New screens in system settings are judged on the event itself, not behind the window-check
    // throttle. A locked screen is covered by the shield first, then backed out of underneath it.

    /** TamperShield is active during setup lock and regular unlock window; only off during full unlock. */
    private fun tamperLocked(): Boolean = app.store.state.value.let { !it.tamperShieldOff && it.policy.tamperProtection }

    private fun onGuardedEvent(event: AccessibilityEvent, pkg: String) {
        if (!tamperLocked()) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED ->
                if (clickNamesApp(event) && !graceCoversClick(pkg)) raiseShield(awaitNextScreen = true)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                awaitingNextScreen = false
                // Check synchronously: show shield immediately on sensitive screen to close the tap gap.
                val root = frontRoot()
                val rootPkg = root?.packageName?.toString()
                if (root != null && rootPkg != null && isLockedScreen(root, rootPkg)) {
                    onLockedScreen(rootPkg)
                } else {
                    checkTamperNow()
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> if (event.contentChangeTypes and PANE_CHANGES != 0) {
                awaitingNextScreen = false
                val root = frontRoot()
                val rootPkg = root?.packageName?.toString()
                if (root != null && rootPkg != null && isLockedScreen(root, rootPkg)) {
                    onLockedScreen(rootPkg)
                } else {
                    checkTamperNow()
                }
            }
        }
    }

    // NoXXX's own row in system lists is covered so it can't be tapped (see RowLocks). Refreshed on
    // the event itself, at most once per main-loop pass, so the cover follows the list as it scrolls.
    private var rowLockPosted = false
    private val rowLockRefresh = Runnable {
        rowLockPosted = false
        runCatching { updateRowLocks() }.onFailure { rowLocks.clear() }
    }

    private fun refreshRowLocks() {
        if (rowLockPosted) return
        rowLockPosted = true
        handler.post(rowLockRefresh)
    }

    private fun updateRowLocks() {
        // A setup pass means NoXXX itself sent you to a system screen; its rows must stay tappable.
        if (!tamperLocked() || TamperGuard.activeGrace() != null || shield.isShowing || overlay.isShowing) return rowLocks.clear()
        val root = frontRoot() ?: return rowLocks.clear()
        val pkg = root.packageName?.toString()
        val width = resources.displayMetrics.widthPixels
        val rects = when {
            pkg in TamperGuard.GUARDED_PACKAGES -> RowLocks.find(root, appLabel, width, screenHeight())
            // Firefox's DNS over HTTPS row: that page can route around the family filter.
            pkg in BrowserBypass.FIREFOX_PACKAGES && policy.requirePrivateDns ->
                RowLocks.find(root, "HTTPS", width, screenHeight(), requireTappable = true, accept = BrowserBypass::isDohRow)
            else -> return rowLocks.clear()
        }
        rowLocks.show(rects)
        // The list moves under a fixed cover while it scrolls, so look again shortly after.
        if (rects.isNotEmpty()) {
            handler.removeCallbacks(rowLockFollow)
            handler.postDelayed(rowLockFollow, ROW_LOCK_FOLLOW_MS)
        }
    }

    private val rowLockFollow = Runnable { refreshRowLocks() }

    private fun screenHeight(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds.height()
    } else resources.displayMetrics.heightPixels

    private fun clickNamesApp(event: AccessibilityEvent): Boolean {
        if (event.text.any { TamperRules.mentions(it, appLabel) } || TamperRules.mentions(event.contentDescription, appLabel)) return true
        val src = event.source ?: return false
        return TamperRules.mentions(src.text, appLabel) || TamperRules.mentions(src.contentDescription, appLabel)
    }

    private val tamperCheck = Runnable {
        tamperCheckPosted = false
        runCatching { evaluateTamper() }
    }

    /** Runs on the next main-loop pass so a burst of events from one screen change is checked once. */
    private fun checkTamperNow() {
        if (tamperCheckPosted) return
        tamperCheckPosted = true
        handler.post(tamperCheck)
    }

    /**
     * A tap naming NoXXX normally raises the shield before the screen it opens is drawn. Not while
     * a setup grace covers the screen in front: on the device-admin activation screen that would
     * swallow the tap on Activate.
     */
    private fun graceCoversClick(pkg: String): Boolean {
        if (TamperGuard.allowsWindow(classByPackage[pkg], titleByPackage[pkg])) return true
        val root = frontRoot() ?: return false
        val rootPkg = root.packageName?.toString() ?: return false
        return TamperGuard.isAdminActivationInFront(root, titleByPackage[rootPkg], classByPackage[rootPkg], appLabel)
    }

    private fun isLockedScreen(root: AccessibilityNodeInfo, pkg: String): Boolean {
        val title = titleByPackage[pkg]
        val windowClass = classByPackage[pkg]
        if (pkg !in TamperGuard.GUARDED_PACKAGES || !tamperLocked() || TamperGuard.allowsWindow(windowClass, title)) return false
        val p = policy
        val dnsGrace = TamperGuard.activeGrace() == TamperGuard.Grace.PRIVATE_DNS
        val host = p.privateDnsHost.takeIf { p.requirePrivateDns && !dnsGrace }
        lockReason = TamperGuard.sensitiveReason(root, title, appLabel, host, windowClass)
        if (lockReason != null) lockRootClass = root.className?.toString()
        return lockReason != null
    }

    /** Class of the root node of the last locked screen, for the diagnostics log. */
    private var lockRootClass: String? = null

    /** The tamper rule behind the last locked screen, for the block log. */
    private var lockReason: TamperRules.Reason? = null

    /** The app window in front. Touching the shield can make it the "active" window, so look past it. */
    private fun frontRoot(): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }?.let { return it }
        return windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { it.root }
            .firstOrNull { it.packageName?.toString() != packageName }
    }

    private fun evaluateTamper() {
        val root = frontRoot()
        val pkg = root?.packageName?.toString()
        if (root != null && pkg != null && isLockedScreen(root, pkg)) return onLockedScreen(pkg)
        if (!shield.isShowing) {
            // The shield can fail to show; still start the next block afresh (Back count, logging).
            resetBlockState()
            return
        }
        val waiting = awaitingNextScreen && SystemClock.uptimeMillis() - shieldSince < PREARM_MS
        if (!waiting) {
            if (clearPending) return lowerShield()
            clearPending = true
        }
        scheduleShieldPoll()
    }

    /**
     * Covers the screen, then presses Back (so you land on the list you came from and Settings can't
     * reopen on this page). If Back doesn't get off it, Settings is reset to its main page, then Home.
     */
    private fun onLockedScreen(pkg: String) {
        raiseShield(awaitNextScreen = false)
        awaitingNextScreen = false
        clearPending = false
        val rule = lockReason
        val data = mapOf(
            "rule" to rule?.name.orEmpty(), "window" to classByPackage[pkg].orEmpty(), "title" to titleByPackage[pkg].orEmpty(),
            "lastWindow" to lastWindowClass.orEmpty(), "rootClass" to lockRootClass.orEmpty(),
            "grace" to TamperGuard.activeGrace()?.name.orEmpty(),
        )
        if (!shieldLogged) {
            shieldLogged = true
            app.blockLog.add(BlockKind.SETTINGS, label(pkg), rule?.description ?: "Protected settings screen", pkg, data)
        }
        // Recent blocks collapses repeats; the diagnostics log gets every distinct screen closed.
        val identity = "$pkg|${data["rule"]}|${data["window"]}|${data["title"]}|${data["grace"]}"
        if (identity != lastLoggedBlock) {
            lastLoggedBlock = identity
            app.diagnostics.write(DiagEntry(System.currentTimeMillis(), "TAMPER", BlockKind.SETTINGS.name, pkg, label(pkg),
                rule?.description ?: "Protected settings screen", data + ("backsSoFar" to "$shieldBacks")))
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastShieldActionAt >= SHIELD_ACTION_SPACING_MS) {
            lastShieldActionAt = now
            when {
                shieldBacks < MAX_SETTINGS_BACKS -> {
                    shieldBacks++
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                !shieldReset && pkg == SETTINGS_PACKAGE -> {
                    shieldReset = true
                    val reset = Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    runCatching { startActivity(reset) }.onFailure { performGlobalAction(GLOBAL_ACTION_HOME) }
                }
                else -> performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }
        scheduleShieldPoll()
    }

    private fun raiseShield(awaitNextScreen: Boolean) {
        rowLocks.clear()
        if (!shield.isShowing) {
            shield.show()
            shieldSince = SystemClock.uptimeMillis()
            awaitingNextScreen = awaitNextScreen
            clearPending = false
        }
        scheduleShieldPoll()
    }

    private fun lowerShield() {
        handler.removeCallbacks(shieldPoll)
        shield.hide()
        resetBlockState()
    }

    private fun resetBlockState() {
        awaitingNextScreen = false
        clearPending = false
        shieldBacks = 0
        shieldReset = false
        shieldLogged = false
        lastLoggedBlock = null
        lastShieldActionAt = 0
    }

    private val shieldPoll = Runnable {
        // Safety valve: never leave a cover stuck on screen if something unexpected keeps it up.
        if (shield.isShowing && SystemClock.uptimeMillis() - shieldSince > SHIELD_MAX_MS) {
            app.diagnostics.write(DiagEntry(System.currentTimeMillis(), "TAMPER", BlockKind.SETTINGS.name, foreground, null,
                "Shield up too long; going Home", mapOf("lastWindow" to lastWindowClass.orEmpty(), "rule" to lockReason?.name.orEmpty())))
            lowerShield()
            performGlobalAction(GLOBAL_ACTION_HOME)
        } else {
            runCatching { evaluateTamper() }.onFailure { if (shield.isShowing) scheduleShieldPoll() }
        }
    }

    private fun scheduleShieldPoll() {
        handler.removeCallbacks(shieldPoll)
        handler.postDelayed(shieldPoll, SHIELD_POLL_MS)
    }

    private fun streakDays(): Long =
        ((System.currentTimeMillis() - app.store.state.value.streakStartWallMs) / 86_400_000L).coerceAtLeast(0)

    private fun label(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    companion object {
        private const val SCAN_INTERVAL_MS = 1_500L
        /** After a new screen or a scroll, long enough for the page to finish drawing. */
        private const val SCAN_AFTER_CHANGE_MS = 300L
        /** Re-check after a first hit. */
        private const val SCAN_CONFIRM_MS = 200L
        private const val MIN_SCAN_GAP_MS = 500L
        private const val WINDOW_CHECK_INTERVAL_MS = 400L
        private const val DNS_RECHECK_MS = 3_000L
        /** Scans with an exposed explicit part at least this confident are logged as near misses even when not flagged. */
        private const val NEAR_MISS_EXPLICIT = 0.30f
        private const val NEAR_MISS_SPACING_MS = 60_000L
        private const val SHIELD_POLL_MS = 120L
        private const val ROW_LOCK_FOLLOW_MS = 150L
        private const val MISSING_BAR_SPACING_MS = 3_600_000L
        /** The toolbar sits near the top of the tree, so a short walk is enough and cheap. */
        private const val SEMANTIC_SEARCH_NODES = 300
        /** Roughly one Back animation, so a second Back isn't sent before the first has landed. */
        private const val SHIELD_ACTION_SPACING_MS = 450L
        private const val PREARM_MS = 900L
        private const val SHIELD_MAX_MS = 8_000L
        private const val MAX_SETTINGS_BACKS = 3
        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val PANE_CHANGES =
            AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED or AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE
        private val SEARCH_ID_HINTS = listOf("search", "query", "url_bar", "url_field", "omnibar", "location_bar", "address_bar")
        private val CONVERSATION_HINTS = listOf("message", "compose", "chat", "reply", "comment", "caption", "post", "note", "status", "tweet")

        @Volatile
        var isRunning = false
            private set

        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, GuardAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }

        /** The service runs in the app's process, so [isRunning] tells whether Android actually started it. */
        fun health(context: Context): GuardHealth = GuardHealth.of(isEnabled(context), isRunning)
    }
}
