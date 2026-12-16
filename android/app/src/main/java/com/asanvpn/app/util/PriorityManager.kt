package com.asanvpn.app.util

import com.asanvpn.app.data.models.VpnNode

object PriorityManager {

    const val PANEL_ID_GOGUARD = "panel_goguard_default"
    const val PANEL_ID_3XUI = "panel_3xui_default"
    const val NORMAL_3XUI_MAX_LATENCY_MS = 600L
    const val NORMAL_3XUI_MIN_SPEED_MBS = 0.2

    fun isGoGuardNode(node: VpnNode): Boolean {
        if (node.panelId?.trim().equals(PANEL_ID_GOGUARD, ignoreCase = true)) return true
        val pname = node.panelName?.lowercase() ?: return false
        return pname.contains("goguard") || pname.contains("go guard") || pname.contains("گوگارد")
    }

    fun is3xuiNode(node: VpnNode): Boolean {
        if (node.panelId?.trim().equals(PANEL_ID_3XUI, ignoreCase = true)) return true
        val pname = node.panelName?.lowercase() ?: return false
        return pname.contains("3x-ui") || pname.contains("3xui") || pname.contains("۳x-ui")
    }

    fun isNormalTier(subscriptionTier: String?): Boolean =
        !subscriptionTier.equals("vip", ignoreCase = true) &&
            !subscriptionTier.equals("unlimited", ignoreCase = true)

