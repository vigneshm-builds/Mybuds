package com.mybuds.ui

import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mybuds.BudsState
import com.mybuds.Connection
import com.mybuds.protocol.BassLevel
import com.mybuds.protocol.CustomEq
import com.mybuds.protocol.TouchControl

/** Changes to the buds themselves, as opposed to how Mybuds uses them. */
class BudsActions(
    val setSwitch: (id: Int, on: Boolean) -> Unit = { _, _ -> },
    val setPreset: (Int) -> Unit = {},
    val useCustomEq: (CustomEq) -> Unit = {},
    val addCustomEq: (CustomEq) -> Unit = {},
    val deleteCustomEq: (CustomEq) -> Unit = {},
    val setBass: (BassLevel) -> Unit = {},
    val setTouch: (TouchControl) -> Unit = {},
    val setHoldModes: (Int) -> Unit = {},
    val startFinding: () -> Unit = {},
    val stopFinding: () -> Unit = {},
)

/** Longer than the buds take to answer everything a page asks. */
private const val ANSWER_MS = 6_000L

/** A page of settings kept on the buds. Reads them when it opens, and again after a reconnection. */
@Composable
internal fun BudsPage(
    title: String, buds: BudsState, read: () -> Unit, back: (() -> Unit)?,
    /** True while the buds have told nothing to show here. Some models have none of it. */
    empty: Boolean = false,
    content: LazyListScope.() -> Unit,
) {
    val ready = buds.connection is Connection.Ready
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(ready, empty) {
        waited = false
        if (!ready || !empty) return@LaunchedEffect
        delay(ANSWER_MS)
        waited = true
    }
    LaunchedEffect(ready) { if (ready) read() }
    Page(title, back) {
        if (!ready) {
            item { BudsPair(connected = false, Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 24.dp)) }
            item { Note("These settings are kept on your buds. Connect them to see and change this.") }
            return@Page
        }
        if (buds.changeFailed) {
            item {
                Note(
                    "The buds didn't make that change. Try it again.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }, error = true,
                )
            }
        }
        if (empty && waited) item { Note("These buds don't offer this to Mybuds.") }
        content()
    }
}
