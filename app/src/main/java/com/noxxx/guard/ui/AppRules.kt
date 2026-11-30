package com.noxxx.guard.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.noxxx.guard.monitor.BrowserRegistry
import com.noxxx.guard.monitor.EssentialApps
import com.noxxx.guard.monitor.IgnoredApps
import com.noxxx.guard.policy.Policy

/**
 * Everything NoXXX can do differently for one app. The policy keeps these as five separate sets; the
 * UI shows them as switches on the app itself, so there is one list of apps instead of five.
 */
enum class AppRule(val label: String, val short: String, val description: String, val turningOnLoosens: Boolean) {
    BLOCK("Block this app", "Blocked", "Closed as soon as it opens.", false),
    IGNORE("Don't check this app at all", "Not checked",
        "No image, search or private-screen checks inside it. The family filter still applies.", true),
    NO_IMAGES("Skip image detection", "No image detection",
        "Images in this app are never scanned. For false alarms, or to save battery in games and maps.", true),
    SECURE("Allow its hidden screens", "Hidden screens allowed",
        "For apps that hide their screen to protect codes or keys and get blocked as a private tab.", true),
    NEVER_BLOCK("Never block", "Never blocked",
        "Can't be added to blocked apps, so protection can't lock you out of it. For banking, maps and the like.", true),
    ;

    fun isOn(p: Policy, pkg: String) = pkg in when (this) {
        BLOCK -> p.blockedApps
        IGNORE -> p.ignoredApps
        NO_IMAGES -> p.imageScanExemptApps
        SECURE -> p.secureScreenAllowedApps
        NEVER_BLOCK -> p.neverBlockApps
    }

    fun set(p: Policy, pkg: String, on: Boolean): Policy {
        fun Set<String>.with() = if (on) this + pkg else this - pkg
        return when (this) {
            BLOCK -> p.copy(blockedApps = p.blockedApps.with())
            IGNORE -> p.copy(ignoredApps = p.ignoredApps.with())
            NO_IMAGES -> p.copy(imageScanExemptApps = p.imageScanExemptApps.with())
            SECURE -> p.copy(secureScreenAllowedApps = p.secureScreenAllowedApps.with())
            // An app can't be both blocked and unblockable.
            NEVER_BLOCK -> p.copy(neverBlockApps = p.neverBlockApps.with(), blockedApps = if (on) p.blockedApps - pkg else p.blockedApps)
        }
    }

    companion object {
        fun of(p: Policy, pkg: String) = entries.filter { it.isOn(p, pkg) }

        /** Apps that have at least one exception (anything but a block). */
        fun exceptionCount(p: Policy) = (p.ignoredApps + p.imageScanExemptApps + p.secureScreenAllowedApps + p.neverBlockApps).size
    }
}

private enum class AppFilter(val label: String) { ALL("All apps"), BLOCKED("Blocked"), EXCEPTIONS("With exceptions") }

/** One searchable list of apps. Tapping an app opens its rules. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRulesList(actions: PolicyActions) {
    val ctx = LocalContext.current
    val p = guardState().policy
    val apps = rememberInstalledApps()
    val essential = remember { EssentialApps.protectedSet(ctx) }
    val alwaysChecked = remember { IgnoredApps.neverIgnorable(BrowserRegistry(ctx).installedBrowsers()) }
    var query by remember { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(AppFilter.ALL) }
    var open by remember { mutableStateOf<AppEntry?>(null) }

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        placeholder = { Text("Search apps") },
        shape = MaterialTheme.shapes.extraLarge,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppFilter.entries.forEach { f ->
            FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) })
        }
    }
    if (apps.isEmpty()) Text("Loading apps…", style = MaterialTheme.typography.bodySmall)
    // Sorted by what was set when the list was last filtered, so a row doesn't jump while you edit it.
    val shown = remember(apps, query, filter, open == null) {
        apps.filter { query.isBlank() || it.label.contains(query, ignoreCase = true) || it.pkg.contains(query, ignoreCase = true) }
            .filter {
                when (filter) {
                    AppFilter.ALL -> true
                    AppFilter.BLOCKED -> it.pkg in p.blockedApps
                    AppFilter.EXCEPTIONS -> AppRule.of(p, it.pkg).any { r -> r != AppRule.BLOCK }
                }
            }
            .sortedByDescending { AppRule.of(p, it.pkg).isNotEmpty() }
    }
    if (apps.isNotEmpty() && shown.isEmpty()) Hint(if (filter == AppFilter.ALL) "No apps match." else "No apps here yet.")
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
        items(shown, key = { it.pkg }) { app ->
            val rules = AppRule.of(p, app.pkg)
            ListItem(
                headlineContent = { Text(app.label) },
                supportingContent = {
                    if (rules.isEmpty()) Text("Checked as normal", style = MaterialTheme.typography.bodySmall)
                    else Text(rules.joinToString(" · ") { it.short }, style = MaterialTheme.typography.bodySmall,
                        color = if (AppRule.BLOCK in rules) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                },
                leadingContent = { AppIcon(app.pkg) },
                trailingContent = {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { open = app },
            )
        }
    }

    open?.let { app ->
        ModalBottomSheet(onDismissRequest = { open = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.padding(horizontal = 24.dp).navigationBarsPadding().padding(bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    AppIcon(app.pkg)
                    Column {
                        Text(app.label, style = MaterialTheme.typography.titleLarge)
                        Text(app.pkg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(12.dp))
                AppRule.entries.forEach { rule ->
                    // Why a rule can't apply to this app, if it can't.
                    val fixed = when (rule) {
                        AppRule.BLOCK -> when (app.pkg) {
                            in essential -> "Your phone needs this app, so it can't be blocked."
                            in p.neverBlockApps -> "Turn off Never block first."
                            else -> null
                        }
                        AppRule.NEVER_BLOCK -> if (app.pkg in essential) "Already protected: your phone needs this app." else null
                        AppRule.IGNORE -> if (app.pkg in alwaysChecked) "Browsers and settings are always checked." else null
                        else -> null
                    }
                    if (rule == AppRule.IGNORE) {
                        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Eyebrow("Exceptions")
                    }
                    ToggleRow(
                        rule.label,
                        fixed ?: rule.description,
                        rule.isOn(p, app.pkg),
                        enabled = fixed == null,
                        onIsStricter = !rule.turningOnLoosens,
                    ) { on -> actions.change { rule.set(it, app.pkg, on) } }
                }
                if (!LocalSettingsEditable.current) Hint("Exceptions make protection looser, so turning one on needs an unlock.")
            }
        }
    }
}
