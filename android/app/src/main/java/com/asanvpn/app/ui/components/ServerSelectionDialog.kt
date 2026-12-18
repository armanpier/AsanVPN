package com.asanvpn.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.ui.theme.LuxuryTheme
import com.asanvpn.app.ui.theme.luxuryCushion
import com.asanvpn.app.ui.theme.luxuryWell
import com.asanvpn.app.ui.theme.rememberIsTv
import com.asanvpn.app.ui.theme.tvClickable
import com.asanvpn.app.ui.theme.tvFocusHighlight
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
fun ServerSelectionDialog(
    availableNodes: List<VpnNode>,
    currentSelectedRemark: String?,
    currentServerPing: Long = 0L,
    isAutoServerMode: Boolean,
    isConnected: Boolean = false,
    isGeminiOptimizationEnabled: Boolean = false,
    isVoiceCallOptimizationEnabled: Boolean = false,
    subscriptionTier: String = "normal",
    onDismiss: () -> Unit,
    onSelectAuto: () -> Unit,
    onSelectNode: (VpnNode) -> Unit,
    isPinging: Boolean = false,
    aetherPingVersion: Int = 0,
    onRefreshPing: ((List<VpnNode>?) -> Unit)? = null,
    onNodeUpdated: ((VpnNode) -> Unit)? = null
) {
    val colors = LuxuryTheme.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = LocalConfiguration.current
    val isTv = rememberIsTv()
    val autoFocusRequester = remember { FocusRequester() }
    val screenHeight = configuration.screenHeightDp.dp
    val screenWidth = configuration.screenWidthDp.dp
    val isLandscapeTv = isTv || (screenWidth > screenHeight + 80.dp)
    val isSmallScreen = !isLandscapeTv && (screenHeight < 680.dp || screenWidth <= 365.dp)

    LaunchedEffect(isLandscapeTv) {
        if (isLandscapeTv) {
            delay(150L)
            try { autoFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    var searchQuery by remember { mutableStateOf("") }
    var showSpeedTestDialog by remember { mutableStateOf(false) }

    // Free Aether link available to ALL user tiers (normal, vip, unlimited) under "رایگان (Free)"
    val aetherBinaryAvailable = remember {
        com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(context)
    }
    val freeAetherNode = remember(availableNodes, aetherBinaryAvailable, isPinging, aetherPingVersion, currentSelectedRemark, currentServerPing) {
        if (!aetherBinaryAvailable) null
        else {
            val existing = availableNodes.firstOrNull { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
            val probeBase = existing ?: com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
            val liveLat = if (com.asanvpn.app.service.aether.AetherManager.isAetherRemark(currentSelectedRemark) && currentServerPing != 0L) {
                currentServerPing
            } else 0L
            val cachedLat = runCatching { com.asanvpn.app.data.NodeMetricsCache.getLatency(probeBase) }.getOrNull() ?: probeBase.latencyMs
            val effectiveLat = if (liveLat != 0L) liveLat else cachedLat
            val cachedDown = runCatching { com.asanvpn.app.data.NodeMetricsCache.getSpeed(probeBase) }.getOrNull() ?: probeBase.downloadSpeedMBs
            val cachedUp = runCatching { com.asanvpn.app.data.NodeMetricsCache.getUploadSpeed(probeBase) }.getOrNull() ?: probeBase.uploadSpeedMBs
            com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode(
                latencyMs = effectiveLat,
                downloadSpeedMBs = cachedDown,
                uploadSpeedMBs = cachedUp
            )
        }
    }
    val freeNodes = remember(freeAetherNode) { listOfNotNull(freeAetherNode) }

    // Candidate nodes sent by backend, strictly stripped of GoGuard everywhere in UI for `normal` (عادی) accounts
    val uiVisibleNodes = remember(availableNodes, subscriptionTier) {
        com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(availableNodes, subscriptionTier)
            .filterNot { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
    }
    val candidateNodes = remember(uiVisibleNodes) {
        val usable = uiVisibleNodes.filter { PingTester.isUsableEgressNode(it) }
        if (usable.isNotEmpty()) usable else uiVisibleNodes
    }

    // Active Priority Tier with strict Waterfall Fallback:
    // If Priority 1 is healthy or untested, only Priority 1 is shown in manual mode!
    // If all nodes in Priority 1 fail, it automatically waterfalls to Priority 2, then 4.
    // If Priority 1 recovers, it automatically restores back to Priority 1.
    val activeTier = remember(candidateNodes) {
        com.asanvpn.app.util.PriorityManager.resolveActivePriorityTier(candidateNodes)
    }

    val activeTierNodes = remember(candidateNodes, activeTier) {
        candidateNodes.filter { (it.panelPriority ?: 1) == activeTier }
    }

    val allSelectableNodes = remember(activeTierNodes, freeNodes) {
        activeTierNodes + freeNodes
    }

    // Periodically run latency tests every 5 seconds while dialog is open (paused while ManualSpeedTestDialog is active)
    LaunchedEffect(showSpeedTestDialog) {
        if (showSpeedTestDialog) return@LaunchedEffect
        while (isActive) {
            onRefreshPing?.invoke(allSelectableNodes)
            kotlinx.coroutines.delay(5000L)
        }
    }

    val distinctPanelNames = remember(activeTierNodes) {
        activeTierNodes.mapNotNull { it.panelName?.trim() }
            .filter { it.isNotBlank() && it != com.asanvpn.app.service.aether.AetherManager.FREE_PANEL_NAME }
            .distinct()
    }

    val topPanelName = remember(distinctPanelNames) {
        when {
            distinctPanelNames.isEmpty() -> "سرورهای منتخب"
            distinctPanelNames.size == 1 -> distinctPanelNames.first()
            distinctPanelNames.size == 2 -> "${distinctPanelNames[0]} و ${distinctPanelNames[1]}"
            else -> "همه سرورهای منتخب"
        }
    }

    var selectedPanelFilter by remember { mutableStateOf<String?>(null) }

    val filteredNodes = remember(activeTierNodes, freeNodes, allSelectableNodes, searchQuery, selectedPanelFilter, isGeminiOptimizationEnabled, isVoiceCallOptimizationEnabled) {
        var list = when (selectedPanelFilter) {
            com.asanvpn.app.service.aether.AetherManager.FREE_PANEL_NAME -> freeNodes
            null -> allSelectableNodes
            else -> activeTierNodes.filter { it.panelName == selectedPanelFilter }
        }
        if (searchQuery.isNotBlank()) {
            val q = searchQuery.trim().lowercase()
            list = list.filter { node ->
                node.remark.lowercase().contains(q) ||
                (node.panelName?.lowercase()?.contains(q) == true) ||
                node.server.lowercase().contains(q)
            }
        }
        sortNodesForServerMenu(
            nodes = list,
            isGeminiEnabled = isGeminiOptimizationEnabled,
            isVoiceEnabled = isVoiceCallOptimizationEnabled,
            speedProvider = { node ->
                node.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
            }
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth(if (isLandscapeTv) 0.86f else if (isSmallScreen) 0.98f else 0.94f)
                .fillMaxHeight(if (isLandscapeTv) 0.92f else if (isSmallScreen) 0.95f else 0.88f)
                .luxuryCushion(
                    shape = RoundedCornerShape(if (isSmallScreen) 22.dp else 28.dp),
                    elevation = 12.dp
                )
                .padding(if (isSmallScreen) 12.dp else 20.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // ==================== HEADER ====================
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isSmallScreen) 32.dp else 36.dp)
                            .luxuryCushion(shape = CircleShape, elevation = 2.dp)
                            .tvClickable(shape = CircleShape, glowColor = colors.coralRed) { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "بستن",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                        )
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "انتخاب سرور",
                            fontSize = if (isSmallScreen) 15.sp else 17.sp,
                            fontWeight = FontWeight.Black,
                            color = colors.textPrimary
                        )
                        Text(
                            text = "سرورهای منتخب • ${filteredNodes.size} سرور در دسترس",
                            fontSize = if (isSmallScreen) 10.sp else 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.jadeGreen
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(if (isSmallScreen) 32.dp else 36.dp)
                            .luxuryWell(shape = CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Dns,
                            contentDescription = null,
                            tint = colors.skyBlue,
                            modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                        )
                    }
                }

                if (!isTv) {
                    Spacer(modifier = Modifier.height(if (isSmallScreen) 8.dp else 14.dp))

                    // ==================== SEARCH BAR ====================
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .luxuryWell(shape = RoundedCornerShape(if (isSmallScreen) 14.dp else 16.dp))
                            .padding(horizontal = 10.dp, vertical = if (isSmallScreen) 2.dp else 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                            )

                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = {
                                    Text(
                                        text = "جستجوی سرور (نام، کشور، پنل)...",
                                        fontSize = if (isSmallScreen) 11.5.sp else 12.sp,
                                        color = colors.textMuted
                                    )
                                },
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Color.Transparent,
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedTextColor = colors.textPrimary,
                                    unfocusedTextColor = colors.textPrimary
                                ),
                                modifier = Modifier.weight(1f)
                            )

                            if (searchQuery.isNotBlank()) {
                                IconButton(
                                    onClick = { searchQuery = "" },
                                    modifier = Modifier.size(if (isSmallScreen) 22.dp else 24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = "پاک کردن",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(if (isSmallScreen) 14.dp else 16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(if (isSmallScreen) 8.dp else 12.dp))

                // ==================== AUTO MODE CARD ====================
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(autoFocusRequester)
                        .luxuryCushion(
                            shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                            elevation = 4.dp
                        )
                        .border(
                            width = if (isAutoServerMode) 1.5.dp else 0.dp,
                            color = if (isAutoServerMode) colors.jadeGreen else Color.Transparent,
                            shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                        )
                        .tvClickable(shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp), glowColor = colors.jadeGreen) { onSelectAuto() }
                        .padding(
                            horizontal = if (isSmallScreen) 12.dp else 14.dp,
                            vertical = if (isSmallScreen) 8.dp else 12.dp
                        )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RadioButton(
                                selected = isAutoServerMode,
                                onClick = { onSelectAuto() },
                                modifier = Modifier.focusProperties { canFocus = false },
                                colors = RadioButtonDefaults.colors(selectedColor = colors.jadeGreen)
                            )
                        }

                        Column(
                            horizontalAlignment = Alignment.End,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "انتخاب هوشمند خودکار (پیشنهادی)",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (isAutoServerMode) colors.jadeGreen else colors.textPrimary,
                                    textAlign = TextAlign.Right
                                )
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(colors.jadeGreen.copy(alpha = 0.15f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Bolt,
                                        contentDescription = null,
                                        tint = colors.jadeGreen,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "اتصال خودکار به کم‌تاخیرترین و پایدارترین سرور",
                                fontSize = 10.5.sp,
                                color = colors.textSecondary,
                                textAlign = TextAlign.Right
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (onRefreshPing != null) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .luxuryCushion(shape = CircleShape, elevation = 2.dp)
                                    .clip(CircleShape)
                                    .tvClickable(shape = CircleShape, glowColor = colors.skyBlue, enabled = !isPinging) { onRefreshPing(candidateNodes) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isPinging) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.skyBlue
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "بروزرسانی پینگ",
                                        tint = colors.skyBlue,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = "تعداد: ${filteredNodes.size}",
                            fontSize = 10.5.sp,
                            color = colors.textMuted
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.skyBlue.copy(alpha = 0.14f))
                                .tvClickable(shape = RoundedCornerShape(8.dp), glowColor = colors.skyBlue) { showSpeedTestDialog = true }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Speed,
                                    contentDescription = "سنجش سرعت دستی",
                                    tint = colors.skyBlue,
                                    modifier = Modifier.size(12.dp)
                                )
                                Text(
                                    text = "سنجش سرعت",
                                    fontSize = if (isSmallScreen) 9.sp else 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.skyBlue
                                )
                            }
                        }
                    }
                    Text(
                        text = "سرورهای منتخب (اولویت $activeTier)",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textSecondary
                    )
                }

                if (distinctPanelNames.isNotEmpty() || freeNodes.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isAllSelected = selectedPanelFilter == null
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isAllSelected) colors.skyBlue.copy(alpha = 0.18f) else colors.textMuted.copy(alpha = 0.08f))
                                .border(
                                    width = if (isAllSelected) 1.dp else 0.dp,
                                    color = if (isAllSelected) colors.skyBlue else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) { selectedPanelFilter = null }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "همه (${allSelectableNodes.size})",
                                fontSize = 11.sp,
                                fontWeight = if (isAllSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isAllSelected) colors.skyBlue else colors.textSecondary
                            )
                        }

                        if (freeNodes.isNotEmpty()) {
                            val freeTabName = com.asanvpn.app.service.aether.AetherManager.FREE_PANEL_NAME
                            val isFreeSelected = selectedPanelFilter == freeTabName
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isFreeSelected) Color(0xFF0EA5E9).copy(alpha = 0.18f) else colors.textMuted.copy(alpha = 0.08f))
                                    .border(
                                        width = if (isFreeSelected) 1.dp else 0.dp,
                                        color = if (isFreeSelected) Color(0xFF0EA5E9) else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = Color(0xFF0EA5E9)) { selectedPanelFilter = freeTabName }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "رایگان (${freeNodes.size})",
                                    fontSize = 11.sp,
                                    fontWeight = if (isFreeSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isFreeSelected) Color(0xFF0284C7) else colors.textSecondary
                                )
                            }
                        }

                        for (pName in distinctPanelNames) {
                            val count = activeTierNodes.count { it.panelName == pName }
                            val isSelected = selectedPanelFilter == pName
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (isSelected) colors.skyBlue.copy(alpha = 0.18f) else colors.textMuted.copy(alpha = 0.08f))
                                    .border(
                                        width = if (isSelected) 1.dp else 0.dp,
                                        color = if (isSelected) colors.skyBlue else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) { selectedPanelFilter = pName }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "$pName ($count)",
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) colors.skyBlue else colors.textSecondary
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // ==================== SCROLLABLE SERVER LIST ====================
                if (filteredNodes.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "سروری با این مشخصات یافت نشد",
                            fontSize = 13.sp,
                            color = colors.textSecondary
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(
                            items = filteredNodes,
                            key = { index, node -> "${index}_${node.panelId ?: ""}_${node.server}_${node.port}_${node.remark}" }
                        ) { index, node ->
                            val rawRemark = node.remark ?: ""
                            val remarkSafe = if (rawRemark.isNotBlank()) rawRemark else "سرور ${index + 1}"
                            val isSelected = !isAutoServerMode && (
                                remarkSafe.trim().equals(currentSelectedRemark?.trim(), ignoreCase = true) ||
                                rawRemark.trim().equals(currentSelectedRemark?.trim(), ignoreCase = true)
                            )

                            val isCurrentlyConnected = isConnected && currentSelectedRemark != null && (
                                remarkSafe.trim().equals(currentSelectedRemark.trim(), ignoreCase = true) ||
                                rawRemark.trim().equals(currentSelectedRemark.trim(), ignoreCase = true) ||
                                (currentSelectedRemark.isNotBlank() && (remarkSafe.contains(currentSelectedRemark, ignoreCase = true) || currentSelectedRemark.contains(remarkSafe, ignoreCase = true)))
                            )

                            val cachedLatency = com.asanvpn.app.data.NodeMetricsCache.getLatency(node) ?: 0L
                            val measuredLatency = when {
                                isCurrentlyConnected && currentServerPing != 0L -> currentServerPing
                                node.latencyMs != 0L -> node.latencyMs
                                else -> cachedLatency
                            }

                            val voiceRestricted = isVoiceCallOptimizationEnabled && PingTester.isVoiceCallRestrictedNode(node)
                            val voiceUnverified = isVoiceCallOptimizationEnabled && !voiceRestricted && PingTester.isVoiceCallUnverifiedHttpTransport(node)
                            val geminiBadgeState = if (isGeminiOptimizationEnabled) PingTester.resolveGeminiBadgeState(node) else null
                            val geminiRestricted = geminiBadgeState == PingTester.GeminiBadgeState.BLOCKED
                            val isNodeIncompatible = voiceRestricted || geminiRestricted

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = if (isSmallScreen) 54.dp else 58.dp)
                                    .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 3.dp)
                                    .border(
                                        width = when {
                                            isSelected -> 1.5.dp
                                            isNodeIncompatible -> 1.dp
                                            else -> 0.dp
                                        },
                                        color = when {
                                            isSelected -> colors.skyBlue
                                            isNodeIncompatible -> Color(0xFFEF4444).copy(alpha = 0.35f)
                                            else -> Color.Transparent
                                        },
                                        shape = RoundedCornerShape(16.dp)
                                    )
                                    .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.skyBlue) { onSelectNode(node) }
                                    .padding(
                                        horizontal = if (isSmallScreen) 10.dp else 12.dp,
                                        vertical = if (isSmallScreen) 7.dp else 9.dp
                                    )
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    // Left: Custom Radio indicator + Metrics Column (Latency on top, Speed below if tested)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(if (isSmallScreen) 6.dp else 8.dp)
                                    ) {
                                        // Custom Radio Button (no 48dp touch target padding bloat)
                                        Box(
                                            modifier = Modifier
                                                .size(18.dp)
                                                .clip(CircleShape)
                                                .border(
                                                    width = if (isSelected) 5.dp else 1.5.dp,
                                                    color = if (isSelected) colors.skyBlue else colors.textMuted.copy(alpha = 0.5f),
                                                    shape = CircleShape
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (isSelected) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(Color.White)
                                                )
                                            }
                                        }

                                        val measuredSpeed = node.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(node)
                                        val measuredUpload = node.uploadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getUploadSpeed(node)

                                        Column(
                                            verticalArrangement = Arrangement.spacedBy(2.5.dp),
                                            horizontalAlignment = Alignment.Start
                                        ) {
                                            // Latency badge
                                            Box(
                                                modifier = Modifier
                                                    .luxuryWell(shape = RoundedCornerShape(8.dp))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                if (measuredLatency > 0) {
                                                    val badgeColor = when {
                                                        measuredLatency < 160 -> colors.jadeGreen
                                                        measuredLatency < 300 -> colors.skyBlue
                                                        else -> Color(0xFFFFA726)
                                                    }
                                                    Text(
                                                        text = "$measuredLatency ms",
                                                        fontSize = if (isSmallScreen) 9.sp else 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = badgeColor
                                                    )
                                                } else if (measuredLatency < 0) {
                                                    Text(
                                                        text = "تایم‌اوت",
                                                        fontSize = if (isSmallScreen) 8.5.sp else 9.5.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = Color(0xFFEF5350)
                                                    )
                                                } else {
                                                    Text(
                                                        text = if (isPinging) "..." else "-- ms",
                                                        fontSize = if (isSmallScreen) 8.5.sp else 9.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = colors.textMuted
                                                    )
                                                }
                                            }

                                            // Measured download speed badge if tested
                                            if (measuredSpeed != null && measuredSpeed > 0.0) {
                                                val roundedSpeed = (measuredSpeed * 10).toInt() / 10.0
                                                Box(
                                                    modifier = Modifier
                                                        .luxuryWell(shape = RoundedCornerShape(8.dp))
                                                        .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.ArrowDownward,
                                                            contentDescription = null,
                                                            tint = Color(0xFFFFB300),
                                                            modifier = Modifier.size(10.dp)
                                                        )
                                                        Text(
                                                            text = "$roundedSpeed MB/s",
                                                            fontSize = if (isSmallScreen) 8.5.sp else 9.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = Color(0xFFFFB300)
                                                        )
                                                    }
                                                }
                                            }

                                            // Measured upload speed badge if tested
                                            if (measuredUpload != null && measuredUpload > 0.0) {
                                                val roundedUpload = (measuredUpload * 10).toInt() / 10.0
                                                Box(
                                                    modifier = Modifier
                                                        .luxuryWell(shape = RoundedCornerShape(8.dp))
                                                        .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.ArrowUpward,
                                                            contentDescription = null,
                                                            tint = colors.skyBlue,
                                                            modifier = Modifier.size(10.dp)
                                                        )
                                                        Text(
                                                            text = "$roundedUpload MB/s",
                                                            fontSize = if (isSmallScreen) 8.5.sp else 9.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = colors.skyBlue
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    // Right: Remark Name + Panel Badge + Protocol
                                    Column(
                                        horizontalAlignment = Alignment.End,
                                        modifier = Modifier.weight(1f).padding(start = 10.dp)
                                    ) {
                                        Text(
                                            text = remarkSafe,
                                            fontSize = if (isSmallScreen) 12.sp else 13.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = if (isSelected) colors.skyBlue else colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Right
                                        )

                                        Spacer(modifier = Modifier.height(3.dp))

                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            val proto = (node.protocol ?: "VLESS").uppercase()
                                            val transport = (node.type ?: "TCP").uppercase()
                                            Text(
                                                text = "$proto • $transport",
                                                fontSize = if (isSmallScreen) 8.5.sp else 9.sp,
                                                color = colors.textMuted,
                                                maxLines = 1
                                            )

                                            val panelName = (node.panelName ?: "").ifBlank { "سرور ابری" }
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f, fill = false)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(colors.skyBlue.copy(alpha = 0.12f))
                                                    .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                            ) {
                                                Text(
                                                    text = panelName,
                                                    fontSize = if (isSmallScreen) 8.5.sp else 9.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = colors.skyBlue,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }

                                        if (isVoiceCallOptimizationEnabled || isGeminiOptimizationEnabled) {
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                if (isVoiceCallOptimizationEnabled) {
                                                    val (vText, vColor) = when {
                                                        voiceRestricted -> "🔇 بدون صدای کلاب‌هاوس" to Color(0xFFEF4444)
                                                        voiceUnverified -> "⚠️ بدون تضمین UDP" to Color(0xFFF59E0B)
                                                        else -> "🎙️ تماس صوتی / UDP" to Color(0xFF10B981)
                                                    }
                                                    Box(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(6.dp))
                                                            .background(vColor.copy(alpha = 0.14f))
                                                            .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                                    ) {
                                                        Text(
                                                            text = vText,
                                                            fontSize = if (isSmallScreen) 8.sp else 8.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = vColor,
                                                            maxLines = 1
                                                        )
                                                    }
                                                }
                                                if (isGeminiOptimizationEnabled) {
                                                    val (gText, gColor) = when (geminiBadgeState) {
                                                        PingTester.GeminiBadgeState.BLOCKED -> "🚫 مسدود در Gemini" to Color(0xFFEF4444)
                                                        PingTester.GeminiBadgeState.VERIFIED -> "✨ تایید Gemini" to Color(0xFFA855F7)
                                                        else -> if (PingTester.isGeminiPreferredNode(node)) {
                                                            "⏳ نیاز به تست Gemini" to Color(0xFFF59E0B)
                                                        } else {
                                                            "⚠️ وضعیت Gemini نامشخص" to Color(0xFFF59E0B)
                                                        }
                                                    }
                                                    Box(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(6.dp))
                                                            .background(gColor.copy(alpha = 0.14f))
                                                            .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                                    ) {
                                                        Text(
                                                            text = gText,
                                                            fontSize = if (isSmallScreen) 8.sp else 8.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = gColor,
                                                            maxLines = 1
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSpeedTestDialog) {
        ManualSpeedTestDialog(
            candidateNodes = candidateNodes + freeNodes,
            subscriptionTier = subscriptionTier,
            currentSelectedRemark = currentSelectedRemark,
            onDismiss = { showSpeedTestDialog = false },
            onSelectNode = { selectedNode ->
                showSpeedTestDialog = false
                onSelectNode(selectedNode)
                onDismiss()
            },
            onNodeUpdated = { updated ->
                onNodeUpdated?.invoke(updated)
            }
        )
    }
}

enum class SpeedTestMode(val labelFa: String) {
    DOWNLOAD("دانلود"),
    UPLOAD("آپلود"),
    BOTH("هر دو")
}

internal fun buildSpeedTestNodeList(
    nodes: List<VpnNode>,
    subscriptionTier: String = "normal",
    freeAetherNode: VpnNode? = null
): List<VpnNode> {
    val tierVisible = com.asanvpn.app.util.PriorityManager.filterUiVisibleNodes(nodes, subscriptionTier)
    val usable = tierVisible.filter { PingTester.isUsableEgressNode(it) }.ifEmpty { tierVisible }
    return if (freeAetherNode != null && usable.none { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }) {
        usable + freeAetherNode
    } else {
        usable
    }
}

internal fun selectTopLowLatencyNodesForSpeedTest(nodes: List<VpnNode>, maxCount: Int = 10): List<VpnNode> {
    return PingTester.selectTopLowLatencyNodes(nodes, limit = maxCount)
}

internal fun speedForMode(node: VpnNode, mode: SpeedTestMode): Double? {
    if (node.latencyMs < 0L) return null
    val down = (node.downloadSpeedMBs ?: runCatching { com.asanvpn.app.data.NodeMetricsCache.getSpeed(node) }.getOrNull())
        ?.takeIf { it > 0.0 }
    val up = (node.uploadSpeedMBs ?: runCatching { com.asanvpn.app.data.NodeMetricsCache.getUploadSpeed(node) }.getOrNull())
        ?.takeIf { it > 0.0 }
    return when (mode) {
        SpeedTestMode.DOWNLOAD -> down
        SpeedTestMode.UPLOAD -> up
        SpeedTestMode.BOTH -> when {
            down != null && up != null -> (down + up) / 2.0
            else -> down ?: up
        }
    }
}

internal fun sortNodesBySpeedDescending(
    nodes: List<VpnNode>,
    speedProvider: (VpnNode) -> Double? = { it.downloadSpeedMBs }
): List<VpnNode> {
    return nodes.sortedWith(
        compareByDescending<VpnNode> {
            // Timed-out nodes (latencyMs < 0) must NEVER rank above healthy links even if they had cached throughput
            if (it.latencyMs < 0L) -2.0
            else (speedProvider(it)?.takeIf { s -> s > 0.0 } ?: -1.0)
        }.thenBy {
            if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE
        }
    )
}

internal fun sortNodesForServerMenu(
    nodes: List<VpnNode>,
    isGeminiEnabled: Boolean = false,
    isVoiceEnabled: Boolean = false,
    speedProvider: (VpnNode) -> Double? = { it.downloadSpeedMBs }
): List<VpnNode> {
    if (nodes.size <= 1) return nodes
    val anyMeasuredSpeed = nodes.any { (speedProvider(it) ?: 0.0) > 0.0 }
    if (!anyMeasuredSpeed && !isGeminiEnabled && !isVoiceEnabled) {
        return nodes
    }
    return nodes.sortedWith { a, b ->
        if (isGeminiEnabled || isVoiceEnabled) {
            val compatCmp = PingTester.getSpecialModeCompatibilityRank(
                node = b,
                isGeminiEnabled = isGeminiEnabled,
                isVoiceEnabled = isVoiceEnabled
            ).compareTo(
                PingTester.getSpecialModeCompatibilityRank(
                    node = a,
                    isGeminiEnabled = isGeminiEnabled,
                    isVoiceEnabled = isVoiceEnabled
                )
            )
            if (compatCmp != 0) return@sortedWith compatCmp
        }
        val sa = if (a.latencyMs < 0L) -2.0 else (speedProvider(a)?.takeIf { it > 0.0 } ?: -1.0)
        val sb = if (b.latencyMs < 0L) -2.0 else (speedProvider(b)?.takeIf { it > 0.0 } ?: -1.0)
        val speedCmp = sb.compareTo(sa)
        if (speedCmp != 0) return@sortedWith speedCmp

        val la = if (a.latencyMs > 0L) a.latencyMs else Long.MAX_VALUE
        val lb = if (b.latencyMs > 0L) b.latencyMs else Long.MAX_VALUE
        la.compareTo(lb)
    }
}

@Composable
fun ManualSpeedTestDialog(
    candidateNodes: List<VpnNode>,
    subscriptionTier: String = "normal",
    currentSelectedRemark: String?,
    onDismiss: () -> Unit,
    onSelectNode: (VpnNode) -> Unit,
    onNodeUpdated: (VpnNode) -> Unit
) {
    val colors = LuxuryTheme.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    val configuration = LocalConfiguration.current
    val isTv = rememberIsTv()
    val autoFocusRequester = remember { FocusRequester() }
    val screenHeight = configuration.screenHeightDp.dp
    val screenWidth = configuration.screenWidthDp.dp
    val isLandscapeTv = isTv || (screenWidth > screenHeight + 80.dp)
    val isSmallScreen = !isLandscapeTv && (screenHeight < 680.dp || screenWidth <= 365.dp)

    DisposableEffect(Unit) {
        PingTester.isManualSpeedTestActive = true
        onDispose {
            PingTester.isManualSpeedTestActive = false
        }
    }

    LaunchedEffect(isLandscapeTv) {
        if (isLandscapeTv) {
            delay(150L)
            try { autoFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    val payloadOptions = listOf(0.5, 1.0, 2.0, 5.0)
    val payloadLabels = listOf("500 KB", "1 MB", "2 MB", "5 MB")
    var selectedPayloadMB by remember { mutableStateOf(1.0) }
    var selectedTestMode by remember { mutableStateOf(SpeedTestMode.DOWNLOAD) }

    var isTesting by remember { mutableStateOf(false) }
    var activeTestingKey by remember { mutableStateOf<String?>(null) }
    var testingStage by remember { mutableStateOf("") }
    var phaseStatus by remember { mutableStateOf("") }
    var activeTestJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val testListMutex = remember { Mutex() }

    val freeAetherForTest = remember {
        if (com.asanvpn.app.service.aether.AetherManager.isBinaryAvailable(context) &&
            candidateNodes.none { com.asanvpn.app.service.aether.AetherManager.isAetherNode(it) }
        ) {
            com.asanvpn.app.service.aether.AetherManager.createFreeAetherNode()
        } else null
    }

    // Do NOT key testList on `candidateNodes`, otherwise `onNodeUpdated` parent recomposition resets in-flight Stage 1/2 edits
    var testList by remember(subscriptionTier) {
        mutableStateOf(
            sortNodesBySpeedDescending(buildSpeedTestNodeList(candidateNodes, subscriptionTier, freeAetherForTest)) { node ->
                speedForMode(node, selectedTestMode)
            }
        )
    }

    LaunchedEffect(selectedTestMode) {
        if (!isTesting) {
            testList = sortNodesBySpeedDescending(testList) { speedForMode(it, selectedTestMode) }
        }
    }

    Dialog(
        onDismissRequest = { if (!isTesting) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !isTesting,
            dismissOnClickOutside = !isTesting
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(if (isSmallScreen) 0.98f else 0.94f)
                .wrapContentHeight()
                .luxuryCushion(
                    shape = RoundedCornerShape(if (isSmallScreen) 20.dp else 26.dp),
                    elevation = 14.dp
                )
                .padding(if (isSmallScreen) 12.dp else 18.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .luxuryCushion(shape = CircleShape, elevation = 2.dp)
                            .clickable(enabled = !isTesting) { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "بستن",
                            tint = if (isTesting) colors.textMuted else colors.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "سنجش سرعت دستی لینک‌ها",
                            fontSize = if (isSmallScreen) 14.sp else 16.sp,
                            fontWeight = FontWeight.Black,
                            color = colors.textPrimary
                        )
                        Text(
                            text = if (phaseStatus.isNotBlank()) phaseStatus else "ابتدا تست تاخیر، سپس ${selectedTestMode.labelFa} ۱۰ لینک برتر (${testList.size} سرور)",
                            fontSize = if (isSmallScreen) 9.5.sp else 10.5.sp,
                            color = colors.skyBlue
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .luxuryWell(shape = CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Speed,
                            contentDescription = null,
                            tint = colors.skyBlue,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Payload Size Selection Chips
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "حجم فایل تست:",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        payloadOptions.forEachIndexed { idx, sizeMB ->
                            val isSelected = selectedPayloadMB == sizeMB
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) colors.skyBlue.copy(alpha = 0.2f) else colors.textMuted.copy(alpha = 0.08f))
                                    .border(
                                        width = if (isSelected) 1.dp else 0.dp,
                                        color = if (isSelected) colors.skyBlue else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .clickable(enabled = !isTesting) { selectedPayloadMB = sizeMB }
                                    .padding(horizontal = 7.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = payloadLabels[idx],
                                    fontSize = 10.5.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) colors.skyBlue else colors.textSecondary
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                // Speed Test Direction Chips (Download / Upload / Both)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "نوع تست:",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SpeedTestMode.entries.forEach { mode ->
                            val isSelected = selectedTestMode == mode
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) colors.skyBlue.copy(alpha = 0.2f) else colors.textMuted.copy(alpha = 0.08f))
                                    .border(
                                        width = if (isSelected) 1.dp else 0.dp,
                                        color = if (isSelected) colors.skyBlue else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    .clickable(enabled = !isTesting) { selectedTestMode = mode }
                                    .padding(horizontal = 9.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = mode.labelFa,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) colors.skyBlue else colors.textSecondary
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // All candidate server cards in a scrollable list
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (isSmallScreen) 260.dp else 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    itemsIndexed(
                        items = testList,
                        key = { idx, node -> "${node.panelId ?: ""}_${node.remark}_${node.server}_${node.port}_$idx" }
                    ) { index, node ->
                        val nodeKey = PingTester.nodeSpeedKey(node)
                        val isCurrentTesting = isTesting && activeTestingKey == nodeKey
                        val isSelected = node.remark == currentSelectedRemark
                        val lat = if (node.latencyMs != 0L) node.latencyMs else (com.asanvpn.app.data.NodeMetricsCache.getLatency(node) ?: 0L)
                        val measuredDown = if (lat < 0L) null else (node.downloadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getSpeed(node))
                        val measuredUp = if (lat < 0L) null else (node.uploadSpeedMBs ?: com.asanvpn.app.data.NodeMetricsCache.getUploadSpeed(node))

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .luxuryWell(shape = RoundedCornerShape(12.dp))
                                .border(
                                    width = when {
                                        isCurrentTesting -> 1.5.dp
                                        isSelected -> 1.5.dp
                                        else -> 0.dp
                                    },
                                    color = when {
                                        isCurrentTesting -> colors.amberWarning
                                        isSelected -> colors.skyBlue
                                        else -> Color.Transparent
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    onSelectNode(node)
                                }
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                // Left: Radio/indicator & Metrics badges
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    // Custom Radio selection indicator
                                    Box(
                                        modifier = Modifier
                                            .size(16.dp)
                                            .clip(CircleShape)
                                            .border(
                                                width = if (isSelected) 4.5.dp else 1.5.dp,
                                                color = if (isSelected) colors.skyBlue else colors.textMuted.copy(alpha = 0.5f),
                                                shape = CircleShape
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isSelected) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.dp)
                                                    .clip(CircleShape)
                                                    .background(Color.White)
                                            )
                                        }
                                    }

                                    if (isCurrentTesting) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 2.dp,
                                            color = colors.amberWarning
                                        )
                                        Text(
                                            text = testingStage,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.amberWarning
                                        )
                                    } else {
                                        // Latency
                                        if (lat > 0) {
                                            Text(
                                                text = "${lat}ms",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.jadeGreen
                                            )
                                        } else if (lat < 0) {
                                            Text(
                                                text = "تایم‌اوت",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFFEF5350)
                                            )
                                        }
                                        // Download
                                        if (measuredDown != null && measuredDown > 0.0) {
                                            val dRound = (measuredDown * 10).toInt() / 10.0
                                            Text(
                                                text = "↓ ${dRound} MB/s",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFFFFB300)
                                            )
                                        }
                                        // Upload
                                        if (measuredUp != null && measuredUp > 0.0) {
                                            val uRound = (measuredUp * 10).toInt() / 10.0
                                            Text(
                                                text = "↑ ${uRound} MB/s",
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.skyBlue
                                            )
                                        }
                                    }
                                }

                                // Right: Name & Protocol
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = node.remark,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) colors.skyBlue else colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${node.protocol.uppercase()} • ${(node.panelName ?: "سرور ابری")}",
                                        fontSize = 8.5.sp,
                                        color = colors.textMuted
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Action Button: Stage 1 Latency -> Stage 2 Top 10 Lowest Latency Download Speed Test -> Sort Top-to-Bottom
                Button(
                    onClick = {
                        if (isTesting) {
                            activeTestJob?.cancel()
                            activeTestJob = null
                            isTesting = false
                            activeTestingKey = null
                            testingStage = ""
                            phaseStatus = ""
                        } else {
                            activeTestJob = coroutineScope.launch {
                                isTesting = true
                                try {
                                    val stage1Targets = testListMutex.withLock { testList.toList() }
                                    // Stage 1: Measure latency of all candidate links first
                                    phaseStatus = "مرحله ۱: در حال تست تاخیر ${stage1Targets.size} سرور..."
                                    testingStage = "تاخیر..."
                                    PingTester.testAllNodesLatency(
                                        nodes = stage1Targets,
                                        timeoutMs = 4500L,
                                        concurrency = 3,
                                        context = context,
                                        onNodePinged = { pingedNode, delay ->
                                            val pingedKey = PingTester.nodeSpeedKey(pingedNode)
                                            coroutineScope.launch {
                                                testListMutex.withLock {
                                                    if (delay <= 0L) {
                                                        com.asanvpn.app.data.NodeMetricsCache.clearThroughput(pingedNode)
                                                    }
                                                    var notifiedItem: VpnNode? = null
                                                    val updated = testList.map { item ->
                                                        if (PingTester.nodeSpeedKey(item) == pingedKey) {
                                                            val next = if (delay <= 0L) {
                                                                item.copy(latencyMs = delay, downloadSpeedMBs = null, uploadSpeedMBs = null)
                                                            } else {
                                                                item.copy(latencyMs = delay)
                                                            }
                                                            notifiedItem = next
                                                            next
                                                        } else item
                                                    }
                                                    testList = sortNodesBySpeedDescending(updated) { speedForMode(it, selectedTestMode) }
                                                    notifiedItem?.let(onNodeUpdated)
                                                }
                                            }
                                        }
                                    )
                                    if (!isActive) return@launch

                                    // Stage 2: Select top 10 lowest-latency links and run selected Download / Upload / Both test
                                    val snapshotAfterPing = testListMutex.withLock { testList.toList() }
                                    val top10 = selectTopLowLatencyNodesForSpeedTest(snapshotAfterPing, maxCount = 10)
                                    if (top10.isEmpty()) {
                                        phaseStatus = "هیچ سروری به تست تاخیر پاسخ نداد"
                                        return@launch
                                    }

                                    var skippedDisconnectedUpload = 0
                                    for ((idx, target) in top10.withIndex()) {
                                        if (!isActive) break
                                        val targetKey = PingTester.nodeSpeedKey(target)
                                        activeTestingKey = targetKey

                                        val isActiveNode = !currentSelectedRemark.isNullOrBlank() &&
                                            target.remark.trim().equals(currentSelectedRemark.trim(), ignoreCase = true)

                                        var newDown: Double? = target.downloadSpeedMBs
                                        var newUp: Double? = target.uploadSpeedMBs

                                        if (selectedTestMode == SpeedTestMode.DOWNLOAD || selectedTestMode == SpeedTestMode.BOTH) {
                                            testingStage = "دانلود..."
                                            phaseStatus = "مرحله ۲: تست دانلود ${idx + 1}/${top10.size} لینک کم‌تاخیرتر..."
                                            val down = PingTester.measureDownloadSpeed(
                                                node = target,
                                                payloadMB = selectedPayloadMB,
                                                timeoutMs = 7000L,
                                                isActiveNode = isActiveNode
                                            )
                                            newDown = down ?: 0.0
                                        }

                                        if ((selectedTestMode == SpeedTestMode.UPLOAD || selectedTestMode == SpeedTestMode.BOTH) && isActive) {
                                            val canUploadTest = !com.asanvpn.app.service.v2ray.V2RayCoreManager.isRunning ||
                                                isActiveNode ||
                                                com.asanvpn.app.service.aether.AetherManager.isAetherNode(target)
                                            if (canUploadTest) {
                                                testingStage = "آپلود..."
                                                phaseStatus = "مرحله ۲: تست آپلود ${idx + 1}/${top10.size} لینک کم‌تاخیرتر..."
                                                val up = PingTester.measureUploadSpeed(
                                                    node = target,
                                                    payloadMB = selectedPayloadMB,
                                                    timeoutMs = 12000L,
                                                    isActiveNode = isActiveNode
                                                )
                                                newUp = up ?: 0.0
                                            } else {
                                                skippedDisconnectedUpload++
                                            }
                                        }

                                        testListMutex.withLock {
                                            var updatedNode: VpnNode? = null
                                            val nextList = testList.map { item ->
                                                if (PingTester.nodeSpeedKey(item) == targetKey) {
                                                    val next = item.copy(
                                                        downloadSpeedMBs = newDown,
                                                        uploadSpeedMBs = newUp
                                                    )
                                                    updatedNode = next
                                                    next
                                                } else item
                                            }
                                            testList = sortNodesBySpeedDescending(nextList) { speedForMode(it, selectedTestMode) }
                                            updatedNode?.let(onNodeUpdated)
                                        }
                                    }
                                    if (isActive) {
                                        testListMutex.withLock {
                                            testList = sortNodesBySpeedDescending(testList) { speedForMode(it, selectedTestMode) }
                                        }
                                        phaseStatus = if (skippedDisconnectedUpload > 0) {
                                            "تست ${top10.size} لینک تکمیل شد (آپلود سایر سرورها فقط در حالت قطع ممکن است)"
                                        } else {
                                            "تست ${selectedTestMode.labelFa} ${top10.size} لینک برتر تکمیل و مرتب شد"
                                        }
                                    }
                                } finally {
                                    isTesting = false
                                    activeTestingKey = null
                                    testingStage = ""
                                    activeTestJob = null
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isTesting) colors.coralRed else colors.skyBlue,
                        contentColor = Color.White
                    )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (isTesting) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (isTesting) "توقف سنجش سرعت" else "شروع تست سرعت (تاخیر + ${selectedTestMode.labelFa} ۱۰ لینک برتر)",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
