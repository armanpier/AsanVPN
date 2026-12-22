package com.asanvpn.app

import com.asanvpn.app.widget.AsanVpnWidgetUpdater
import org.junit.Assert.assertEquals
import org.junit.Test

class AsanVpnWidgetTest {

    @Test
    fun `formats bytes and speeds cleanly`() {
        assertEquals("0 B", AsanVpnWidgetUpdater.formatBytes(0L))
        assertEquals("0 B", AsanVpnWidgetUpdater.formatBytes(-100L))
        assertEquals("512 B", AsanVpnWidgetUpdater.formatBytes(512L))
        assertEquals("2 KB", AsanVpnWidgetUpdater.formatBytes(2048L))
        assertEquals("1.5 MB", AsanVpnWidgetUpdater.formatBytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("2.00 GB", AsanVpnWidgetUpdater.formatBytes(2L * 1024L * 1024L * 1024L))
        assertEquals("0 B/s", AsanVpnWidgetUpdater.formatSpeed(0L))
        assertEquals("256 KB/s", AsanVpnWidgetUpdater.formatSpeed(256L * 1024L))
    }
}
