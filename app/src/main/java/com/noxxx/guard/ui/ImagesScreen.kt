package com.noxxx.guard.ui

import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import com.noxxx.guard.BuildConfig
import com.noxxx.guard.policy.Sensitivity

@OptIn(ExperimentalMaterial3Api::class)
fun LazyListScope.imagesScreen(actions: PolicyActions) {
    item { LockStatusCard(actions) }

    item {
        val p = guardState().policy
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        SectionCard(
            "On-screen detection",
            "About every 1.5 s while the screen is on, NoXXX checks a shrunken copy of the screen with an on-device model " +
                "that looks for exposed private parts. Faces, clothed people and bare chests on men don't count. Nothing " +
                "is sent anywhere. If explicit content is detected, the screen is covered and the app is sent back." +
                if (BuildConfig.DEBUG) " Dev build: flagged images are kept privately on this phone for tuning." else "",
            icon = Icons.Filled.ImageSearch,
        ) {
            if (!supported) StatusLine(false, "Needs Android 11 or newer")
            ToggleRow("Detect explicit images", null, p.imageScan && supported, enabled = supported) { on ->
                actions.change { it.copy(imageScan = on) }
            }
            Text("Sensitivity", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val editable = LocalSettingsEditable.current
                Sensitivity.entries.forEachIndexed { i, s ->
                    SegmentedButton(
                        selected = p.sensitivity == s,
                        enabled = editable || s >= p.sensitivity,
                        onClick = { actions.change { it.copy(sensitivity = s) } },
                        shape = SegmentedButtonDefaults.itemShape(i, Sensitivity.entries.size),
                    ) { Text(s.name.lowercase().replaceFirstChar { c -> c.uppercase() }) }
                }
            }
            Hint(
                when (p.sensitivity) {
                    Sensitivity.RELAXED -> "Only clearly exposed genitals or anus. Fewest false alarms."
                    Sensitivity.BALANCED -> "Exposed genitals, anus, breasts or buttocks. Recommended."
                    Sensitivity.STRICT -> "Catches less certain nudity too, and genitals or buttocks in underwear or swimwear. " +
                        "Also looks closer at each part of the screen to catch small thumbnails, and checks for explicit drawings like hentai. Uses more battery. Expect occasional false alarms."
                }
            )
            ToggleRow(
                "Also scan messaging apps",
                "Off by default. Messaging and video-call apps like Signal and WhatsApp are skipped, since your " +
                    "own camera on a call can set off false alarms. Turning this on needs an unlock to turn back off.",
                p.scanMessagingApps,
            ) { on -> actions.change { it.copy(scanMessagingApps = on) } }
        }
    }

    item { Hint("To stop image detection in one app, open Protection → Apps and tap the app.") }
}
