package com.andrerinas.openheadunit.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppLogPrivacyTest {

    @Test
    fun `network names are hidden, flags about them are not`() {
        assertEquals("  > Target SSID: [hidden]", AppLog.maskPrivate("  > Target SSID: SAIC_MG"))
        assertEquals("Credentials updated. SSID=[hidden], IP=192.168.33.1", AppLog.maskPrivate("Credentials updated. SSID=My_Home, IP=192.168.33.1"))
        assertEquals("pskLen=10 quotedSsid=false", AppLog.maskPrivate("pskLen=10 quotedSsid=false"))
    }

    @Test
    fun `names registered are hidden wherever they appear`() {
        AppLog.hide("Pixel de Test")
        assertEquals("Connection accepted from [hidden] (12:34:56:XX:XX:XX)",
            AppLog.maskPrivate("Connection accepted from Pixel de Test (12:34:56:AB:CD:EF)"))
    }

    @Test
    fun `a USB serial number is hidden`() {
        assertEquals("UsbDevice[mProductName=edge 60,mVersion=6.01,mSerialNumber=[hidden],mConfigurations=[",
            AppLog.maskPrivate("UsbDevice[mProductName=edge 60,mVersion=6.01,mSerialNumber=ZY22TEST01,mConfigurations=["))
        assertEquals("mSerialNumber=null,", AppLog.maskPrivate("mSerialNumber=null,"))
        assertEquals("Android MDM9628-MTP _SN:[hidden] (VID: 05C6 PID: 902D)",
            AppLog.maskPrivate("Android MDM9628-MTP _SN:0123ABCD (VID: 05C6 PID: 902D)"))
    }

    @Test
    fun `too short a name is left alone`() {
        AppLog.hide("A")
        assertFalse(AppLog.maskPrivate("A line about Android").contains("[hidden]"))
    }
}
