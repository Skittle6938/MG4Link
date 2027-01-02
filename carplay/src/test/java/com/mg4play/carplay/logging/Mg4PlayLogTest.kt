package com.mg4play.carplay.logging

import android.app.Application
import android.content.Context
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class Mg4PlayLogTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        Mg4PlayLog.resetForTests()
    }

    @After
    fun tearDown() {
        Mg4PlayLog.resetForTests()
    }

    @Test
    fun redact_hidesSecretsNamesSerialsAndMacs() {
        val raw = "ssid=MG4 passphrase=\"Secret1234!\" psk=abc999 {\"password\": \"JsonPass\"} " +
            "phoneName=Alice iPhone, certSerial=0123456789ABCDEF mSerialNumber=00008140-00112233445566 " +
            "serialNumber=SER-999 serialId=SID-777 mSerialId=MSID-888 " +
            "peer=AA:BB:CC:DD:EE:FF alt=11-22-33-44-55-66"
        val clean = Mg4PlayLog.redact(raw)

        assertFalse(clean.contains("Secret1234!"))
        assertFalse(clean.contains("abc999"))
        assertFalse(clean.contains("JsonPass"))
        assertFalse(clean.contains("Alice"))
        assertFalse(clean.contains("iPhone"))
        assertFalse(clean.contains("0123456789ABCDEF"))
        assertFalse(clean.contains("00008140-00112233445566"))
        assertFalse(clean.contains("SER-999"))
        assertFalse(clean.contains("SID-777"))
        assertFalse(clean.contains("MSID-888"))
        assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(clean.contains("11-22-33-44-55-66"))
        assertTrue(clean.contains("passphrase=<redacted>"))
        assertTrue(clean.contains("psk=<redacted>"))
        assertTrue(clean.contains("\"password\": <redacted>"))
        assertTrue(clean.contains("phoneName=<redacted>"))
        assertTrue(clean.contains("certSerial=<redacted>"))
        assertTrue(clean.contains("mSerialNumber=<redacted>"))
        assertTrue(clean.contains("serialNumber=<redacted>"))
        assertTrue(clean.contains("serialId=<redacted>"))
        assertTrue(clean.contains("mSerialId=<redacted>"))
        assertTrue(clean.contains("peer=<mac>"))
        assertTrue(clean.contains("alt=<mac>"))
    }

    @Test
    fun redact_hidesRealBnjsmithLogLeaks_usbSerialUnderscoreSnAndSignedBtMacBytes() {
        val usbHostRealDisk =
            "01-02 08:26:25.782  2665  2901 D UsbHostManager: USB device attached: vidpid 6557:0121 mfg/product/ver/serial         /USB DISK 2.0/1.00/90006C50CCA94033 hasAudio/HID/Storage: false/false/true"
        val usbHostRealModem =
            "01-01 10:00:09.649  2665  2901 D UsbHostManager: USB device attached: vidpid 05c6:902d mfg/product/ver/serial Android/MDM9628-MTP _SN:7895E366/3.18/MDM9607 hasAudio/HID/Storage: false/false/false"
        val usbCompactLine =
            "01-01 08:25:10.101 500 510 D UsbHostManager: mfg/product/ver/serial Generic/Drive/1.00/90006C50CCA94033 ok"
        val snLine =
            "01-01 10:00:09.673  2665  2901 D UsbHostManager: Added device UsbDevice[mProductName=MDM9628-MTP _SN:7895E366,mVersion=3.18]"
        val btMacByteLines = listOf(
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : -60",
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : -69",
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : 76",
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : 52",
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : -43",
            "01-02 08:24:51.705  3937  3961 D MirroringControlService_:  =>getAccessoryMac : mAccBluetoothMac[i] : -37",
            "01-01 08:25:10.300 950 960 I MirroringControlService_: mAccBluetoothMac[0] : -60",
        )

        val cleanDisk = Mg4PlayLog.redact(usbHostRealDisk)
        assertFalse(cleanDisk.contains("90006C50CCA94033"))
        assertTrue(cleanDisk.contains("<redacted> hasAudio/HID/Storage: false/false/true"))

        val cleanModem = Mg4PlayLog.redact(usbHostRealModem)
        assertFalse(cleanModem.contains("7895E366"))
        assertFalse(cleanModem.contains("MDM9607"))
        assertTrue(cleanModem.contains("mfg/product/ver/serial <redacted> hasAudio/HID/Storage: false/false/false"))

        val cleanUsbCompact = Mg4PlayLog.redact(usbCompactLine)
        assertFalse(cleanUsbCompact.contains("90006C50CCA94033"))
        assertTrue(cleanUsbCompact.contains("mfg/product/ver/serial <redacted> ok"))

        val cleanSn = Mg4PlayLog.redact(snLine)
        assertFalse(cleanSn.contains("7895E366"))
        assertTrue(cleanSn.contains("_SN:<redacted>"))

        for (line in btMacByteLines) {
            val clean = Mg4PlayLog.redact(line)
            assertFalse("Expected signed byte redacted: $clean", clean.contains("-60") || clean.contains("-69") || clean.contains(": 76") || clean.contains(": 52") || clean.contains("-43") || clean.contains("-37"))
            assertTrue("Expected <redacted> placeholder: $clean", clean.contains(": <redacted>"))
        }
    }

    @Test
    fun memoryRingBuffer_staysBounded() {
        for (idx in 0 until (Mg4PlayLog.MAX_MEMORY_LINES + 50)) {
            Mg4PlayLog.record("I", "Test", "line-$idx")
        }
        val snapshot = Mg4PlayLog.snapshotMemoryLines()
        assertEquals(Mg4PlayLog.MAX_MEMORY_LINES, snapshot.size)
        assertTrue(snapshot.first().endsWith("line-50"))
        assertTrue(snapshot.last().endsWith("line-${Mg4PlayLog.MAX_MEMORY_LINES + 49}"))
    }

    @Test
    fun rotateLogs_deletesOldestFilesBeyondCountLimit() {
        val dir = temp.newFolder("logs")
        for (idx in 0 until 5) {
            val f = File(dir, "${Mg4PlayLog.LOG_FILE_PREFIX}20261231_00000$idx.txt")
            f.writeText("entry $idx")
            f.setLastModified(1_000L * (idx + 1))
        }
        Mg4PlayLog.rotateLogs(dir, maxFiles = 3, maxTotalBytes = 10_000L)
        val remaining = dir.listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(2, remaining.size)
        assertTrue(remaining.all { it.endsWith("03.txt") || it.endsWith("04.txt") })
    }

    @Test
    fun exportLog_prefersUsbRootAndRedactsExtraState() {
        val usbDir = temp.newFolder("usb")
        val dlDir = temp.newFolder("downloads")
        Mg4PlayLog.record("I", "MG4Play", "hello from carplay passphrase=topsecret")

        val result = Mg4PlayLog.exportLog(
            context = context,
            extraState = "phase=CONNECTED password=mywifi peer=11:22:33:44:55:66",
            usbRootsOverride = listOf(usbDir),
            downloadsDirOverride = dlDir,
            includeLogcat = false,
        )

        assertTrue(result.ok)
        assertEquals(Mg4PlayLog.Destination.USB, result.destination)
        val exported = File(result.path)
        assertTrue(exported.exists())
        assertEquals(usbDir.canonicalPath, exported.parentFile?.canonicalPath)
        val text = exported.readText(Charsets.UTF_8)
        assertTrue(text.contains("=== MG4Play Diagnostic Log ==="))
        assertTrue(text.contains("phase=CONNECTED"))
        assertFalse(text.contains("topsecret"))
        assertFalse(text.contains("mywifi"))
        assertFalse(text.contains("11:22:33:44:55:66"))
    }

    @Test
    fun exportLog_fallsBackToDownloadsWhenNoUsbPresent() {
        val dlDir = temp.newFolder("downloads")
        Mg4PlayLog.record("I", "MG4Play", "fallback test line")

        val result = Mg4PlayLog.exportLog(
            context = context,
            extraState = "phase=IDLE",
            usbRootsOverride = emptyList(),
            downloadsDirOverride = dlDir,
            includeLogcat = false,
        )

        assertTrue(result.ok)
        assertEquals(Mg4PlayLog.Destination.DOWNLOADS, result.destination)
        assertTrue(File(result.path).exists())
        assertEquals(dlDir.canonicalPath, File(result.path).parentFile?.canonicalPath)
    }

    @Test
    fun exportLog_skipsRefusingUsbCandidateAndSucceedsOnNext() {
        val blockerFile = temp.newFile("not-a-dir")
        val usbDir = temp.newFolder("usb-ok")
        val dlDir = temp.newFolder("downloads")
        Mg4PlayLog.record("I", "MG4Play", "usb candidate retry test")

        val result = Mg4PlayLog.exportLog(
            context = context,
            extraState = "phase=IDLE",
            usbRootsOverride = listOf(blockerFile, usbDir),
            downloadsDirOverride = dlDir,
            includeLogcat = false,
        )

        assertTrue(result.ok)
        assertEquals(Mg4PlayLog.Destination.USB, result.destination)
        assertEquals(usbDir.canonicalPath, File(result.path).parentFile?.canonicalPath)
        assertTrue(File(result.path).length() > 0L)
    }

    @Test
    fun writeSafelyWithError_writesFullBytesAndRejectsInvalidTarget() {
        val dir = temp.newFolder("safe-write")
        val target = File(dir, "test.txt")
        val bytes = "hello synced usb".toByteArray(Charsets.UTF_8)
        assertNull(Mg4PlayLog.writeSafelyWithError(target, bytes))
        assertEquals(bytes.size.toLong(), target.length())

        // Passing an existing empty directory as target fails cleanly without deleting it.
        val emptyDir = temp.newFolder("empty-dir")
        val err = Mg4PlayLog.writeSafelyWithError(emptyDir, bytes)
        assertNotNull(err)
        assertTrue(emptyDir.exists() && emptyDir.isDirectory)
    }

    @Test
    fun findUsbCandidateDirs_usesMountedRemovableStorageVolumesWithoutCanWritePreFilter() {
        val sm = context.getSystemService(StorageManager::class.java)
        val shadowSm = shadowOf(sm)
        val removableRoot = File(temp.root, "usb-nonexistent-root")
        val internalRoot = File(temp.root, "internal-emulated")
        val owner = Process.myUserHandle()
        val mountedUsb: StorageVolume = StorageVolumeBuilder(
            "1234-ABCD",
            removableRoot,
            "USB Stick",
            owner,
            Environment.MEDIA_MOUNTED,
        )
            .setIsPrimary(false)
            .setIsRemovable(true)
            .setIsEmulated(false)
            .setFsUuid("1234-ABCD")
            .build()
        val unmountedUsb: StorageVolume = StorageVolumeBuilder(
            "9999-EEEE",
            File(temp.root, "usb-unmounted"),
            "Unmounted",
            owner,
            Environment.MEDIA_UNMOUNTED,
        )
            .setIsPrimary(false)
            .setIsRemovable(true)
            .setIsEmulated(false)
            .setFsUuid("9999-EEEE")
            .build()
        val internalVol: StorageVolume = StorageVolumeBuilder(
            "INT-0001",
            internalRoot,
            "Internal",
            owner,
            Environment.MEDIA_MOUNTED,
        )
            .setIsPrimary(true)
            .setIsRemovable(false)
            .setIsEmulated(true)
            .setFsUuid("INT-0001")
            .build()
        shadowSm.addStorageVolume(internalVol)
        shadowSm.addStorageVolume(unmountedUsb)
        shadowSm.addStorageVolume(mountedUsb)

        val candidates = Mg4PlayLog.findUsbCandidateDirs(context)
        assertTrue(candidates.contains(removableRoot))
        assertTrue(candidates.contains(File("/mnt/media_rw/1234-ABCD")))
        assertFalse(candidates.contains(internalRoot))
        assertFalse(candidates.contains(File("/mnt/media_rw/9999-EEEE")))
    }

    @Test
    fun logcatFilter_matchesMg4PlayAndStockCarPlayUsbTags() {
        val matchingSamples = listOf(
            "01-01 12:00:00.001  1234  1234 I MG4PlayCtrl: Accepted incoming AirPlay connection",
            "01-01 12:00:00.002  1234  1234 I MG4PlayUsb0: Wired CarPlay interface up: usb0",
            "01-01 12:00:00.003  1234  1234 I MG4PlayHotspot: MG hotspot is up on 5 GHz",
            "01-01 12:00:00.004  1234  1234 I MG4PlayBonjour: Registered _airplay._tcp",
            "01-01 12:00:00.005  1234  1234 I MG4PlayActivity: Reported CarPlay immersive=true",
            "01-01 12:00:00.006  1234  1234 I MG4PlayRui: Session active",
            "01-01 12:00:00.007  1234  1234 I MG4PlayService: Started",
            "01-01 12:00:00.008  1234  1234 I MG4PlayTileService: Tile ready",
            "01-01 12:00:00.009  1234  1234 I MG4PlayMirror: TX_INIT succeeded",
            "01-01 12:00:00.010   900   910 D UsbCarPlayDevice: onRoleswitchCompleted",
            "01-01 12:00:00.011   900   910 D UsbHAL  : role switch complete",
            "01-01 12:00:00.012   900   910 D ConnectionHandler: ipodout0 attached",
            "01-01 12:00:00.013   950   960 I MirroringControlService: init ok",
            "01-01 12:00:00.014   970   980 I RemoteUIDeviceListener: USB attach port 002",
            "01-01 12:00:00.015   500   510 D UsbHostManager: Added device 05ac:12a8",
            "01-01 12:00:00.016   400   401 I setiface: usb0 up",
            "01-01 12:00:00.017   800   801 I MFISocket: cert read ok",
            "01-01 12:00:00.018   800   801 I iap2TransportService: idle",
            "01-01 12:00:00.019   800   801 I AllgoCarplay: legacy tag",
            "01-01 12:00:00.020   800   801 I MG4L.AaTile: projection tile active",
            "01-01 12:00:00.021   800   801 I MG4L.Media: carplay now playing",
            "01-01 12:00:00.022   800   801 I MG4L.Dock: launching carplay",
            "01-01 12:00:00.023   800   801 I MG4L.Shortcuts: top strip",
            "01-01 12:00:00.024   800   801 I MG4L.Bars: cluster overlay",
            "01-01 12:00:00.025   800   801 I MG4L.Car: source changed",
            "01-01 12:00:00.026   800   801 I MG4L.Boot: boot ready",
            "01-01 12:00:00.027   800   801 E AndroidRuntime: FATAL EXCEPTION: main",
        )
        for (line in matchingSamples) {
            assertTrue("Expected logcat filter to match: $line", Mg4PlayLog.LOGCAT_TAG_FILTER.containsMatchIn(line))
        }

        val noiseSamples = listOf(
            "01-01 12:00:00.100   300   301 D SurfaceFlinger: vsync tick",
            "01-01 12:00:00.101   302   303 I ThermalEngine: temp=42C",
            "01-01 12:00:00.102   304   305 W AudioFlinger: underrun",
            "01-01 12:00:00.103   800   801 I MG4L.ChargeLog: place: Corvus Drive, Brisbane",
            "01-01 12:00:00.104   800   801 I MG4L.Weather: updated: 24° in Brisbane",
        )
        for (line in noiseSamples) {
            assertFalse("Expected logcat filter to ignore noise: $line", Mg4PlayLog.LOGCAT_TAG_FILTER.containsMatchIn(line))
        }
    }

    @Test
    fun filterLogcatLines_retainsMostRecentMatchingTailAndRedacts() {
        val raw = sequence {
            for (i in 0 until 2_500) {
                yield("01-01 12:00:00.000 100 100 D SurfaceFlinger: noise-$i")
                yield("01-01 12:00:00.001 200 200 I MG4PlayCtrl: evt-$i psk=Secret$i peer=AA:BB:CC:DD:EE:FF")
                yield("01-01 12:00:00.002 300 300 D ThermalEngine: noise2-$i")
            }
        }
        val filtered = Mg4PlayLog.filterLogcatLines(raw)
        assertEquals(Mg4PlayLog.MAX_EXPORT_LOGCAT_LINES, filtered.size)
        assertTrue(filtered.first().contains("evt-500"))
        assertTrue(filtered.last().contains("evt-2499"))
        assertTrue(filtered.all { !it.contains("Secret") && !it.contains("AA:BB:CC:DD:EE:FF") })
        assertTrue(filtered.all { it.contains("psk=<redacted>") && it.contains("peer=<mac>") })
    }
}