    /**
     * Removes ALL GoGuard links from UI pickers (manual list, speedtest list, server counters)
     * whenever the active subscription tier is `normal` (عادی).
     */
    fun filterUiVisibleNodes(nodes: List<VpnNode>, subscriptionTier: String?): List<VpnNode> {
        if (!isNormalTier(subscriptionTier)) return nodes
        return nodes.filterNot { isGoGuardNode(it) && !com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
    }

    /**
     * Resolves selectable nodes for Manual Mode: never exposes or selects GoGuard for `normal` accounts,
     * even if higher-priority panels timed out.
     */
    fun filterManualSelectableNodes(nodes: List<VpnNode>, subscriptionTier: String?): List<VpnNode> =
        filterNodesForActiveTier(filterUiVisibleNodes(nodes, subscriptionTier))

    fun is3xuiNodeHealthyForNormal(
        node: VpnNode,
        measuredSpeedMBs: Double? = node.downloadSpeedMBs
    ): Boolean {
        if (node.latencyMs <= 0L || node.latencyMs > NORMAL_3XUI_MAX_LATENCY_MS) return false
        if (measuredSpeedMBs != null && measuredSpeedMBs < NORMAL_3XUI_MIN_SPEED_MBS) return false
        return true
    }

    fun is3xuiNodeDegradedForNormal(
        node: VpnNode,
        measuredSpeedMBs: Double? = node.downloadSpeedMBs
    ): Boolean = !is3xuiNodeHealthyForNormal(node, measuredSpeedMBs)

    /**
     * Evaluates whether a `normal` (عادی) account is eligible for GoGuard Auto-Switch fallback:
     * Allowed ONLY when:
     * 1. Non-3X-UI higher-priority panels (e.g. PasarGuard) have been evaluated and ZERO links connect.
     * 2. All evaluated 3X-UI links failed, have latency > 600ms, or measured download speed < 0.2 MB/s.
     */
    fun isGoGuardFallbackAllowedForNormal(
        allNodes: List<VpnNode>,
        speedProvider: (VpnNode) -> Double? = { it.downloadSpeedMBs }
    ): Boolean {
        val goGuardNodes = allNodes.filter { isGoGuardNode(it) }
        if (goGuardNodes.isEmpty()) return false

        val minGoGuardPrio = goGuardNodes.mapNotNull { it.panelPriority }.minOrNull() ?: Int.MAX_VALUE
        val higherNonXui = allNodes.filter {
            !isGoGuardNode(it) && !is3xuiNode(it) && (it.panelPriority ?: 1) < minGoGuardPrio
        }
        if (higherNonXui.isNotEmpty()) {
            val testedHigherNonXui = higherNonXui.filter { it.latencyMs != 0L }
            if (testedHigherNonXui.isEmpty() || higherNonXui.any { it.latencyMs > 0L }) {
                return false
            }
        }

        val xuiNodes = allNodes.filter { is3xuiNode(it) }
        if (xuiNodes.isEmpty()) return true
        val testedXui = xuiNodes.filter { it.latencyMs != 0L || speedProvider(it) != null }
        if (testedXui.isEmpty()) return false

        return testedXui.none { n ->
            is3xuiNodeHealthyForNormal(n, speedProvider(n))
        }
    }

    /**
     * Resolves the active priority tier using strict Waterfall Fallback:
     * 1. Extracts all distinct priority tiers assigned to the user, sorted ascending (e.g. [1, 2, 4]).
     * 2. Starting from the lowest tier number (highest priority, e.g. 1):
     *    - A tier is considered active if it contains ANY node that is reachable (latencyMs > 0)
     *      or ANY node that has not yet been tested (latencyMs == 0L).
     *    - If ALL nodes in the tier have been tested and failed (all latencyMs < 0),
     *      the waterfall cascades down to the next tier!
     * 3. When a higher priority tier recovers (a node receives latencyMs > 0),
     *    this automatically returns the higher priority tier (Auto-Restore).
     */
    fun resolveActivePriorityTier(nodes: List<VpnNode>): Int {
        if (nodes.isEmpty()) return 1
        val tiers = nodes.mapNotNull { it.panelPriority }.distinct().sorted()
        if (tiers.isEmpty()) return 1

        for (tier in tiers) {
            val tierNodes = nodes.filter { (it.panelPriority ?: 1) == tier }
            if (tierNodes.isEmpty()) continue

            val hasResponsiveOrUntested = tierNodes.any { it.latencyMs >= 0L }
            if (hasResponsiveOrUntested) {
                return tier
            }
        }

        // If all nodes across all tiers have been tested and failed, fallback to the top tier
        return tiers.first()
    }

    fun resolveActivePriorityTier(
        nodes: List<VpnNode>,
        subscriptionTier: String?,
        allowNormalGoGuardFallback: Boolean = false,
        speedProvider: (VpnNode) -> Double? = { it.downloadSpeedMBs }
    ): Int {
        val pool = if (isNormalTier(subscriptionTier) &&
            !(allowNormalGoGuardFallback && isGoGuardFallbackAllowedForNormal(nodes, speedProvider))
        ) {
            filterUiVisibleNodes(nodes, subscriptionTier)
        } else {
            nodes
        }
        return resolveActivePriorityTier(pool.ifEmpty { filterUiVisibleNodes(nodes, subscriptionTier) })
    }

    /**
     * Filters nodes strictly to the currently active priority tier.
     * In manual selection, only these nodes are visible.
     */
    fun filterNodesForActiveTier(nodes: List<VpnNode>): List<VpnNode> {
        if (nodes.isEmpty()) return emptyList()
        val activeTier = resolveActivePriorityTier(nodes)
        return nodes.filter { (it.panelPriority ?: 1) == activeTier }
    }

    fun filterNodesForActiveTier(
        nodes: List<VpnNode>,
        subscriptionTier: String?,
        allowNormalGoGuardFallback: Boolean = false,
        speedProvider: (VpnNode) -> Double? = { it.downloadSpeedMBs }
    ): List<VpnNode> {
        val eligiblePool = if (isNormalTier(subscriptionTier) &&
            !(allowNormalGoGuardFallback && isGoGuardFallbackAllowedForNormal(nodes, speedProvider))
        ) {
            filterUiVisibleNodes(nodes, subscriptionTier)
        } else {
            nodes
        }
        if (eligiblePool.isEmpty()) return emptyList()
        val activeTier = resolveActivePriorityTier(eligiblePool)
        return eligiblePool.filter { (it.panelPriority ?: 1) == activeTier }
    }
}
