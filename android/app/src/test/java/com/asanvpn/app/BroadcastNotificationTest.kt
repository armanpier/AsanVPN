package com.asanvpn.app

import com.asanvpn.app.util.BroadcastNotificationItem
import com.asanvpn.app.util.BroadcastNotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastNotificationTest {

    private val nowSec = 1_750_000_000L

    private fun item(
        id: String,
        tier: String = "all",
        createdAt: Long = nowSec - 60,
        expiresAt: Long = nowSec + 3600,
        title: String = "Title $id",
        body: String = "Body $id"
    ) = BroadcastNotificationItem(
        id = id,
        title = title,
        body = body,
        targetTier = tier,
        createdAt = createdAt,
        expiresAt = expiresAt
    )

    @Test
    fun `tv devices never display broadcast notifications`() {
        val list = listOf(item("n1"), item("n2"))
        val filtered = BroadcastNotificationManager.filterDisplayableNotifications(
            items = list,
            seenIds = emptySet(),
            userTier = "normal",
            nowEpochSec = nowSec,
            isTv = true
        )
        assertTrue(filtered.isEmpty())
    }

    @Test
    fun `filters expired seen mismatched tier and stale notifications`() {
        val list = listOf(
            item("valid_all", tier = "all"),
            item("valid_vip", tier = "vip"),
            item("other_tier", tier = "unlimited"),
            item("seen_one", tier = "all"),
            item("expired_one", tier = "all", expiresAt = nowSec - 5),
            item("too_old", tier = "all", createdAt = nowSec - (8L * 24L * 3600L), expiresAt = 0L),
            item("blank_title", title = "")
        )
        val filtered = BroadcastNotificationManager.filterDisplayableNotifications(
            items = list,
            seenIds = setOf("seen_one"),
            userTier = "vip",
            nowEpochSec = nowSec,
            isTv = false
        )
        assertEquals(setOf("valid_all", "valid_vip"), filtered.map { it.id }.toSet())
    }

    @Test
    fun `caps notifications per check at 3 newest items`() {
        val list = (1..6).map { i ->
            item("n$i", createdAt = nowSec - (1000L - i * 10L))
        }
        val filtered = BroadcastNotificationManager.filterDisplayableNotifications(
            items = list,
            seenIds = emptySet(),
            userTier = "normal",
            nowEpochSec = nowSec,
            isTv = false
        )
        assertEquals(listOf("n6", "n5", "n4"), filtered.map { it.id })
    }
}
