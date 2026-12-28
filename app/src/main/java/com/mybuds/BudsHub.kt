package com.mybuds

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import com.mybuds.automation.AutomationService
import com.mybuds.automation.isBuds
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import android.os.SystemClock
import com.mybuds.automation.BatteryClock
import com.mybuds.automation.TimeLeft
import com.mybuds.automation.RuleSettings
import com.mybuds.automation.SpeakerGuard
import com.mybuds.automation.StartingVolume
import com.mybuds.link.BudsLink
import com.mybuds.link.BudsUuids
import com.mybuds.link.GattLink
import com.mybuds.link.RfcommLink
import com.mybuds.protocol.Battery
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt
import com.mybuds.quick.ModeSwitch
import com.mybuds.room.Room
import com.mybuds.trip.Trips
import com.mybuds.protocol.BatteryLevel
import com.mybuds.room.TapActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class Heard(val label: String) {
    ANC("ANC"), TRANSPARENCY("Transparency"), OFF("Off"), NO_CHANGE("No change")
}

data class MediaApp(val packageName: String, val name: String)

/** How much Mybuds can do with a paired device, going by what Android says about it. */
enum class DeviceKind { CONTROLLED, SOUND, OTHER }

data class PairedDevice(val address: String, val name: String, val kind: DeviceKind = DeviceKind.OTHER)

data class ScreenState(
    val bluetoothOn: Boolean = true,
    /** Whether the phone plays through the chosen buds. Until it does, they are not called. */
    val budsOnPhone: Boolean = true,
    val devices: List<PairedDevice> = emptyList(),
    val selected: PairedDevice? = null,
    val support: Support = Support.NORD_BUDS_3,
    val buds: BudsState = BudsState(),
    /** What Android itself knows about the battery. One level for the pair, and many buds don't tell it. */
    val phoneBattery: Int? = null,
    val lastSent: Int? = null,
    val heard: Map<Int, Heard> = emptyMap(),
    val log: List<String> = emptyList(),
    val rule: RuleSettings = RuleSettings(),
    /** Apps seen playing media. Filled only if the user allows it. */
    val apps: List<MediaApp> = emptyList(),
    /** Null while it is still being learned, or the buds are away. */
    val minutesLeft: Int? = null,
    val timeLeft: TimeLeft? = null,
) {
    /** Android's figure only stands in where the buds can't be asked. */
    val battery: Battery?
        get() = buds.battery ?: phoneBattery?.takeIf { buds.connection is Connection.SoundOnly || buds.connection is Connection.Failed }
            ?.let { Battery(null, null, null, whole = BatteryLevel(it, false)) }
}

/** Shared by the screens and the background service, so both see one connection. Main thread only. */
@SuppressLint("MissingPermission") // Callers check for permission first.
class BudsHub(private val app: Context) {
    private val scope = MainScope()
    private val prefs = app.getSharedPreferences("mybuds", Context.MODE_PRIVATE).also(::splitSettings)

    /** What is kept for the chosen buds only, so nothing carries over to another pair. */
    private var store: SharedPreferences? = storeFor(savedAddress)
    private val _address = MutableStateFlow(savedAddress)

    /** The chosen buds, also while Bluetooth is off. */
    val address: StateFlow<String?> = _address
    private var paired: List<BluetoothDevice> = emptyList()
    private val local = MutableStateFlow(ScreenState(apps = loadApps(), support = findSupport()))
    private val savedRule = MutableStateFlow(loadRule())
    private val _rule = MutableStateFlow(savedRule.value.usableWith(local.value.support))
    val session = BudsSession(scope, ::log)
    val trips = Trips(prefs)
    val room = Room(prefs) { store }
    val quickMode = ModeSwitch(app, this, scope)
    val startingVolume = StartingVolume(app.getSystemService(AudioManager::class.java), ::log)
    val speakerGuard = SpeakerGuard(app.getSystemService(AudioManager::class.java), ::log)
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    // Updated at once. [state] joins these for the screens and can lag by a moment.
    val buds: StateFlow<BudsState> = session.state
    /** Only what the chosen buds can do. The screens show the settings as they were made, in [ScreenState.rule]. */
    val rule: StateFlow<RuleSettings> = _rule

