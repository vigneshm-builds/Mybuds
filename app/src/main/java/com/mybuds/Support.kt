package com.mybuds

import com.mybuds.automation.RuleSettings
import com.mybuds.protocol.ANC_MODE
import com.mybuds.protocol.OFF_MODE
import com.mybuds.protocol.PRESETS
import com.mybuds.protocol.TRANSPARENCY_MODE

/** Marks a mode the buds use that isn't one of the three known here. The rest of the number is their own code for it. */
const val OTHER_MODE = 0x100

/**
 * The code these buds use for each noise mode, because models differ. Everywhere else in the app a mode is
 * [ANC_MODE], [OFF_MODE] or [TRANSPARENCY_MODE], whatever the buds call it.
 */
data class NoiseModes(val anc: Int? = null, val off: Int? = null, val transparency: Int? = null) {
    val known: List<Int> = listOfNotNull(ANC_MODE.takeIf { anc != null }, OFF_MODE.takeIf { off != null }, TRANSPARENCY_MODE.takeIf { transparency != null })

    /** What to send for [mode]. Null if it isn't known for these buds, and then nothing may be sent. */
    fun raw(mode: Int): Int? = when (mode) {
        ANC_MODE -> anc
        OFF_MODE -> off
        TRANSPARENCY_MODE -> transparency
        else -> mode and 0xFF
    }

    fun mode(raw: Int): Int = when (raw) {
        anc -> ANC_MODE
        off -> OFF_MODE
        transparency -> TRANSPARENCY_MODE
        else -> raw or OTHER_MODE
    }

    fun with(mode: Int, raw: Int) = when (mode) {
        ANC_MODE -> if (anc == null) copy(anc = raw) else this
        OFF_MODE -> if (off == null) copy(off = raw) else this
        TRANSPARENCY_MODE -> if (transparency == null) copy(transparency = raw) else this
        else -> this
    }
}

/** What Mybuds can do with a pair of buds. */
data class Support(
    /** They take OnePlus, Oppo and Realme commands. Any others are never sent anything. */
    val controls: Boolean = false,
    val modes: NoiseModes = NoiseModes(),
    /** False until someone has listened to what each mode code does on these buds. */
    val modesLearned: Boolean = false,
    /** Tried out on a real pair, so its codes and names are certain. */
    val nordBuds3: Boolean = false,
) {
    val presets: Map<Int, String> get() = if (nordBuds3) PRESETS else emptyMap()
    fun has(mode: Int) = mode in modes.known

    companion object {
        val NORD_BUDS_3 = Support(controls = true, NoiseModes(anc = 0x01, off = 0x02, transparency = 0x04), modesLearned = true, nordBuds3 = true)

        private val FAMILY = Regex("\\b(oneplus|oppo|realme|enco|nord buds)\\b", RegexOption.IGNORE_CASE)
        private val NORD_3 = Regex("\\bnord buds 3\\b(?!\\s*(pro|r)\\b)", RegexOption.IGNORE_CASE)

        fun isFamily(name: String?) = name != null && FAMILY.containsMatchIn(name)

        /** Not the 3 Pro or the 3r, which are different buds. */
        fun isNordBuds3(name: String?) = name != null && NORD_3.containsMatchIn(name)
    }
}

/** Leaves out what these buds can't do. The settings themselves are kept. */
fun RuleSettings.usableWith(support: Support) = copy(
    switchOnPause = switchOnPause && support.has(TRANSPARENCY_MODE),
    duringCalls = duringCalls && support.has(TRANSPARENCY_MODE),
    modeOnConnect = modeOnConnect?.takeIf(support::has),
    appSounds = if (support.controls) appSounds else emptyMap(),
    otherAppsSound = otherAppsSound.takeIf { support.controls },
)
