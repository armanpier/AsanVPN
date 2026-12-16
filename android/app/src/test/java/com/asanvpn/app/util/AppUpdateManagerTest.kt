package com.asanvpn.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun buildUpdateApkFilename_neverUsesGenericUpdateNameAndSeparatesEditions() {
        assertEquals(
            "AsanVPN-TV-v1.3.96.apk",
            AppUpdateManager.buildUpdateApkFilename("1.3.96-TV", isTv = true)
        )
        assertEquals(
            "AsanVPN-TV-v1.3.96.apk",
            AppUpdateManager.buildUpdateApkFilename("v1.3.96", isTv = true)
        )
        assertEquals(
            "AsanVPN-TV.apk",
            AppUpdateManager.buildUpdateApkFilename(null, isTv = true)
        )

        assertEquals(
            "AsanVPN-v1.3.96.apk",
            AppUpdateManager.buildUpdateApkFilename("1.3.96", isTv = false)
        )
        assertEquals(
            "AsanVPN.apk",
            AppUpdateManager.buildUpdateApkFilename("", isTv = false)
        )
    }

    @Test
    fun isCompatibleUpdateUrl_blocksCrossEditionAndStaleRedirectUrls() {
        // Valid TV URLs
        assertTrue(
            AppUpdateManager.isCompatibleUpdateUrl(
                "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download/tv?abi=armeabi-v7a&edition=tv",
                isTv = true
            )
        )
        assertTrue(
            AppUpdateManager.isCompatibleUpdateUrl(
                "https://github.com/armanpier/AsanVPN/releases/download/v1.3.96/AsanVPN-TV-v1.3.96-armeabi-v7a.apk",
                isTv = true
            )
        )

        // Cloudflare stale 302 redirect targets that must be blocked on TV
        assertFalse(
            AppUpdateManager.isCompatibleUpdateUrl(
                "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download?abi=armeabi-v7a&edition=mobile",
                isTv = true
            )
        )
        assertFalse(
            AppUpdateManager.isCompatibleUpdateUrl(
                "https://asanvpn-dashboard.armanpier-oxvrx.arvanedge.ir/download?abi=tv",
                isTv = true
            )
        )
        assertFalse(
            AppUpdateManager.isCompatibleUpdateUrl(
                "https://github.com/armanpier/AsanVPN/releases/download/v1.3.96/AsanVPN-v1.3.96-armeabi-v7a.apk",
                isTv = true
            )
        )

        // Mobile must reject TV URLs
        assertFalse(
            AppUpdateManager.isCompatibleUpdateUrl(
                "http://85.202.207.115/download/tv?abi=universal&edition=tv",
                isTv = false
            )
        )
        assertTrue(
            AppUpdateManager.isCompatibleUpdateUrl(
                "http://85.202.207.115/download?abi=arm64-v8a&edition=mobile",
                isTv = false
            )
        )
    }

    @Test
    fun isCompatibleContentDisposition_blocksMismatchedApkFilenames() {
        assertTrue(
            AppUpdateManager.isCompatibleContentDisposition(
                "attachment; filename=\"AsanVPN-TV-v1.3.96-armeabi-v7a.apk\"",
                isTv = true
            )
        )
        assertFalse(
            AppUpdateManager.isCompatibleContentDisposition(
                "attachment; filename=\"AsanVPN-v1.3.96-armeabi-v7a.apk\"",
                isTv = true
            )
        )
        assertFalse(
            AppUpdateManager.isCompatibleContentDisposition(
                "attachment; filename=\"AsanVPN-TV-v1.3.96-universal.apk\"",
                isTv = false
            )
        )
        assertTrue(
            AppUpdateManager.isCompatibleContentDisposition(
                "attachment; filename=\"AsanVPN-v1.3.96-arm64-v8a.apk\"",
                isTv = false
            )
        )
    }

    @Test
    fun isCompatibleEditionResponse_and_isMatchingPackageName_failClosed() {
        assertTrue(AppUpdateManager.isCompatibleEditionResponse("tv", isTv = true))
        assertFalse(AppUpdateManager.isCompatibleEditionResponse("mobile", isTv = true))
        assertFalse(AppUpdateManager.isCompatibleEditionResponse(null, isTv = true))

        assertTrue(AppUpdateManager.isCompatibleEditionResponse("mobile", isTv = false))
        assertTrue(AppUpdateManager.isCompatibleEditionResponse(null, isTv = false))
        assertFalse(AppUpdateManager.isCompatibleEditionResponse("tv", isTv = false))

        assertTrue(AppUpdateManager.isMatchingPackageName("com.asanvpn.app.tv", "com.asanvpn.app.tv"))
        assertFalse(AppUpdateManager.isMatchingPackageName("com.asanvpn.app", "com.asanvpn.app.tv"))
        assertFalse(AppUpdateManager.isMatchingPackageName(null, "com.asanvpn.app.tv"))
        assertFalse(AppUpdateManager.isMatchingPackageName("", "com.asanvpn.app.tv"))
    }
}
