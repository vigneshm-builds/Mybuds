package com.mybuds.ui

import com.mybuds.protocol.TRANSPARENCY_MODE
import com.mybuds.Support
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mybuds.R

class SettingsActions(
    val addWidget: () -> Unit = {},
    val addNoiseTile: () -> Unit = {},
    val addRoomTile: () -> Unit = {},
    val addPauseTile: () -> Unit = {},
    val openDual: () -> Unit = {},
    val openModes: () -> Unit = {},
    val changeBuds: () -> Unit = {},
    val openAppSettings: () -> Unit = {},
    val openDiagnostics: () -> Unit = {},
    val back: () -> Unit = {},
)

/** What is set up once and then left alone. */
@Composable
fun SettingsScreen(budsName: String, unrestricted: Boolean, actions: SettingsActions, support: Support = Support.NORD_BUDS_3) {
    Page("Settings", actions.back) {
        if (!unrestricted) item { KeepRunning(actions.openAppSettings, Modifier.padding(bottom = 12.dp)) }
        item { SectionTitle("Your buds", top = 8) }
        item {
            Group {
                if (support.controls) LinkRow("Dual connection", "Stay connected to two devices at once", R.drawable.ic_devices, onClick = actions.openDual)
                if (support.controls && !support.nordBuds3) {
                    LinkRow("Set up noise modes", if (support.modesLearned) "Listen again if one is wrong" else "Teach Mybuds which is which", R.drawable.ic_mode_anc, onClick = actions.openModes)
                }
                LinkRow("Use different buds", budsName, R.drawable.ic_buds, onClick = actions.changeBuds)
            }
        }
        item { SectionTitle("Add to your home screen") }
        item {
            Group {
                LinkRow("Buds widget", if (support.modes.known.isEmpty()) "Battery and time left" else "Battery, time left and noise modes", R.drawable.ic_battery, onClick = actions.addWidget)
            }
        }
        item { SectionTitle("Add to quick settings") }
        item {
            Group {
                if (support.modes.known.isNotEmpty()) LinkRow("Noise mode", "Each tap moves to the next mode", R.drawable.ic_mode_anc, onClick = actions.addNoiseTile)
                LinkRow("Room Listener", "Tap to start or stop listening", R.drawable.ic_room, onClick = actions.addRoomTile)
                if (support.has(TRANSPARENCY_MODE)) LinkRow("Pause to transparency", "Tap to turn that automation on or off", R.drawable.ic_pause, onClick = actions.addPauseTile)
            }
        }
        item { SectionTitle("Help") }
        item {
            Group {
                LinkRow("Diagnostics", "Check the connection and share a log", R.drawable.ic_diagnostics, onClick = actions.openDiagnostics)
            }
        }
    }
}
