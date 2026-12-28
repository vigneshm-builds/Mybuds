package com.mybuds

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.os.ParcelUuid
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import com.mybuds.automation.AutomationService
import com.mybuds.automation.RuleSettings
import com.mybuds.link.BudsUuids
import com.mybuds.protocol.ANC_MODE
import com.mybuds.protocol.Command
import com.mybuds.protocol.OFF_MODE
import com.mybuds.protocol.TRANSPARENCY_MODE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.time.Duration

/** Buds other than the Nord Buds 3. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xhdpi")
class OtherBudsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = RuntimeEnvironment.getApplication() as MybudsApp
    private val hub = app.hub
    private val adapter = app.getSystemService(BluetoothManager::class.java).adapter
    private val audio = app.getSystemService(AudioManager::class.java)
    private val sound = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
    private var links = 0

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(adapter).setEnabled(true)
        shadowOf(audio).addOutputDevice(sound, true)
    }

    private fun pass(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))

    private fun pair(vararg devices: Pair<String, String>): List<BluetoothDevice> {
        val all = devices.map { (address, name) -> adapter.getRemoteDevice(address).also { shadowOf(it).setName(name) } }
        shadowOf(adapter).setBondedDevices(all.toSet())
        hub.refreshDevices()
        return all
    }

    private fun choose(name: String, address: String = "00:11:22:33:44:66", fake: FakeBuds? = null): BluetoothDevice {
        val device = pair(address to name).single()
        hub.linksFor = { links++; if (fake == null) emptyList() else listOf({ fake }) }
        hub.select(PairedDevice(address, name))
        pass(0)
        return device
    }

    private fun service(test: (AutomationService) -> Unit) {
        val service = Robolectric.buildService(AutomationService::class.java).create().startCommand(0, 1)
        pass(2)
        test(service.get())
        service.destroy()
    }

    private fun media(playing: Boolean) {
        val music = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        shadowOf(audio).setActivePlaybackConfigurationsFor(if (playing) listOf(music) else emptyList(), true)
        pass(5)
    }

    @Test fun `tells the models apart by name`() {
        for (name in listOf("OnePlus Nord Buds 3", "Sam's OnePlus Nord Buds 3", "nord buds 3")) assertTrue(name, Support.isNordBuds3(name))
        for (name in listOf("OnePlus Nord Buds 3 Pro", "OnePlus Nord Buds 3r", "OnePlus Nord Buds 3 r", "OnePlus Nord Buds 2", "OnePlus Buds 3", null)) {
            assertFalse("$name", Support.isNordBuds3(name))
        }
        for (name in listOf("OnePlus Buds 4", "OPPO Enco Air3 Pro", "realme Buds Air 6")) assertTrue(name, Support.isFamily(name))
        for (name in listOf("WF-1000XM5", "Galaxy Buds3 Pro", "Pixel Buds Pro", "AirPods Pro", "Encore", null)) assertFalse("$name", Support.isFamily(name))
    }

    @Test fun `buds of another make are never called, whatever ports they offer`() {
        val device = pair("00:11:22:33:44:66" to "Galaxy Buds3 Pro").single()
        shadowOf(device).setUuids(arrayOf(ParcelUuid(BudsUuids.SERIAL), ParcelUuid(BudsUuids.VENDOR_SERIAL)))
        choose("Galaxy Buds3 Pro", fake = FakeBuds("wrong"))
        hub.connect()
        pass(30)
        assertEquals(Connection.SoundOnly, hub.buds.value.connection)
        assertEquals(0, links)
        shadowOf(audio).removeOutputDevice(sound, true)
        pass(1)
        assertEquals(Connection.Idle, hub.buds.value.connection)
    }

    @Test fun `buds with the control service can be controlled whatever they are called`() {
        val device = pair("00:11:22:33:44:66" to "My favourites").single()
        shadowOf(device).setUuids(arrayOf(ParcelUuid(BudsUuids.CONTROL)))
        choose("My favourites", fake = FakeBuds("good"))
        hub.connect()
        pass(3)
        assertEquals(Connection.Ready("good"), hub.buds.value.connection)
        // Known from now on, also before Android can be asked.
        assertTrue(BudsHub(app).state.value.support.controls)
    }

    @Test fun `each mode is sent in the code these buds use`() {
        val fake = FakeBuds("pro").apply { mode = 1 }
        choose("OnePlus Nord Buds 3 Pro", fake = fake)
        hub.learnModes(NoiseModes(anc = 1, off = 4, transparency = 2))
        hub.updateRule(RuleSettings(switchOnPause = true))
        service {
            media(playing = true)
            media(playing = false)
            assertEquals(2, fake.mode)
            assertEquals(TRANSPARENCY_MODE, hub.buds.value.reportedMode)
            media(playing = true)
            assertEquals(1, fake.mode)
            hub.quickMode.to(OFF_MODE)
            pass(2)
            assertEquals(4, fake.mode)
        }
    }

    @Test fun `a mode Mybuds has no name for is put back after a pause`() {
        val fake = FakeBuds("pro").apply { mode = 8 }
        choose("OnePlus Nord Buds 3 Pro", fake = fake)
        hub.learnModes(NoiseModes(anc = 1, off = 4, transparency = 2))
        hub.updateRule(RuleSettings(switchOnPause = true))
        service {
            media(playing = true)
            media(playing = false)
            assertEquals(2, fake.mode)
            media(playing = true)
            assertEquals(8, fake.mode)
        }
    }

    @Test fun `no mode is sent to a model that hasn't been listened to`() {
        val fake = FakeBuds("new")
        choose("realme Buds Air 6", fake = fake)
        hub.updateRule(RuleSettings(switchOnPause = true, duringCalls = true, modeOnConnect = ANC_MODE, speakerGuard = true))
        service {
            assertEquals(Connection.Ready("new"), hub.buds.value.connection)
            media(playing = true)
            media(playing = false)
            hub.quickMode.to(TRANSPARENCY_MODE)
            pass(2)
            assertEquals("Open Mybuds to set up noise modes", hub.quickMode.state.value.problem)
            assertFalse(Command.MODE_SET in fake.received)
        }
    }

    @Test fun `the speaker guard works on buds of any make and then the service stops`() {
        choose("WF-1000XM5")
        var now = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        hub.speakerGuard.outputs = { listOf(now) }
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 9, 0)
        hub.updateRule(RuleSettings(speakerGuard = true))
        service { service ->
            pass(300)
            assertFalse(shadowOf(service).isStoppedBySelf)
            now = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            shadowOf(audio).removeOutputDevice(sound, true)
            pass(5)
            assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            pass(70)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
        assertEquals(0, links)
    }

    @Test fun `warns by the battery level the phone knows`() {
        val device = choose("WF-1000XM5")
        hub.updateRule(RuleSettings(lowBatteryPercent = 20))
        service {
            fun level(percent: Int) {
                app.sendBroadcast(
                    Intent("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED").putExtra(BluetoothDevice.EXTRA_DEVICE, device)
                        .putExtra("android.bluetooth.device.extra.BATTERY_LEVEL", percent),
                )
                pass(1)
            }
            level(80)
            assertEquals(80, hub.state.value.battery?.whole?.percent)
            // Their maker's hours aren't known, and those of the Nord Buds 3 would be wrong.
            assertNull(hub.state.value.timeLeft)
            level(20)
            val shown = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
            assertTrue(shown.any { it.extras.getString("android.title") == "Buds battery at 20%" })
            level(-1)
            assertNull(hub.state.value.battery)
        }
    }

    @Test fun `each pair keeps its own settings`() {
        val (first, second) = pair("00:11:22:33:44:55" to "OnePlus Nord Buds 3", "00:11:22:33:44:66" to "WF-1000XM5")
        hub.select(PairedDevice(first.address, "one"))
        hub.updateRule(RuleSettings(switchOnPause = true, safeVolume = true))
        hub.modeToRestore = ANC_MODE
        hub.select(PairedDevice(second.address, "two"))
        assertEquals(RuleSettings(), hub.rule.value)
        assertNull(hub.modeToRestore)
        hub.updateRule(RuleSettings(speakerGuard = true))
        hub.select(PairedDevice(first.address, "one"))
        assertEquals(RuleSettings(switchOnPause = true, safeVolume = true), hub.rule.value)
        assertEquals(ANC_MODE, hub.modeToRestore)
    }

    @Test fun `the service for one pair ends when another is chosen`() {
        val (first, second) = pair("00:11:22:33:44:55" to "OnePlus Nord Buds 3", "00:11:22:33:44:66" to "WF-1000XM5")
        hub.linksFor = { listOf({ FakeBuds("good") }) }
        hub.select(PairedDevice(first.address, "one"))
        hub.updateRule(RuleSettings(switchOnPause = true))
        service { service ->
            hub.select(PairedDevice(second.address, "two"))
            pass(1)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test fun `settings from before are kept, even for buds that were renamed`() {
        app.getSharedPreferences("mybuds", Context.MODE_PRIVATE).edit().clear()
            .putString("device", "00:11:22:33:44:77").putBoolean("switch_on_pause", true).putInt("low_battery_percent", 20)
            .putStringSet("app_sounds", setOf("music=5")).putFloat("ms_per_percent", 300_000f).putInt("mode_to_restore", 1)
            .putBoolean("room_tap", true).putInt("room_old_tap_1", 6).commit()
        val updated = BudsHub(app)
        assertEquals(RuleSettings(switchOnPause = true, lowBatteryPercent = 20, appSounds = mapOf("music" to 5)), updated.rule.value)
        assertEquals(1, updated.modeToRestore)
        assertTrue(updated.room.settings.value.tapShortcut)
        assertEquals(Support.NORD_BUDS_3, updated.state.value.support)
        // And only once.
        updated.updateRule(RuleSettings(speakerGuard = true))
        assertEquals(RuleSettings(speakerGuard = true), BudsHub(app).rule.value)
    }

    @Test fun `headphones are chosen by themselves only when there is one pair`() {
        fun headphones(address: String, name: String) = adapter.getRemoteDevice(address).also {
            shadowOf(it).setName(name)
            val kind = BluetoothClass::class.java.getDeclaredConstructor(Int::class.java).newInstance(BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES)
            shadowOf(it).setBluetoothClass(kind)
        }
        val watch = adapter.getRemoteDevice("00:11:22:33:44:01").also { shadowOf(it).setName("Watch") }
        val one = headphones("00:11:22:33:44:02", "WH-1000XM5")
        shadowOf(adapter).setBondedDevices(setOf(watch, one, headphones("00:11:22:33:44:03", "Bose QC")))
        hub.refreshDevices()
        assertNull(hub.state.value.selected)
        shadowOf(adapter).setBondedDevices(setOf(watch, one))
        hub.refreshDevices()
        pass(0)
        assertEquals("WH-1000XM5", hub.state.value.selected?.name)
    }

    private fun tap(text: String) {
        compose.onAllNodes(hasText(text) and hasClickAction()).onFirst().performClick()
        compose.waitForIdle()
    }

    /** Waits in a screen run on the clock of the test rule, and those of the buds on Android's. */
    private fun settle() = repeat(5) {
        pass(1)
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    @Test fun `noise modes are learned by listening`() {
        val fake = FakeBuds("pro", accepted = setOf(2, 4, 8)).apply { mode = 8 }
        choose("OnePlus Nord Buds 3 Pro", fake = fake)
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            tap("Set up")
            tap("Start")
            settle()
            // They turn down the first code, so the first question is about the second.
            assertEquals(2, fake.mode)
            tap("The room, loud and clear")
            settle()
            assertEquals(4, fake.mode)
            tap("Like earplugs with nothing on")
            settle()
            tap("Quieter than without buds")
            compose.onNodeWithText("Your buds are set up").assertIsDisplayed()
            assertEquals(NoiseModes(anc = 8, off = 4, transparency = 2), hub.state.value.support.modes)
            tap("Done")
            tap("Transparency")
            settle()
            assertEquals(2, fake.mode)
        }
    }

    @Test fun `buds of another make show only what works with them`() {
        choose("WF-1000XM5")
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText("Connected").assertIsDisplayed()
            for (text in listOf("Sound", "Touch", "ANC", "Find my buds", "Connect now", "Set up")) compose.onAllNodesWithText(text).assertCountEquals(0)
            tap("Automations")
            compose.onNodeWithText("Safe starting volume").assertIsDisplayed()
            for (text in listOf("Noise mode", "When media pauses", "When you're in a call", "When an app plays")) compose.onAllNodesWithText(text).assertCountEquals(0)
        }
    }

    private fun deviceOf(type: Int) = BluetoothClass::class.java.getDeclaredConstructor(Int::class.java).newInstance(type)

    @Test fun `a phone or TV of the same make isn't taken for buds`() {
        val phone = adapter.getRemoteDevice("00:11:22:33:44:01").also { shadowOf(it).setName("OnePlus Nord CE4") }
        shadowOf(phone).setBluetoothClass(deviceOf(BluetoothClass.Device.PHONE_SMART))
        shadowOf(adapter).setBondedDevices(setOf(phone))
        hub.refreshDevices()
        pass(0)
        assertEquals(DeviceKind.OTHER, hub.state.value.devices.single().kind)
        assertNull(hub.state.value.selected)
    }

    @Test fun `buds of another make are found again when the app is started for the widget`() {
        choose("WF-1000XM5")
        val started = BudsHub(app)
        pass(1)
        assertEquals(Connection.SoundOnly, started.buds.value.connection)
    }

    @Test fun `losing the buds while learning keeps what was known`() {
        val fake = FakeBuds("pro")
        choose("OnePlus Nord Buds 3 Pro", fake = fake)
        val known = NoiseModes(anc = 1, off = 4, transparency = 2)
        hub.learnModes(known)
        ActivityScenario.launch(MainActivity::class.java).use {
            settle()
            compose.onNodeWithContentDescription("Settings").performClick()
            tap("Set up noise modes")
            tap("Start")
            settle()
            tap("The room, loud and clear")
            hub.linksFor = { emptyList() }
            fake.close()
            settle()
            assertEquals(known, hub.support.modes)
            compose.onAllNodesWithText("Your buds are set up").assertCountEquals(0)
        }
    }

    @Test fun `a page waits for the buds before saying they don't offer something`() {
        val note = "These buds don't offer this to Mybuds."
        val silent = FakeBuds("new", ignores = setOf(Command.SWITCHES, Command.EQ_GET, Command.CUSTOM_EQ, Command.BASS_GET))
        choose("realme Buds T100")
        hub.linksFor = { emptyList() }
        ActivityScenario.launch(MainActivity::class.java).use {
            tap("Sound")
            repeat(2) { settle() }
            compose.onAllNodesWithText(note).assertCountEquals(0)
            hub.linksFor = { listOf({ silent }) }
            hub.connect()
            pass(1)
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
            assertEquals(Connection.Ready("new"), hub.buds.value.connection)
            compose.onAllNodesWithText(note).assertCountEquals(0)
            repeat(2) { settle() }
            compose.onNodeWithText(note).assertIsDisplayed()
        }
    }
}
