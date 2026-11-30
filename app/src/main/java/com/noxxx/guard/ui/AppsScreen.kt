package com.noxxx.guard.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.noxxx.guard.monitor.BrowserRegistry

/** One list of apps; each app's rules (block it, or check it less) open from its row. */
fun LazyListScope.appsScreen(actions: PolicyActions) {
    item { LockStatusCard(actions) }

    item {
        SectionCard(
            "Apps",
            "Tap an app to block it or to give it an exception. Apps you don't touch are checked as normal. " +
                "Blocking is always allowed; unblocking and exceptions need an unlock.",
            icon = Icons.Filled.Apps,
        ) { AppRulesList(actions) }
    }
}

fun LazyListScope.browsersScreen(actions: PolicyActions) {
    item { LockStatusCard(actions) }

    item {
        val p = guardState().policy
        SectionCard("Browsers", icon = Icons.Filled.Public) {
            ToggleRow(
                "Close browsers NoXXX can't read",
                "A browser whose address bar NoXXX can't read would get around website blocking. Supported: Chrome, Firefox, Samsung Internet, Edge, Brave, Opera, Vivaldi, DuckDuckGo, Mi Browser.",
                p.blockUnsupportedBrowsers,
            ) { on -> actions.change { it.copy(blockUnsupportedBrowsers = on) } }
            ToggleRow(
                "Close private tabs",
                "Private and incognito tabs hide their contents from screen checks, so they're closed (Android 11+). Only browsers are checked for this.",
                p.blockPrivateBrowsing,
            ) { on -> actions.change { it.copy(blockPrivateBrowsing = on) } }
            InstalledBrowsers(p.blockUnsupportedBrowsers)
        }
    }
}

@Composable
private fun InstalledBrowsers(blockUnsupported: Boolean) {
    val ctx = LocalContext.current
    val registry = remember { BrowserRegistry(ctx) }
    val apps = rememberInstalledApps()
    val browsers = registry.installedBrowsers()
    if (browsers.isEmpty()) return
    Text("Installed browsers", style = MaterialTheme.typography.titleSmall)
    browsers.sortedBy { pkg -> apps.firstOrNull { it.pkg == pkg }?.label ?: pkg }.forEach { pkg ->
        val name = apps.firstOrNull { it.pkg == pkg }?.label ?: pkg
        val supported = registry.isSupported(pkg)
        StatusLine(
            supported || !blockUnsupported,
            name + when {
                supported -> " (monitored)"
                blockUnsupported -> " (will be blocked)"
                else -> " (not monitored)"
            },
        )
    }
}
