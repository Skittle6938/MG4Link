package com.mg4play.carplay.logging

import android.app.Application
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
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
            "phoneName=Alice iPhone, certSerial=0123456789ABCDEF peer=AA:BB:CC:DD:EE:FF alt=11-22-33-44-55-66"
        val clean = Mg4PlayLog.redact(raw)

        assertFalse(clean.contains("Secret1234!"))
        assertFalse(clean.contains("abc999"))
        assertFalse(clean.contains("JsonPass"))
        assertFalse(clean.contains("Alice"))
        assertFalse(clean.contains("iPhone"))
        assertFalse(clean.contains("0123456789ABCDEF"))
        assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(clean.contains("11-22-33-44-55-66"))
        assertTrue(clean.contains("passphrase=<redacted>"))
        assertTrue(clean.contains("psk=<redacted>"))
        assertTrue(clean.contains("\"password\": <redacted>"))
        assertTrue(clean.contains("phoneName=<redacted>"))
        assertTrue(clean.contains("certSerial=<redacted>"))
        assertTrue(clean.contains("peer=<mac>"))
        assertTrue(clean.contains("alt=<mac>"))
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
}
