package com.andrerinas.openheadunit.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import android.os.Parcelable
import android.os.UserManager
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.AapService
import com.andrerinas.openheadunit.connection.UsbBounceGuard
import com.andrerinas.openheadunit.main.MainActivity
import com.andrerinas.openheadunit.utils.OemAndroidAutoBlocker
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowContextImpl

/**
 * MG4Link while the car starts, before its Android profile is unlocked: only the parts marked
 * directBootAware run (the USB screen, the start and Bluetooth receivers), and the settings in the
 * normal, credential-encrypted storage can't be read yet. A phone plugged in at that moment
 * crashed MG4Link at each start (beta29).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = DirectBootTest.LockedApp::class, shadows = [DirectBootTest.LockedStorage::class])
class DirectBootTest {

    /** MG4Link started by the car before the profile is unlocked. */
    class LockedApp : App() {
        override fun onCreate() {
            setUnlocked(this, false)
            // Needed below Android 13 for MG4Link's own receiver: the app declares it (androidx adds
            // it to the manifest) and the car grants it at install, Robolectric grants nothing.
            shadowOf(this).grantPermissions("$packageName.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            super.onCreate()
        }
    }

    /** The normal storage refuses settings until the profile is unlocked, as on the car (Robolectric doesn't). */
    @Implements(className = "android.app.ContextImpl", isInAndroidSdk = false)
    class LockedStorage : ShadowContextImpl() {
        @RealObject private lateinit var context: Context

        @Implementation
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            check(context.isDeviceProtectedStorage || isUnlocked(context)) {
                "SharedPreferences in credential encrypted storage are not available until after user is unlocked"
            }
            return super.getSharedPreferences(name, mode)
        }
    }

    companion object {
        fun setUnlocked(context: Context, unlocked: Boolean) =
            shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(unlocked)

        fun isUnlocked(context: Context): Boolean = context.getSystemService(UserManager::class.java).isUserUnlocked
    }

    private val app: App get() = RuntimeEnvironment.getApplication() as App

    @After
    fun tearDown() = UsbBounceGuard.reset()

    /** A phone on the car's USB port (Google's vendor id); product 0x2D01 once in Android Auto mode. */
    private fun phone(productId: Int): UsbDevice {
        val int = Int::class.javaPrimitiveType!!
        val string = String::class.java
        val device = UsbDevice::class.java.getConstructor(string, int, int, int, int, int, string, string, string, string)
            .newInstance("/dev/bus/usb/001/002", 0x18D1, productId, 0, 0, 0, "Google", "Pixel", "1.0", "0123456789")
        // The ADB interface of a phone with USB debugging on, one of the signs of an Android phone.
        val adb = UsbInterface::class.java.getConstructor(int, int, string, int, int, int).newInstance(0, 0, "ADB", 0xFF, 0x42, 0x01)
        val config = UsbConfiguration::class.java.getConstructor(int, string, int, int).newInstance(1, null, 0x80, 250)
        UsbConfiguration::class.java.getMethod("setInterfaces", Array<Parcelable>::class.java).invoke(config, arrayOf<Parcelable>(adb))
        UsbDevice::class.java.getMethod("setConfigurations", Array<Parcelable>::class.java).invoke(device, arrayOf<Parcelable>(config))
        return device
    }

    private fun attached(device: UsbDevice?) = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
        device?.let { putExtra(UsbManager.EXTRA_DEVICE, it) }
    }

    private fun bluetoothConnected(mac: String) = Intent(BluetoothDevice.ACTION_ACL_CONNECTED)
        .putExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac))

    @Test
    fun `MG4Link starts before the unlock without reading its settings`() {
        assertFalse(isUnlocked(app))
        assertSame(app, App.instance)
        // The storage as the car has it then: the settings can't be read, the device storage can.
        assertThrows(IllegalStateException::class.java) {
            app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
        }
        assertFalse(Settings.isAutoStartOnBootEnabled(app))
        // Blocking the car's own Android Auto needs a setting: skipped, not a crash (beta29).
        OemAndroidAutoBlocker.blockIfEnabled(app, "test")
    }

    @Test
    fun `a phone plugged in before the unlock does not crash MG4Link`() {
        val empty = Robolectric.buildActivity(UsbAttachedActivity::class.java, attached(null)).create().get()
        assertTrue(empty.isFinishing)

        val controller = Robolectric.buildActivity(UsbAttachedActivity::class.java, attached(phone(0x4EE7))).create()
        // USB auto-start off (as it is): nothing more until the unlock.
        assertTrue(controller.get().isFinishing)
        controller.newIntent(attached(phone(0x4EE7)))
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `a phone already in Android Auto mode is handed to the service before the unlock`() {
        val phone = phone(0x2D01)
        shadowOf(app.getSystemService(UsbManager::class.java)).addOrUpdateUsbDevice(phone, true)
        val activity = Robolectric.buildActivity(UsbAttachedActivity::class.java, attached(phone)).create().get()
        assertTrue(activity.isFinishing)
        val service = shadowOf(app).nextStartedService
        assertEquals(AapService::class.java.name, service.component?.className)
        assertEquals(AapService.ACTION_CHECK_USB, service.action)
    }

    @Test
    fun `with USB auto-start on, a phone is switched to Android Auto mode before the unlock too`() {
        Settings.syncAutoStartOnUsbToDeviceStorage(app, true)
        val controller = Robolectric.buildActivity(UsbAttachedActivity::class.java, attached(phone(0x4EE7))).create()
        val ui = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, ui.component?.className)
        // The switch runs on its own thread, then closes the screen.
        repeat(200) {
            if (controller.get().isFinishing) return
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fail("the USB screen stayed open")
    }

    @Test
    fun `the start signals before the unlock wait for it, then start the service`() {
        Settings.syncAutoStartOnBootToDeviceStorage(app, true)
        BootCompleteReceiver().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertNull(shadowOf(app).nextStartedService)

        setUnlocked(app, true)
        BootCompleteReceiver().onReceive(app, Intent(Intent.ACTION_USER_UNLOCKED))
        val service = shadowOf(app).nextStartedService
        assertEquals(AapService::class.java.name, service.component?.className)
        assertTrue(service.getBooleanExtra(BootCompleteReceiver.EXTRA_BOOT_START, false))
    }

    @Test
    fun `a remembered phone's Bluetooth wakes the service for it before the unlock`() {
        val mac = "00:11:22:33:44:55"
        Settings.syncAutoStartBtMacsToDeviceStorage(app, setOf(mac))
        Settings.syncAutoStartOnBootToDeviceStorage(app, true)

        AutoStartReceiver().onReceive(app, bluetoothConnected("66:77:88:99:AA:BB"))
        assertNull(shadowOf(app).nextStartedService)

        AutoStartReceiver().onReceive(app, bluetoothConnected(mac))
        val service = shadowOf(app).nextStartedService
        assertEquals(AapService.ACTION_BT_AUTO_START, service.action)
        assertEquals(mac, service.getStringExtra(AapService.EXTRA_MAC))
    }

    @Test
    fun `with Start with the car off the phone's Bluetooth wakes nothing before the unlock`() {
        val mac = "00:11:22:33:44:55"
        Settings.syncAutoStartBtMacsToDeviceStorage(app, setOf(mac))
        Settings.syncAutoStartOnBootToDeviceStorage(app, false)
        AutoStartReceiver().onReceive(app, bluetoothConnected(mac))
        assertNull(shadowOf(app).nextStartedService)
    }
}
