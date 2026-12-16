package com.asanvpn.app

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.asanvpn.app.data.AuthRevokedException
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.service.AsanVpnService
import com.asanvpn.app.util.SecuritySigner
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRevocationTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val store = linkedMapOf<String, Any?>()

        private inner class Editor : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAllRequested = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { pending[key] = values?.toMutableSet() }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAllRequested = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAllRequested) {
                    store.clear()
                    clearAllRequested = false
                }
                for ((k, v) in pending) {
                    if (v == null) store.remove(k) else store[k] = v
                }
                pending.clear()
            }
        }

        override fun getAll(): MutableMap<String, *> = store.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = store.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class TestContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getPackageName(): String = "com.asanvpn.app"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private data class RecordedRequest(val path: String, val headers: Map<String, String>)
    private data class HttpStubResponse(val code: Int, val body: String)

    private class MiniHttpServer(
        private val handler: (RecordedRequest) -> HttpStubResponse
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        val port: Int get() = serverSocket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"

        private val acceptThread = Thread {
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                handleClient(client)
            }
        }.apply {
            isDaemon = true
            start()
        }

        private fun handleClient(client: Socket) {
            client.use { sock ->
                sock.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val path = requestLine.split(" ").getOrNull(1)?.substringBefore("?") ?: "/"
                val headers = linkedMapOf<String, String>()
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val name = line.substring(0, idx).trim().lowercase()
                        val value = line.substring(idx + 1).trim()
                        headers[name] = value
                        if (name == "content-length") {
                            contentLength = value.toIntOrNull() ?: 0
                        }
                    }
                }
                if (contentLength > 0) {
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                }
                val resp = handler(RecordedRequest(path = path, headers = headers))
                val bodyBytes = resp.body.toByteArray(Charsets.UTF_8)
                val statusText = when (resp.code) {
                    200 -> "OK"
                    403 -> "Forbidden"
                    404 -> "Not Found"
                    else -> "Error"
                }
                val rawHeader = buildString {
                    append("HTTP/1.1 ${resp.code} $statusText\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                val out = sock.getOutputStream()
                out.write(rawHeader)
                out.write(bodyBytes)
                out.flush()
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                try { serverSocket.close() } catch (_: Exception) {}
                try { acceptThread.join(1000) } catch (_: Exception) {}
            }
        }
    }

    private fun newRepo(prefs: SharedPreferences): VpnRepository {
        return VpnRepository(TestContext(prefs)).apply {
            deviceIdOverride = "unit-test-device-1"
        }
    }

    private fun unusedLocalPort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun protectedSocketFactory_protectsBeforeConnecting() {
        ServerSocket(0).use { server ->
            val events = CopyOnWriteArrayList<String>()
            val factory = VpnRepository.ProtectedSocketFactory { socket ->
                events.add("protect:connected=${socket.isConnected}")
            }
            factory.createSocket("127.0.0.1", server.localPort).use { clientSock ->
                assertTrue(clientSock.isConnected)
            }
            assertEquals(listOf("protect:connected=false"), events)
        }
    }

    @Test
    fun checkSessionValidity_bypassesVpnAndSendsSessionCheckHeader() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val pm = PreferencesManager(TestContext(prefs))
        pm.savedPin = "1234567890"

        var seenReq: RecordedRequest? = null
        val protectedCount = AtomicInteger(0)

        MiniHttpServer { req ->
            seenReq = req
            HttpStubResponse(
                200,
                """{"status":"valid","user_info":{"name":"Ali","days_left":15,"traffic_total_bytes":1000,"traffic_remaining_bytes":500}}"""
            )
        }.use { server ->
            val repo = newRepo(prefs).apply {
                workerEndpointsOverride = listOf(server.baseUrl)
                isVpnActiveOverride = { true }
                socketProtectorOverride = { sock: Socket ->
                    assertFalse("Socket must be protected before connect()", sock.isConnected)
                    protectedCount.incrementAndGet()
                }
            }
            val result = repo.checkSessionValidity("1234567890")
            assertTrue("Expected Result.success", result.isSuccess)
            assertEquals("Ali", result.getOrNull()?.name)
            assertEquals("/api/v1/session/check", seenReq?.path)
            assertEquals("1", seenReq?.headers?.get("x-session-check"))
            assertTrue("HMAC signature must be attached", !seenReq?.headers?.get("x-app-signature").isNullOrBlank())
            assertTrue("ProtectedSocketFactory must protect socket when VPN is active", protectedCount.get() >= 1)
            assertEquals(15, pm.daysLeft)
        }
    }

    @Test
    fun checkSessionValidity_fallsBackToConnectOn404() = runBlocking {
        val prefs = InMemorySharedPreferences()
        var connectSessionHeader = ""

        MiniHttpServer { req ->
            when (req.path) {
                "/api/v1/session/check" -> HttpStubResponse(404, """{"error":"not found"}""")
                "/api/v1/connect" -> {
                    connectSessionHeader = req.headers["x-session-check"] ?: ""
                    HttpStubResponse(403, """{"status":"invalid_pin","message_fa":"کد اشتراک حذف شده است."}""")
                }
                else -> HttpStubResponse(404, "{}")
            }
        }.use { server ->
            val repo = newRepo(prefs).apply {
                workerEndpointsOverride = listOf(server.baseUrl)
                isVpnActiveOverride = { false }
            }
            val res = repo.checkSessionValidity("1234567890")
            val err = res.exceptionOrNull() as? AuthRevokedException
            assertNotNull("Expected AuthRevokedException on 404->/connect fallback", err)
            assertEquals("invalid_pin", err?.status)
            assertEquals("1", connectSessionHeader)
        }
    }

    @Test
    fun checkSessionValidity_detectsAllRevocationStatusesWithoutCacheFallback() = runBlocking {
        val statuses = listOf("invalid_pin", "deleted", "disabled", "expired", "traffic_exhausted", "device_locked")
        for (st in statuses) {
            val prefs = InMemorySharedPreferences()
            val pm = PreferencesManager(TestContext(prefs))
            pm.savedPin = "1234567890"
            pm.cachedNodesJson = """[{"protocol":"vless","remark":"Cached","server":"85.202.207.115","port":443}]"""

            MiniHttpServer {
                HttpStubResponse(403, """{"status":"$st","message_fa":"msg-$st"}""")
            }.use { server ->
                val repo = newRepo(prefs).apply {
                    workerEndpointsOverride = listOf(server.baseUrl)
                    isVpnActiveOverride = { true }
                }
                val res = repo.checkSessionValidity("1234567890")
                assertTrue("Expected failure for $st", res.isFailure)
                val authErr = res.exceptionOrNull() as? AuthRevokedException
                assertNotNull("Expected AuthRevokedException for $st", authErr)
                assertEquals(st, authErr?.status)
                assertEquals("msg-$st", authErr?.message)
            }
        }
    }

    @Test
    fun checkSessionValidity_offlineDoesNotTriggerAuthRevocation() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val deadPort = unusedLocalPort()
        val repo = newRepo(prefs).apply {
            workerEndpointsOverride = listOf("http://127.0.0.1:$deadPort")
            isVpnActiveOverride = { false }
        }
        val res = repo.checkSessionValidity("1234567890")
        assertTrue(res.isFailure)
        assertFalse(
            "Transient network errors must never masquerade as AuthRevokedException",
            res.exceptionOrNull() is AuthRevokedException
        )
    }

    @Test
    fun preferencesManager_clearAllForRevocation_persistsReasonWhileClearingPin() {
        val prefs = InMemorySharedPreferences()
        val pm = PreferencesManager(TestContext(prefs))
        pm.savedPin = "1234567890"
        pm.isConnected = true

        pm.clearAllForRevocation("invalid_pin", "کد توسط مدیر حذف شد")

        assertNull("PIN must be cleared immediately upon revocation", pm.savedPin)
        assertFalse(pm.isConnected)
        val pending = pm.consumePendingRevocation()
        assertNotNull(pending)
        assertEquals("invalid_pin", pending?.first)
        assertEquals("کد توسط مدیر حذف شد", pending?.second)
        assertNull("consumePendingRevocation must only emit once", pm.consumePendingRevocation())
    }

    @Test
    fun serviceConstantsAndRevokedEventFlowWorkCleanly() {
        assertEquals(300_000L, AsanVpnService.SESSION_CHECK_INTERVAL_MS)
        assertTrue(AsanVpnService.LOGOUT_REVOCATION_STATUSES.containsAll(setOf("invalid_pin", "deleted", "disabled", "device_locked")))
        assertFalse(AsanVpnService.LOGOUT_REVOCATION_STATUSES.contains("expired"))

        AsanVpnService.clearSessionRevokedEvent()
        val authErr = AuthRevokedException("deleted", "حذف شد")
        assertEquals(authErr, AsanVpnService.shouldTriggerRevocationLogout(authErr))
        assertNull(AsanVpnService.shouldTriggerRevocationLogout(IllegalStateException("network")))
    }

    @Test
    fun syncWithWorker_doesNotUseDead95Ip() {
        val prefs = InMemorySharedPreferences()
        val repo = newRepo(prefs)
        val field = VpnRepository::class.java.getDeclaredField("workerEndpoints\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val endpoints = (field.get(repo) as Lazy<List<String>>).value
        assertTrue("Direct VPS endpoint must point to 85.202.207.115", endpoints.contains("http://85.202.207.115"))
        assertFalse("Dead VPS IP 95.182.87.115 must not be present", endpoints.any { it.contains("95.182.87.115") })
    }

    @Test
    fun syncWithWorker_calibratesClockOffsetOnForbiddenAndSucceedsOnRetry() = runBlocking {
        SecuritySigner.resetClockOffsetForTests()
        try {
            val prefs = InMemorySharedPreferences()
            val skewedServerEpoch = (System.currentTimeMillis() / 1000L) - 12_600L // Simulate +3h30m device clock ahead
            val attempts = AtomicInteger(0)
            MiniHttpServer { req ->
                attempts.incrementAndGet()
                val ts = req.headers["x-app-timestamp"]?.toLongOrNull() ?: 0L
                val sig = req.headers["x-app-signature"] ?: ""
                val expectedSig = SecuritySigner.generateSignature("8014595644", ts)
                if (kotlin.math.abs(skewedServerEpoch - ts) > 900L || !sig.equals(expectedSig, ignoreCase = true)) {
                    HttpStubResponse(
                        403,
                        """{"status":"forbidden","server_time":$skewedServerEpoch,"message_fa":"اعتبار زمانی درخواست منقضی شده است."}"""
                    )
                } else {
                    HttpStubResponse(
                        200,
                        """{"status":"success","server_time":$skewedServerEpoch,"user_info":{"name":"TVUser","days_left":30,"subscription_tier":"normal"},"nodes":[]}"""
                    )
                }
            }.use { server ->
                val repo = newRepo(prefs).apply {
                    workerEndpointsOverride = listOf(server.baseUrl)
                    isVpnActiveOverride = { false }
                }
                val res = repo.syncWithWorker("8014595644")
                assertTrue("Expected retry after clock-drift calibration to succeed, got: ${res.exceptionOrNull()}", res.isSuccess)
                assertEquals(2, attempts.get())
                assertTrue("Clock offset should have shifted ~ -12600s", kotlin.math.abs(SecuritySigner.clockOffsetSeconds + 12_600L) <= 10L)
            }
        } finally {
            SecuritySigner.resetClockOffsetForTests()
        }
    }

    @Test
    fun securitySigner_parsesHttpDateAndUpdatesOffset() {
        SecuritySigner.resetClockOffsetForTests()
        try {
            val fixedLocalMs = 1_797_281_929_000L // +3h30m ahead
            val changed = SecuritySigner.updateClockOffsetFromHttpDate(
                "Mon, 14 Dec 2026 17:28:54 GMT",
                localNowMs = fixedLocalMs
            )
            assertTrue(changed)
            assertEquals(-12_595L, SecuritySigner.clockOffsetSeconds)
            assertEquals(1_797_269_334L, SecuritySigner.currentEffectiveEpochSeconds(fixedLocalMs))
        } finally {
            SecuritySigner.resetClockOffsetForTests()
        }
    }
}
