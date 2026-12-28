package com.mybuds.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mybuds.BudsState
import com.mybuds.Connection
import com.mybuds.NoiseModes
import com.mybuds.R
import com.mybuds.protocol.ANC_MODE
import com.mybuds.protocol.OFF_MODE
import com.mybuds.protocol.TRANSPARENCY_MODE

/** The codes these buds' makers use for noise modes. Which is which differs by model, so only an ear can tell. */
private val CODES = listOf(0x01, 0x02, 0x04, 0x08, 0x10)

private enum class Step { START, ASKING, DONE }

/** Finds out once, by listening, what each code does on a model Mybuds hasn't been tried on. */
@Composable
fun ModesScreen(buds: BudsState, tryCode: suspend (Int) -> Boolean?, save: (NoiseModes) -> Unit, back: () -> Unit) {
    var step by remember { mutableStateOf(Step.START) }
    var at by remember { mutableIntStateOf(0) }
    var sent by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf(NoiseModes()) }

    fun next(heard: Int?) {
        if (heard != null) found = found.with(heard, CODES[at])
        sent = false
        if (found.known.size == NOISE_MODES.size || at == CODES.lastIndex) {
            save(found)
            step = Step.DONE
        } else {
            at++
        }
    }
    fun startOver() {
        step = Step.START
        at = 0
        sent = false
        found = NoiseModes()
    }
    LaunchedEffect(step, at) {
        if (step != Step.ASKING) return@LaunchedEffect
        when (tryCode(CODES[at])) {
            true -> sent = true
            // A code they turn down isn't one of theirs.
            false -> next(null)
            null -> startOver()
        }
    }
    val ready = buds.connection is Connection.Ready
    // They may come back in another mode, so an answer would be about the wrong code.
    LaunchedEffect(ready) { if (!ready && step == Step.ASKING) startOver() }

    BudsPage("Set up noise modes", buds, read = {}, back) {
        when (step) {
            Step.START -> item {
                Prompt("Listen, then pick what you hear", "Models name their noise modes differently inside, so Mybuds has to learn yours once. Wear both buds with nothing playing. It takes under a minute.") {
                    Button({ step = Step.ASKING }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Start") }
                }
            }
            Step.ASKING -> {
                item {
                    Prompt(if (sent) "What do you hear now?" else "Switching your buds", "Sound ${at + 1} of up to ${CODES.size}") {
                        if (!sent) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (sent) item {
                    Group {
                        LinkRow("Quieter than without buds", "Noise cancelling", R.drawable.ic_mode_anc) { next(ANC_MODE) }
                        LinkRow("The room, loud and clear", "Transparency", R.drawable.ic_mode_transparency) { next(TRANSPARENCY_MODE) }
                        LinkRow("Like earplugs with nothing on", "Noise modes off", R.drawable.ic_mode_off) { next(OFF_MODE) }
                        LinkRow("I can't tell", "Go to the next one") { next(null) }
                    }
                }
            }
            Step.DONE -> item {
                val names = NOISE_MODES.filter { it.first in found.known }.map { it.second }
                Prompt(
                    if (names.isEmpty()) "No noise modes found" else "Your buds are set up",
                    if (names.isEmpty()) "These buds may not have any. You can try again from Settings."
                    else "Mybuds knows ${if (names.size > 1) names.dropLast(1).joinToString() + " and " + names.last() else names.single()} on these buds.",
                ) { Button(back, Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Done") } }
            }
        }
    }
}

@Composable
private fun Prompt(title: String, text: String, action: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Edge + 8.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
        Column(Modifier.padding(top = 8.dp)) { action() }
    }
}