    private val _minutesLeft = MutableStateFlow<Int?>(null)
    val minutesLeft: StateFlow<Int?> = _minutesLeft
    private val timeLeft = MutableStateFlow<TimeLeft?>(null)

    val state: StateFlow<ScreenState> =
        combine(local, buds, savedRule, minutesLeft, timeLeft) { screen, buds, rule, left, shown ->
            screen.copy(buds = buds, rule = rule, minutesLeft = left, timeLeft = shown)
        }
        .stateIn(scope, SharingStarted.Eagerly, ScreenState(rule = savedRule.value, support = local.value.support))

    val battery: Flow<Battery?> = state.map { it.battery }.distinctUntilChanged()

    /** Whether the phone is using Bluetooth headphones right now. */
    val headphonesInUse: Boolean
        get() = app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }

    /**
     * Whether the phone plays through the chosen buds. Only then may the control connection be opened: buds that are
     * called before the phone has connected their sound can count as connected and stay silent.
     */
    val budsOnPhone: Boolean
        get() {
            // The saved one counts before the list of devices has been read.
            val chosen = local.value.selected?.address ?: savedAddress ?: return false
            return app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.isBuds(chosen) }
        }

    /** Now, and each time the phone gains or loses something to play through. */
    private val outputs: Flow<Unit> = callbackFlow {
        val audio = app.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) { trySend(Unit) }
            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) { trySend(Unit) }
        }
        trySend(Unit)
        audio.registerAudioDeviceCallback(callback, null)
        awaitClose { audio.unregisterAudioDeviceCallback(callback) }
    }

    /** [budsOnPhone] now, and each time it changes. */
    val budsArriving: StateFlow<Boolean> = combine(outputs, local.map { it.selected?.address }.distinctUntilChanged()) { _, _ -> budsOnPhone }
        .stateIn(scope, SharingStarted.Eagerly, budsOnPhone)

    /** Different buds were asked for, so the old ones aren't chosen again unasked. */
    private var choosing = false

    /** Replaced in tests, which have no Bluetooth. */
    internal var linksFor: (BluetoothDevice) -> List<() -> BudsLink> = ::bluetoothLinks

    /** When the automation last stopped trying, in time since boot. */
    var gaveUpAt: Long? = null

    private var batteryClock = newBatteryClock()

    private fun newBatteryClock(): BatteryClock {
        val store = store
        val hours = if (local.value.support.nordBuds3) BatteryClock.NORD_BUDS_3 else null
        return BatteryClock(store?.getFloat(KEY_DRAIN, 0f)?.toDouble()?.takeIf { it > 0 }, hours) {
            log("Battery: 10% lasts about ${(it * 10 / MINUTE_MS).roundToInt()} min")
            store?.edit { putFloat(KEY_DRAIN, it.toFloat()) }
        }
    }

    init {
        session.modes = local.value.support.modes
        scope.launch {
            combine(
                budsArriving, buds.map { it.connection }.distinctUntilChanged(), local.map { it.selected?.address to it.support.controls }.distinctUntilChanged(),
            ) { _, connection, _ -> connection }.collect { connection ->
                // Asked again, because the phone's news of a change can be a moment late.
                val here = budsOnPhone
                local.update { it.copy(budsOnPhone = here, phoneBattery = it.phoneBattery.takeIf { here }) }
                // The app was started for the widget, and nothing has looked at the paired devices yet.
                if (here && !hasDevice && AutomationService.hasPermission(app)) refreshDevices()
                val controls = local.value.support.controls
                if (here && hasDevice && !controls && connection is Connection.Idle) {
                    session.soundOnly()
                    readPhoneBattery()
                }
                // Android has only now found out what they offer.
                if (here && controls && connection is Connection.SoundOnly) connect()
                if (here && connection is Connection.Failed) readPhoneBattery()
                // Never keep calling buds that were put away. An open connection ends by itself.
                if (!here && (connection is Connection.Trying || connection is Connection.Failed || connection is Connection.SoundOnly)) session.disconnect()
            }
        }
        // Can change from quick settings, while the app stays open.
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION_BATTERY) return onPhoneBattery(intent)
                    if (AutomationService.hasPermission(app)) refreshDevices()
                }
            },
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_UUID)
                addAction(ACTION_BATTERY)
            },
            // Sent by the Bluetooth app, which is another app to Android. Only the system can send these.
            Context.RECEIVER_EXPORTED,
        )
        scope.launch {
            state.map { BatteryClock.lowest(it.battery) to it.buds.reportedMode }.distinctUntilChanged().collectLatest { (reading, mode) ->
                batteryClock.onReading(reading, SystemClock.elapsedRealtime())
                while (true) {
                    _minutesLeft.value = batteryClock.minutesLeft(SystemClock.elapsedRealtime())
                    timeLeft.value = batteryClock.timeLeft(SystemClock.elapsedRealtime(), mode)
                    // Nothing to count down until the next reading.
                    if (timeLeft.value == null) break
                    delay(MINUTE_MS)
                }
            }
        }
    }

    /** What the chosen buds can do. Never late, unlike [state]. */
    val support: Support get() = local.value.support

    /** The settings as they were made, with those the chosen buds can't use. */
    val fullRule: RuleSettings get() = savedRule.value

    val hasDevice: Boolean get() = local.value.selected != null

    val savedAddress: String? get() = prefs.getString(KEY_DEVICE, null)

    fun refreshDevices() {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val on = adapter?.isEnabled == true
        paired = if (on) adapter.bondedDevices.toList() else emptyList()
        val devices = paired.map { PairedDevice(it.address, it.alias ?: it.name ?: "Unnamed device", it.kind()) }
            .sortedWith(compareByDescending<PairedDevice> { it.looksLikeBuds() }.thenBy { it.kind }.thenBy { it.name })
        local.update { old ->
            val kept = devices.find { it.address == (old.selected?.address ?: savedAddress) }
            old.copy(
                bluetoothOn = on,
                devices = devices,
                selected = kept ?: (devices.singleOrNull { it.looksLikeBuds() } ?: devices.singleOrNull { it.kind != DeviceKind.OTHER })
                    .takeUnless { choosing },
            )
        }
        // Not cleared when Bluetooth is off, or the choice would be lost.
        local.value.selected?.let { prefs.edit { putString(KEY_DEVICE, it.address) } }
        followChoice()
    }

    /** Takes up the settings of the chosen buds, and what is known about them by now. */
    private fun followChoice() {
        val changed = savedAddress != _address.value
        if (changed) store = storeFor(savedAddress)
        val support = findSupport()
        if (!changed && support == local.value.support) return
        local.update { it.copy(support = support, phoneBattery = it.phoneBattery.takeUnless { changed }) }
        session.modes = support.modes
        if (changed) {
            _minutesLeft.value = null
            timeLeft.value = null
            batteryClock = newBatteryClock()
            savedRule.value = loadRule()
            room.onBudsChanged()
            TapActivity.setEnabled(app, room.settings.value.tapShortcut)
        }
        _rule.value = savedRule.value.usableWith(support)
        // Last, so whoever is told finds everything else in place.
        _address.value = savedAddress
    }

    /** Remembered, because Android can't always be asked: not while Bluetooth is off or the app has just been started. */
    private fun findSupport(): Support {
        val store = store ?: return Support()
        val device = paired.find { it.address == savedAddress }
        if (Support.isNordBuds3(device?.name)) store.edit { putBoolean(KEY_NORD_3, true) }
        if (device?.kind() == DeviceKind.CONTROLLED) store.edit { putBoolean(KEY_CONTROLS, true) }
        if (store.getBoolean(KEY_NORD_3, false)) return Support.NORD_BUDS_3
        fun code(key: String) = store.getInt(key, NONE).takeIf { it != NONE }
        val modes = NoiseModes(code(KEY_ANC), code(KEY_OFF), code(KEY_TRANSPARENCY))
        return Support(store.getBoolean(KEY_CONTROLS, false), modes, modesLearned = store.contains(KEY_ANC))
    }

    /** For finding out what a code does, before it is known as a mode. Null if the buds went away, which says nothing about the code. */
    suspend fun tryModeCode(raw: Int): Boolean? {
        val accepted = session.setModeAndWait(raw or OTHER_MODE)
        return accepted.takeIf { buds.value.connection is Connection.Ready }
    }

    /** Keeps what someone heard each mode code do on these buds. */
    fun learnModes(modes: NoiseModes) {
        // Hearing nothing this time doesn't undo what was heard before.
        if (modes.known.isEmpty() && support.modes.known.isNotEmpty()) return
        store?.edit {
            putInt(KEY_ANC, modes.anc ?: NONE)
            putInt(KEY_OFF, modes.off ?: NONE)
            putInt(KEY_TRANSPARENCY, modes.transparency ?: NONE)
        }
        log("Noise modes learned: ANC %s, off %s, transparency %s".format(modes.anc, modes.off, modes.transparency))
        followChoice()
    }

    private fun BluetoothDevice.kind(): DeviceKind {
        if (BudsUuids.CONTROL in uuids.orEmpty().map { it.uuid }) return DeviceKind.CONTROLLED
        val type = bluetoothClass?.deviceClass
        val headphones = type in HEADPHONES
        // These makers sell phones, watches and TVs too.
        if (Support.isFamily(name) && (headphones || type == null || type in UNSAID)) return DeviceKind.CONTROLLED
        return if (headphones) DeviceKind.SOUND else DeviceKind.OTHER
    }

    private fun onPhoneBattery(intent: Intent) {
        val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        if (device == null || device.address != savedAddress) return
        showPhoneBattery(intent.getIntExtra(EXTRA_BATTERY, NONE))
    }

    /** Android has this figure but no official way to ask for it, so it may be refused. Then the buds just show none. */
    private fun readPhoneBattery() {
        val device = paired.find { it.address == savedAddress } ?: return
        try {
            showPhoneBattery(BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(device) as? Int ?: return)
        } catch (e: ReflectiveOperationException) {
            log("The phone doesn't share the battery level: ${e.javaClass.simpleName}")
        }
    }

    private fun showPhoneBattery(percent: Int) = local.update { it.copy(phoneBattery = percent.takeIf { level -> level in 0..100 }) }

    fun select(device: PairedDevice?) {
        session.disconnect()
        choosing = device == null
        prefs.edit { putString(KEY_DEVICE, device?.address) }
        local.update { it.copy(selected = device, lastSent = null, heard = emptyMap()) }
        followChoice()
    }

    /** Does nothing until the phone plays through the buds. See [budsOnPhone]. */
    fun connect() {
        val device = paired.find { it.address == local.value.selected?.address } ?: return
        if (!budsOnPhone) return log("Not connecting yet: the phone isn't playing through the buds")
        // Buds of other makes must never be sent our commands: there is no telling what they would do.
        if (!local.value.support.controls) return session.soundOnly()
        log("Mybuds ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        log("Buds model: ${device.name}")
        session.connect(linksFor(device))
    }

    private fun bluetoothLinks(device: BluetoothDevice): List<() -> BudsLink> {
        val offered = device.uuids.orEmpty().map { it.uuid }
        log("Services offered: ${offered.joinToString().ifEmpty { "none listed" }}")

        // The phone's own earbuds service often holds this channel. Being refused also closes its
        // connection for a while, so trying again soon after gets through.
        if (BudsUuids.CONTROL in offered) {
            return CONTROL_WAITS_MS.map { wait ->
                { RfcommLink(device, BudsUuids.CONTROL, "Classic, control channel", scope, wait) as BudsLink }
            }
        }

        // Services the buds list come first; the rest are still worth a try.
        val serial = listOf(
            BudsUuids.CONTROL to "Classic, control channel",
            BudsUuids.SERIAL to "Classic, serial port",
            BudsUuids.VENDOR_SERIAL to "Classic, vendor port",
        ).sortedByDescending { it.first in offered }
        return serial.map { (uuid, label) ->
            { RfcommLink(device, uuid, label, scope) as BudsLink }
        } + { GattLink(app, device, ::log) }
    }

    fun disconnect() = session.disconnect()

    fun sendMode(code: Int) {
        local.update { it.copy(lastSent = code) }
        session.setMode(code)
    }

    fun recordHeard(code: Int, heard: Heard) {
        local.update { it.copy(heard = it.heard + (code to heard)) }
        log("HEARD code %02X = %s".format(code, heard.label))
    }

    /** Changes the mode without marking it as a test, unlike [sendMode]. */
    suspend fun setMode(code: Int): Boolean = session.setModeAndWait(code)

    /** The mode to go back to, kept because the buds may be put away while in transparency. */
    var modeToRestore: Int?
        get() = store?.getInt(KEY_RESTORE, NONE)?.takeIf { it != NONE }
        set(value) { store?.edit { putInt(KEY_RESTORE, value ?: NONE) } }

    suspend fun readMode(): Int? = session.readMode()

    fun refreshBattery() {
        session.refreshBattery()
        if (buds.value.connection !is Connection.Ready) readPhoneBattery()
    }

    fun checkFeatures() = session.checkFeatures()

    /** Remembers an app that has played media, so it can be offered in the app list. */
    fun sawApp(packageName: String) {
        if (local.value.apps.any { it.packageName == packageName }) return
        val known = prefs.getStringSet(KEY_APPS, emptySet()).orEmpty() + packageName
        prefs.edit { putStringSet(KEY_APPS, known) }
        local.update { it.copy(apps = loadApps()) }
    }

    private fun loadApps(): List<MediaApp> = prefs.getStringSet(KEY_APPS, emptySet()).orEmpty().mapNotNull {
        try {
            val info = app.packageManager.getApplicationInfo(it, 0)
            MediaApp(it, app.packageManager.getApplicationLabel(info).toString())
        } catch (_: PackageManager.NameNotFoundException) {
            null // Uninstalled since.
        }
    }.sortedBy { it.name.lowercase() }

    fun updateRule(rule: RuleSettings) {
        store?.edit {
            putBoolean(KEY_PAUSE, rule.switchOnPause)
            putBoolean(KEY_RESUME, rule.restoreOnResume)
            putLong(KEY_DELAY, rule.pauseDelayMs)
            putStringSet(KEY_IGNORED, rule.ignoredApps)
            putBoolean(KEY_CALLS, rule.duringCalls)
            putInt(KEY_LOW_BATTERY, rule.lowBatteryPercent)
            putInt(KEY_CONNECT_MODE, rule.modeOnConnect ?: NONE)
            putStringSet(KEY_APP_SOUNDS, rule.appSounds.mapTo(HashSet()) { "${it.key}=${it.value}" })
            putInt(KEY_OTHER_SOUND, rule.otherAppsSound ?: NONE)
            putBoolean(KEY_SAFE_VOLUME, rule.safeVolume)
            putInt(KEY_SAFE_PERCENT, rule.safeVolumePercent)
            putBoolean(KEY_SPEAKER_GUARD, rule.speakerGuard)
            putBoolean(KEY_WARN_TIME, rule.warnTimeLeft)
        }
        savedRule.value = rule
        _rule.value = rule.usableWith(local.value.support)
    }

    private fun loadRule(): RuleSettings {
        val defaults = RuleSettings()
        val prefs = store ?: return defaults
        fun getOptional(key: String) = prefs.getInt(key, NONE).takeIf { it != NONE }
        return RuleSettings(
            prefs.getBoolean(KEY_PAUSE, defaults.switchOnPause),
            prefs.getBoolean(KEY_RESUME, defaults.restoreOnResume),
            prefs.getLong(KEY_DELAY, defaults.pauseDelayMs),
            prefs.getStringSet(KEY_IGNORED, defaults.ignoredApps).orEmpty().toSet(),
            prefs.getBoolean(KEY_CALLS, defaults.duringCalls),
            prefs.getInt(KEY_LOW_BATTERY, defaults.lowBatteryPercent),
            getOptional(KEY_CONNECT_MODE),
            prefs.getStringSet(KEY_APP_SOUNDS, emptySet()).orEmpty()
                .associate { it.substringBefore('=') to it.substringAfter('=').toInt() },
            getOptional(KEY_OTHER_SOUND),
            prefs.getBoolean(KEY_SAFE_VOLUME, defaults.safeVolume),
            prefs.getInt(KEY_SAFE_PERCENT, defaults.safeVolumePercent),
            prefs.getBoolean(KEY_SPEAKER_GUARD, defaults.speakerGuard),
            prefs.getBoolean(KEY_WARN_TIME, defaults.warnTimeLeft),
        )
    }

    private fun SharedPreferences.edit(change: SharedPreferences.Editor.() -> Unit) = edit().apply(change).apply()

    fun log(line: String) {
        val stamped = "${LocalTime.now().format(clock)}  $line"
        local.update { it.copy(log = (it.log + stamped).takeLast(MAX_LOG)) }
        if (BuildConfig.DEBUG) Log.d("Mybuds", line)
    }

    private fun PairedDevice.looksLikeBuds() = name.contains("buds", ignoreCase = true)

    private fun storeFor(address: String?) =
        address?.let { app.getSharedPreferences("buds_" + it.replace(':', '_'), Context.MODE_PRIVATE) }

    /** Up to 0.16 there was one set of settings, and only the Nord Buds 3 to use it with. */
    private fun splitSettings(prefs: SharedPreferences) {
        if (prefs.contains(KEY_SPLIT)) return
        val own = prefs.all.filterKeys { it in OWN_KEYS || Room.isOwn(it) }
        storeFor(prefs.getString(KEY_DEVICE, null))?.edit()?.run {
            for ((key, value) in own) when (value) {
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is Set<*> -> putStringSet(key, value.filterIsInstanceTo(HashSet<String>()))
            }
            putBoolean(KEY_NORD_3, true)
            // Safely stored before the originals go.
            if (!commit()) return
        }
        prefs.edit {
            own.keys.forEach(::remove)
            putBoolean(KEY_SPLIT, true)
        }
    }

    private companion object {
        val UNSAID = setOf(BluetoothClass.Device.Major.UNCATEGORIZED, BluetoothClass.Device.AUDIO_VIDEO_UNCATEGORIZED)
        const val KEY_SPLIT = "settings_per_buds"
        const val KEY_CONTROLS = "takes_commands"
        const val KEY_NORD_3 = "nord_buds_3"
        const val KEY_ANC = "code_anc"
        const val KEY_OFF = "code_off"
        const val KEY_TRANSPARENCY = "code_transparency"

        // Sent by every Android this runs on, but left out of the official list.
        const val ACTION_BATTERY = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        const val EXTRA_BATTERY = "android.bluetooth.device.extra.BATTERY_LEVEL"
        val HEADPHONES = setOf(
            BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
            BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE,
        )
        const val MAX_LOG = 1_000
        const val NONE = -1
        val CONTROL_WAITS_MS = listOf(0L, 500L, 1_500L, 3_000L)
        const val KEY_DEVICE = "device"
        const val KEY_PAUSE = "switch_on_pause"
        const val KEY_RESUME = "restore_on_resume"
        const val KEY_DELAY = "pause_delay_ms"
        const val KEY_IGNORED = "ignored_apps"
        const val KEY_CALLS = "during_calls"
        const val KEY_LOW_BATTERY = "low_battery_percent"
        const val KEY_CONNECT_MODE = "mode_on_connect"
        const val KEY_APP_SOUNDS = "app_sounds"
        const val KEY_OTHER_SOUND = "other_apps_sound"
        const val KEY_SAFE_VOLUME = "safe_volume"
        const val KEY_SAFE_PERCENT = "safe_volume_percent"
        const val KEY_SPEAKER_GUARD = "speaker_guard"
        const val KEY_WARN_TIME = "warn_time_left"
        const val KEY_DRAIN = "ms_per_percent"
        const val MINUTE_MS = 60_000L
        const val KEY_RESTORE = "mode_to_restore"
        const val KEY_APPS = "media_apps"
        val OWN_KEYS = setOf(
            KEY_PAUSE, KEY_RESUME, KEY_DELAY, KEY_IGNORED, KEY_CALLS, KEY_LOW_BATTERY, KEY_CONNECT_MODE, KEY_APP_SOUNDS, KEY_OTHER_SOUND,
            KEY_SAFE_VOLUME, KEY_SAFE_PERCENT, KEY_SPEAKER_GUARD, KEY_WARN_TIME, KEY_DRAIN, KEY_RESTORE,
        )
    }
}
