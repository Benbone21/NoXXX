package com.noxxx.guard.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AppBlocking
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noxxx.guard.NoXXXApp
import com.noxxx.guard.policy.formatDuration
import com.noxxx.guard.policy.formatMinutes

/*
 * Protection's control panel: every kind of blocking as one row with its switch, grouped by the
 * question it answers. Tapping the text of a row opens its details; the switch works right here.
 */

/** A group of rows under a small heading, with an optional line saying what the group is for. */
@Composable
private fun Group(title: String, note: String? = null, rows: List<@Composable () -> Unit>) {
    Column(Modifier.padding(top = 14.dp)) {
        Column(Modifier.padding(start = 4.dp, bottom = 2.dp)) {
            Eyebrow(title)
            if (note != null) Hint(note)
        }
        Panel {
            Column {
                rows.forEachIndexed { i, row ->
                    row()
                    if (i < rows.lastIndex) HorizontalDivider(Modifier.padding(start = 70.dp), color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun RowText(icon: ImageVector, title: String, description: String, on: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        IconBadge(icon, size = 38.dp,
            container = if (on) colors.primaryContainer else colors.surfaceVariant,
            tint = if (on) colors.onPrimaryContainer else colors.onSurfaceVariant)
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

/**
 * A protection with its switch. The text side opens the details; the switch side toggles. While
 * settings are locked the switch can be turned on but not off, and shows a lock.
 */
@Composable
private fun SwitchRow(
    icon: ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean = true,
    onOpen: () -> Unit,
    onChange: (Boolean) -> Unit,
) {
    val lockedOn = checked && !LocalSettingsEditable.current
    val canChange = enabled && !lockedOn
    Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
        RowText(icon, title, description, checked && enabled,
            Modifier.weight(1f).clickable(onClick = onOpen).padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 10.dp))
        VerticalDivider(Modifier.padding(vertical = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier.toggleable(value = checked, enabled = canChange, role = Role.Switch, onValueChange = onChange)
                .padding(start = 12.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (lockedOn && enabled) LockedGlyph()
            Switch(checked = checked && enabled, onCheckedChange = null, enabled = canChange || (lockedOn && enabled))
        }
    }
}

/** A row that only opens a screen, with the current value on the right. */
@Composable
private fun LinkRow(icon: ImageVector, title: String, description: String, value: String, highlight: Boolean = true, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowText(icon, title, description, highlight, Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        Text(value, style = MaterialTheme.typography.labelLarge,
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
    }
}

private fun plural(n: Int, one: String) = "$n ${if (n == 1) one else one + "s"}"

/** The three groups: what gets blocked, which apps are treated differently, and how it stays on. */
@Composable
fun ControlPanel(actions: PolicyActions, refresh: Int, onSection: (ProtectionSection) -> Unit) {
    val state = guardState()
    val p = state.policy
    val status = rememberSetupStatus(refresh)
    fun open(s: ProtectionSection): () -> Unit = { onSection(s) }

    Group("What gets blocked", "Flip a switch here, or tap a row for its details.", listOf(
        {
            SwitchRow(Icons.Filled.Language, "Adult websites", "%,d known sites, plus your own".format(NoXXXApp.instance.blocklist.domainCount),
                p.urlFilter, onOpen = open(ProtectionSection.WEB)) { on -> actions.change { it.copy(urlFilter = on) } }
        },
        {
            SwitchRow(Icons.Filled.Dns, "Family filter", "Filters the internet for every app, not just browsers",
                p.requirePrivateDns, onOpen = open(ProtectionSection.WEB)) { on -> actions.change { it.copy(requirePrivateDns = on) } }
        },
        {
            SwitchRow(Icons.Filled.Search, "Explicit searches", "Blocked words in search boxes and addresses",
                p.builtInKeywords, onOpen = open(ProtectionSection.WORDS)) { on -> actions.change { it.copy(builtInKeywords = on) } }
        },
        {
            SwitchRow(Icons.Filled.ImageSearch, "Explicit images",
                if (!status.imageSupported) "Needs Android 11 or newer"
                else "Covers the screen when nudity shows · " + p.sensitivity.name.lowercase().replaceFirstChar { it.uppercase() },
                p.imageScan, enabled = status.imageSupported, onOpen = open(ProtectionSection.IMAGES)) { on -> actions.change { it.copy(imageScan = on) } }
        },
        {
            SwitchRow(Icons.Filled.VisibilityOff, "Private tabs", "Closes incognito tabs, which hide from checks",
                p.blockPrivateBrowsing, onOpen = open(ProtectionSection.BROWSERS)) { on -> actions.change { it.copy(blockPrivateBrowsing = on) } }
        },
        {
            SwitchRow(Icons.Filled.Public, "Browsers NoXXX can't read", "Closes browsers it can't check the address of",
                p.blockUnsupportedBrowsers, onOpen = open(ProtectionSection.BROWSERS)) { on -> actions.change { it.copy(blockUnsupportedBrowsers = on) } }
        },
    ))

    val exceptions = AppRule.exceptionCount(p)
    Group("Your apps", null, listOf(
        {
            LinkRow(Icons.Filled.AppBlocking, "Blocked apps", "Apps that close as soon as they open",
                if (p.blockedApps.isEmpty()) "None" else "${p.blockedApps.size}", p.blockedApps.isNotEmpty(), open(ProtectionSection.APPS))
        },
        {
            LinkRow(Icons.Filled.Apps, "App exceptions", "Apps checked less, or not at all",
                if (exceptions == 0) "None" else plural(exceptions, "app"), exceptions > 0, open(ProtectionSection.APPS))
        },
    ))

    Group("Keeping it on", "What stands between a weak moment and turning protection off.", listOf(
        {
            LinkRow(Icons.Filled.Timer, "Cool-off", "The wait before settings can be loosened",
                if (state.committed) formatMinutes(p.coolOffMinutes) else "Not started", state.committed, open(ProtectionSection.LOCK))
        },
        {
            LinkRow(Icons.Filled.Lock, "Lockdown", "No loosening at all for a set time",
                if (state.lockdownRemainingMs > 0) formatDuration(state.lockdownRemainingMs) else "Off",
                state.lockdownRemainingMs > 0, open(ProtectionSection.LOCK))
        },
        {
            LinkRow(Icons.Filled.DeleteForever, "Uninstall protection", "Stops NoXXX being removed or switched off",
                if (status.admin && p.tamperProtection) "On" else "Off", status.admin && p.tamperProtection, open(ProtectionSection.LOCK))
        },
        {
            LinkRow(Icons.Filled.People, "Partner password", "Someone you trust can skip the wait for you",
                if (state.partnerHash != null) "Set" else "Not set", state.partnerHash != null, open(ProtectionSection.LOCK))
        },
        {
            LinkRow(Icons.Filled.Password, "App PIN", "Asks for a PIN to open NoXXX",
                if (state.pinHash != null) "Set" else "Not set", state.pinHash != null, open(ProtectionSection.LOCK))
        },
    ))
}
