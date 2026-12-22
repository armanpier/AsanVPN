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

    @Test
    fun `computes live speed and totals from traffic delta`() {
        // First sample shows totals immediately with 0 B/s speed
        val first = AsanVpnWidgetUpdater.computeTrafficDisplay(
            nowMs = 10_000L,
            prevMs = 0L,
            prevDownBytes = 0L,
            prevUpBytes = 0L,
            downlinkBytes = 512L * 1024L,
            uplinkBytes = 64L * 1024L
        )
        assertEquals("0 B/s", first[0])
        assertEquals("0 B/s", first[1])
        assertEquals("512 KB", first[2])
        assertEquals("64 KB", first[3])

        // Second sample 2 seconds later computes exact MB/s & KB/s
        val second = AsanVpnWidgetUpdater.computeTrafficDisplay(
            nowMs = 12_000L,
            prevMs = 10_000L,
            prevDownBytes = 512L * 1024L,
            prevUpBytes = 64L * 1024L,
            downlinkBytes = (512L + 2048L) * 1024L,
            uplinkBytes = (64L + 256L) * 1024L
        )
        assertEquals("1.0 MB/s", second[0])
        assertEquals("128 KB/s", second[1])
        assertEquals("2.5 MB", second[2])
        assertEquals("320 KB", second[3])
    }
}
