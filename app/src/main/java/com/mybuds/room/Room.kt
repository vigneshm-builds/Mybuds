package com.mybuds.room

import android.content.SharedPreferences
import androidx.core.content.edit
import com.mybuds.BudsSession
import com.mybuds.Connection
import com.mybuds.protocol.Gesture
import com.mybuds.protocol.TouchAction
import com.mybuds.protocol.TouchControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class RoomSettings(
    /** How much quiet voices are raised, 0 to 10. */
    val boost: Int = 6,
    val stopAfterMinutes: Int = 60,
    /** Blocks the room itself, so voices aren't heard twice. */
    val useAnc: Boolean = true,
    /** Three taps on a bud start and stop it. */
    val tapShortcut: Boolean = false,
)

data class RoomState(val listening: Boolean = false, val resting: Boolean = false, val problem: String? = null)

/** Room Listener's settings and what it is doing. No sound is ever kept. */
class Room(
    private val prefs: SharedPreferences,
    /** Where the taps of the chosen buds are kept. Null while none are chosen. */
    private val buds: () -> SharedPreferences? = { prefs },
) {
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<RoomSettings> = _settings
    private val _state = MutableStateFlow(RoomState())
    val state: StateFlow<RoomState> = _state

    private fun load(): RoomSettings {
        val defaults = RoomSettings()
        return RoomSettings(
            prefs.getInt(KEY_BOOST, defaults.boost),
            prefs.getInt(KEY_MINUTES, defaults.stopAfterMinutes),
            prefs.getBoolean(KEY_ANC, defaults.useAnc),
            buds()?.getBoolean(KEY_TAP, defaults.tapShortcut) ?: defaults.tapShortcut,
        )
    }

    fun onBudsChanged() {
        _settings.value = load()
    }

    fun update(settings: RoomSettings) {
        prefs.edit {
            putInt(KEY_BOOST, settings.boost)
            putInt(KEY_MINUTES, settings.stopAfterMinutes)
            putBoolean(KEY_ANC, settings.useAnc)
        }
        buds()?.edit { putBoolean(KEY_TAP, settings.tapShortcut) }
        _settings.value = settings
    }

    internal fun show(state: RoomState) {
        _state.value = state
    }

    /**
     * Three taps can't send anything of our own, but they can ask for the voice assistant, and an app may answer that.
     * What the taps did before is remembered and put back. False if the buds aren't there to be changed.
     */
    fun setTapShortcut(on: Boolean, session: BudsSession): Boolean {
        val taps = session.state.value.settings.touch.orEmpty().filter { it.gesture == Gesture.TRIPLE_TAP }
        if (taps.isEmpty() || session.state.value.connection !is Connection.Ready) return false
        if (on) {
            // Already set taps aren't what was there before.
            val before = taps.filter { !_settings.value.tapShortcut || it.action != TouchAction.ASSISTANT }
            buds()?.edit { before.forEach { putInt(KEY_OLD_TAP + it.bud, it.action) } }
            taps.filter { it.action != TouchAction.ASSISTANT }.forEach { session.setTouch(it.copy(action = TouchAction.ASSISTANT)) }
        } else {
            // Left alone if it was changed on the Touch page meanwhile.
            taps.filter { it.action == TouchAction.ASSISTANT }.forEach {
                session.setTouch(it.copy(action = buds()?.getInt(KEY_OLD_TAP + it.bud, TouchAction.PREVIOUS) ?: TouchAction.PREVIOUS))
            }
        }
        update(_settings.value.copy(tapShortcut = on))
        return true
    }

    companion object {
        /** Whether three taps on both buds really ask for it, as the buds report it. */
        fun tapsSet(touch: List<TouchControl>?) =
            touch.orEmpty().filter { it.gesture == Gesture.TRIPLE_TAP }.let { taps -> taps.isNotEmpty() && taps.all { it.action == TouchAction.ASSISTANT } }

        /** Whether this is kept for one pair of buds. */
        fun isOwn(key: String) = key == KEY_TAP || key.startsWith(KEY_OLD_TAP)

        private const val KEY_BOOST = "room_boost"
        private const val KEY_MINUTES = "room_minutes"
        private const val KEY_ANC = "room_anc"
        private const val KEY_TAP = "room_tap"
        private const val KEY_OLD_TAP = "room_old_tap_"
    }
}
