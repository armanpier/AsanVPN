package com.asanvpn.app.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.asanvpn.app.ui.theme.LuxuryTheme
import com.asanvpn.app.ui.theme.luxuryCushion
import com.asanvpn.app.ui.theme.luxuryWell
import com.asanvpn.app.ui.theme.rememberIsTv
import com.asanvpn.app.ui.theme.tvClickable
import com.asanvpn.app.ui.theme.tvFocusHighlight
import com.asanvpn.app.service.PingTester
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.util.AppFilterHelper
import com.asanvpn.app.util.FamilySafePinHelper
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.data.models.VpnNode
import com.asanvpn.app.util.AppFilterItem
import kotlinx.coroutines.launch

private enum class SafePinDialogMode {
    CREATE_NEW,
    VERIFY_TO_DISABLE,
    VERIFY_OLD_TO_CHANGE
}

@Composable
fun AppFilterDialog(
    initialEnabled: Boolean,
    initialWhitelist: Set<String>,
    initialSpeedOptEnabled: Boolean = false,
    initialGeminiOptEnabled: Boolean = false,
    initialPsiphonEnabled: Boolean = true,
    initialPsiphonServices: Set<PsiphonService> = PsiphonService.DEFAULT_SERVICES,
    initialVoiceCallOptEnabled: Boolean = false,
    initialFamilySafeEnabled: Boolean = false,
    hasFamilySafePin: Boolean = false,
    onVerifyFamilySafePin: (String) -> Boolean = { false },
    onCreateFamilySafePinHash: (String) -> String = { FamilySafePinHelper.hashPin(it) },
    isVpnConnected: Boolean,
    isUnlimitedTier: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (
        enabled: Boolean,
        whitelist: Set<String>,
        speedOptEnabled: Boolean,
        geminiOptEnabled: Boolean,
        psiphonOptEnabled: Boolean,
        voiceCallOptEnabled: Boolean,
        familySafeEnabled: Boolean,
        newFamilySafePinHash: String?,
        psiphonServices: Set<PsiphonService>
    ) -> Unit
) {
    val context = LocalContext.current
    val colors = LuxuryTheme.colors
    val coroutineScope = rememberCoroutineScope()

    val configuration = LocalConfiguration.current
    val isTv = rememberIsTv()
    val closeFocusRequester = remember { FocusRequester() }
    val screenHeight = configuration.screenHeightDp.dp
    val screenWidth = configuration.screenWidthDp.dp
    val isLandscapeTv = isTv || (screenWidth > screenHeight + 80.dp)
    val isSmallScreen = !isLandscapeTv && (screenHeight < 680.dp || screenWidth <= 365.dp)

    LaunchedEffect(isLandscapeTv) {
        if (isLandscapeTv) {
            kotlinx.coroutines.delay(150L)
            try { closeFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    var isEnabled by remember { mutableStateOf(initialEnabled) }
    var isSpeedOptEnabled by remember { mutableStateOf(initialSpeedOptEnabled) }
    var isGeminiOptEnabled by remember { mutableStateOf(initialGeminiOptEnabled) }
    var isPsiphonEnabled by remember { mutableStateOf(initialPsiphonEnabled) }
    var selectedPsiphonServices by remember { mutableStateOf(initialPsiphonServices) }
    var showPsiphonServicesDialog by remember { mutableStateOf(false) }
    var isVoiceCallOptEnabled by remember { mutableStateOf(initialVoiceCallOptEnabled) }
    var isFamilySafeEnabled by remember { mutableStateOf(initialFamilySafeEnabled) }
    var pendingFamilySafePinHash by remember { mutableStateOf<String?>(null) }
    var pendingPlainPin by remember { mutableStateOf<String?>(null) }
    var safePinDialogMode by remember { mutableStateOf<SafePinDialogMode?>(null) }
    var wrongSafePinAttempts by remember { mutableStateOf(0) }
    var safePinLockUntilMs by remember { mutableStateOf(0L) }
    var isGeminiTesting by remember { mutableStateOf(false) }
    var geminiTestStatus by remember { mutableStateOf<String?>(null) }
    var isPsiphonTesting by remember { mutableStateOf(false) }
    var psiphonTestStatus by remember { mutableStateOf<String?>(null) }
    val guardNodesAvail = remember(showPsiphonServicesDialog, isTv, isUnlimitedTier) {
        if (isTv || isUnlimitedTier) emptyList() else com.asanvpn.app.data.VpnRepository(context).getCachedGeminiGuardNodes()
    }
    var isUdpTesting by remember { mutableStateOf(false) }
    var udpTestStatus by remember { mutableStateOf<String?>(null) }
    val appPrefs = remember { com.asanvpn.app.data.PreferencesManager(context) }
    var isBootAutoConnectEnabled by remember { mutableStateOf(appPrefs.isAutoConnectOnBootEnabled) }
    var isTransitionKillSwitchEnabled by remember { mutableStateOf(appPrefs.isTransitionKillSwitchEnabled) }
    var isTlsFragmentEnabled by remember { mutableStateOf(appPrefs.isTlsFragmentFallbackEnabled) }
    var isLeakTesting by remember { mutableStateOf(false) }
    var leakReport by remember { mutableStateOf<com.asanvpn.app.util.NetworkLeakTester.LeakCheckReport?>(null) }
    val selectedPackages = remember { mutableStateListOf<String>().apply { addAll(initialWhitelist) } }
    var showAppSelectionMenu by remember { mutableStateOf(false) }

    val hasAnySafePin = hasFamilySafePin || !pendingFamilySafePinHash.isNullOrBlank()
    val verifyCurrentSafePin: (String) -> Boolean = { entered ->
        val normalized = FamilySafePinHelper.normalizeDigits(entered)
        val pending = pendingPlainPin
        if (pending != null) {
            normalized == pending
        } else {
            onVerifyFamilySafePin(normalized)
        }
    }
    val onFamilySafeToggleClick = {
        if (!isFamilySafeEnabled) {
            if (!hasAnySafePin) {
                safePinDialogMode = SafePinDialogMode.CREATE_NEW
            } else {
                isFamilySafeEnabled = true
            }
        } else {
            safePinDialogMode = SafePinDialogMode.VERIFY_TO_DISABLE
        }
    }

    var searchQuery by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<AppFilterItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        isLoading = true
        val apps = AppFilterHelper.loadInstalledApps(context)
        installedApps = apps
        isLoading = false
    }

    val filteredApps = remember(installedApps, searchQuery) {
        if (searchQuery.isBlank()) {
            installedApps
        } else {
            val q = searchQuery.trim().lowercase()
            installedApps.filter {
                it.name.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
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
                // ==================== 1. FIXED HEADER (ALWAYS VISIBLE AT TOP) ====================
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isSmallScreen) 32.dp else 36.dp)
                            .focusRequester(closeFocusRequester)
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

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = null,
                                tint = colors.jadeGreen,
                                modifier = Modifier.size(if (isSmallScreen) 17.dp else 20.dp)
                            )
                            Text(
                                text = if (isSmallScreen) "تنظیمات و فیلتر برنامه‌ها" else "فیلتر برنامه‌ها و بهینه‌سازی (App Filter)",
                                fontSize = if (isSmallScreen) 14.sp else 16.5.sp,
                                fontWeight = FontWeight.Black,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                        Text(
                            text = "انتخاب برنامه‌های مجاز جهت عبور از فیلترشکن",
                            fontSize = if (isSmallScreen) 10.sp else 11.5.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(if (isSmallScreen) 32.dp else 36.dp)
                            .luxuryCushion(shape = CircleShape, elevation = 2.dp)
                            .tvClickable(shape = CircleShape, glowColor = colors.amberWarning) {
                                // Select popular apps with 1 click
                                val popularInstalled = installedApps
                                    .filter { it.packageName in AppFilterHelper.POPULAR_PACKAGES }
                                    .map { it.packageName }
                                var addedCount = 0
                                for (pkg in popularInstalled) {
                                    if (!selectedPackages.contains(pkg)) {
                                        selectedPackages.add(pkg)
                                        addedCount++
                                    }
                                }
                                if (!isEnabled) isEnabled = true
                                Toast.makeText(
                                    context,
                                    "برنامه‌های محبوب انتخاب شدند (${popularInstalled.size} برنامه)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = "برنامه‌های محبوب",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(if (isSmallScreen) 8.dp else 12.dp))

                // ==================== 2. SCROLLABLE BODY (WEIGHT 1F) ====================
                // Everything scrolls smoothly in a single LazyColumn so the Save/Cancel buttons
                // are ALWAYS pinned at the bottom and never clipped, even on Galaxy A5!
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(if (isSmallScreen) 8.dp else 10.dp)
                ) {
                    // ITEM: MASTER SWITCH CARD (WHITELIST)
                    item(key = "whitelist_card") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .luxuryCushion(
                                    shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                    elevation = 4.dp
                                )
                                .border(
                                    1.dp,
                                    if (isEnabled) colors.jadeGreen.copy(alpha = 0.4f) else Color.Transparent,
                                    RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                )
                                .padding(
                                    horizontal = if (isSmallScreen) 12.dp else 14.dp,
                                    vertical = if (isSmallScreen) 10.dp else 12.dp
                                )
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = colors.jadeGreen) {
                                            val next = !isEnabled
                                            isEnabled = next
                                            if (next && selectedPackages.isEmpty()) {
                                                showAppSelectionMenu = true
                                            }
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Switch(
                                        checked = isEnabled,
                                        onCheckedChange = { checked ->
                                            isEnabled = checked
                                            if (checked && selectedPackages.isEmpty()) {
                                                showAppSelectionMenu = true
                                            }
                                        },
                                        modifier = Modifier.focusProperties { canFocus = false },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = colors.jadeGreen,
                                            uncheckedThumbColor = colors.textSecondary,
                                            uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                        )
                                    )

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        Text(
                                            text = "حالت لیست سفید (Whitelist)",
                                            fontSize = if (isSmallScreen) 12.5.sp else 13.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.textPrimary,
                                            textAlign = TextAlign.Right
                                        )
                                        Text(
                                            text = if (isEnabled)
                                                "فقط برنامه‌های تیک‌خورده (${selectedPackages.size} برنامه) از فیلترشکن رد می‌شوند"
                                            else
                                                "غیرفعال: تمام ترافیک دستگاه از فیلترشکن عبور می‌کند",
                                            fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                            color = if (isEnabled) colors.jadeGreen else colors.textSecondary,
                                            textAlign = TextAlign.Right
                                        )
                                    }
                                }

                                // Prominent Button to open the app selection menu
                                if (isEnabled) {
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(colors.jadeGreen.copy(alpha = 0.14f))
                                            .border(1.dp, colors.jadeGreen.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                            .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = colors.jadeGreen) { showAppSelectionMenu = true }
                                            .padding(horizontal = 12.dp, vertical = 9.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.ChevronLeft,
                                                contentDescription = "باز کردن منوی انتخاب برنامه‌ها",
                                                tint = colors.jadeGreen,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Column(horizontalAlignment = Alignment.End) {
                                                    Text(
                                                        text = "منوی انتخاب برنامه‌ها",
                                                        fontSize = if (isSmallScreen) 12.sp else 13.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = colors.jadeGreen
                                                    )
                                                    Text(
                                                        text = if (selectedPackages.isEmpty())
                                                            "هیچ برنامه‌ای انتخاب نشده (برای باز کردن منو لمس کنید)"
                                                        else
                                                            "${selectedPackages.size} برنامه مجاز انتخاب شده (لمس جهت ویرایش)",
                                                        fontSize = if (isSmallScreen) 9.5.sp else 10.5.sp,
                                                        color = if (selectedPackages.isEmpty()) Color(0xFFF59E0B) else colors.textSecondary
                                                    )
                                                }
                                                Icon(
                                                    imageVector = Icons.Default.Apps,
                                                    contentDescription = null,
                                                    tint = colors.jadeGreen,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // IF WHITELIST IS DISABLED: place tip right under Whitelist card so bottom settings stay cleanly at bottom
                    if (!isEnabled) {
                        item(key = "whitelist_disabled_info") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryWell(shape = RoundedCornerShape(16.dp))
                                    .padding(10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "💡 در حال حاضر تمام ترافیک برنامه‌ها از فیلترشکن عبور می‌کند. برای انتخاب برنامه‌های خاص، کلید «حالت لیست سفید» بالا را روشن کنید.",
                                    fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                    color = colors.textSecondary,
                                    textAlign = TextAlign.Center,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                    }

                    // ITEM: SPEED OPTIMIZATION CARD
                    item(key = "speed_opt_card") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .luxuryCushion(
                                    shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                    elevation = 4.dp
                                )
                                .border(
                                    1.dp,
                                    if (isSpeedOptEnabled) Color(0xFF38BDF8).copy(alpha = 0.4f) else Color.Transparent,
                                    RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                )
                                .tvClickable(shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp), glowColor = Color(0xFF38BDF8)) { isSpeedOptEnabled = !isSpeedOptEnabled }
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
                                Switch(
                                    checked = isSpeedOptEnabled,
                                    onCheckedChange = { isSpeedOptEnabled = it },
                                    modifier = Modifier.focusProperties { canFocus = false },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = Color(0xFF0284C7),
                                        uncheckedThumbColor = colors.textSecondary,
                                        uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                    )
                                )

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 10.dp),
                                    horizontalAlignment = Alignment.End
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "بهینه‌سازی هوشمند سرعت دانلود",
                                            fontSize = if (isSmallScreen) 12.5.sp else 13.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.textPrimary,
                                            textAlign = TextAlign.Right
                                        )
                                        Icon(
                                            imageVector = Icons.Default.Speed,
                                            contentDescription = null,
                                            tint = Color(0xFF38BDF8),
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                    Text(
                                        text = if (isSpeedOptEnabled)
                                            "فعال: تست ۵ سرور برتر با دانلود ۴ مگابایت در پس‌زمینه و سوییچ خودکار به سریع‌ترین سرور"
                                        else
                                            "غیرفعال: اتصال طبق کمترین پینگ (صرفه‌جویی باتری و حجم)",
                                        fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                        color = if (isSpeedOptEnabled) Color(0xFF38BDF8) else colors.textSecondary,
                                        textAlign = TextAlign.Right
                                    )
                                }
                            }
                        }
                    }

                    if (!isTv) {
                        val visiblePsiphonServices = if (isUnlimitedTier) {
                            selectedPsiphonServices - com.asanvpn.app.service.v2ray.PsiphonService.GEMINI
                        } else {
                            selectedPsiphonServices
                        }
                        val psiOffloadsGemini = !isUnlimitedTier && isPsiphonEnabled && (
                            com.asanvpn.app.service.v2ray.PsiphonService.GEMINI in selectedPsiphonServices ||
                            com.asanvpn.app.service.v2ray.PsiphonService.GOOGLE_ALL in selectedPsiphonServices
                        )

                        // ITEM: DEDICATED GEMINI SMART TUNNEL (VIP) CARD — visible to normal & vip users only (hidden on unlimited & TV)
                        if (!isUnlimitedTier) item(key = "gemini_opt_card") {
                            val gemNoGuardNoPsi = isGeminiOptEnabled && guardNodesAvail.isEmpty() && !psiOffloadsGemini
                            val gemAccent = if (gemNoGuardNoPsi) Color(0xFFF59E0B) else Color(0xFF10B981)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryCushion(
                                        shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                        elevation = 4.dp
                                    )
                                    .border(
                                        1.dp,
                                        if (isGeminiOptEnabled) gemAccent.copy(alpha = 0.55f) else Color.Transparent,
                                        RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                    )
                                    .padding(
                                        horizontal = if (isSmallScreen) 12.dp else 14.dp,
                                        vertical = if (isSmallScreen) 8.dp else 12.dp
                                    )
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    val onToggleGeminiSwitch: (Boolean) -> Unit = { enable ->
                                        isGeminiOptEnabled = enable
                                        if (enable) {
                                            // Only one auxiliary outbound (Gemini VIP OR Psiphon) may be active at once
                                            isPsiphonEnabled = false
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = gemAccent) {
                                                onToggleGeminiSwitch(!isGeminiOptEnabled)
                                            },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Switch(
                                            checked = isGeminiOptEnabled,
                                            onCheckedChange = { onToggleGeminiSwitch(it) },
                                            modifier = Modifier.focusProperties { canFocus = false },
                                            colors = SwitchDefaults.colors(
                                                checkedThumbColor = Color.White,
                                                checkedTrackColor = gemAccent,
                                                uncheckedThumbColor = colors.textSecondary,
                                                uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                            )
                                        )

                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(end = 10.dp),
                                            horizontalAlignment = Alignment.End
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    text = "تونل هوشمند هوش مصنوعی (Gemini VIP)",
                                                    fontSize = if (isSmallScreen) 12.5.sp else 13.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = colors.textPrimary,
                                                    textAlign = TextAlign.Right,
                                                    style = androidx.compose.ui.text.TextStyle(
                                                        textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                    )
                                                )
                                                Icon(
                                                    imageVector = Icons.Default.AutoAwesome,
                                                    contentDescription = null,
                                                    tint = gemAccent,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                            Text(
                                                text = when {
                                                    !isGeminiOptEnabled -> "غیرفعال: ترافیک Gemini مستقیم از سرور اصلی عبور می‌کند"
                                                    guardNodesAvail.isNotEmpty() -> {
                                                        val safeRemark = guardNodesAvail.first().remark
                                                            .replace("GoGuard", "VIP", ignoreCase = true)
                                                            .replace("گوگارد", "VIP")
                                                        "فعال (تونل اختصاصی VIP • $safeRemark)"
                                                    }
                                                    psiOffloadsGemini -> "فعال (مسیر جایگزین Psiphon)"
                                                    else -> "در حال آماده‌سازی مسیر VIP (یا کلید سایفون را روشن کنید)"
                                                },
                                                fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                                color = if (isGeminiOptEnabled) gemAccent else colors.textSecondary,
                                                textAlign = TextAlign.Right,
                                                style = androidx.compose.ui.text.TextStyle(
                                                    textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                )
                                            )
                                        }
                                    }

                                    if (isVpnConnected) {
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            if (!geminiTestStatus.isNullOrBlank()) {
                                                Text(
                                                    text = geminiTestStatus ?: "",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = if (geminiTestStatus?.startsWith("✅") == true) colors.jadeGreen else Color(0xFFEF4444),
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .padding(end = 4.dp),
                                                    textAlign = TextAlign.Right,
                                                    style = androidx.compose.ui.text.TextStyle(
                                                        textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                    )
                                                )
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    if (!isGeminiOptEnabled && !psiOffloadsGemini) {
                                                        geminiTestStatus = "⚠️ ابتدا کلید Gemini را روشن و ذخیره کنید"
                                                    } else if (!isGeminiTesting) {
                                                        isGeminiTesting = true
                                                        geminiTestStatus = "در حال تست زنده Gemini..."
                                                        coroutineScope.launch {
                                                            val targetGuard = if (isGeminiOptEnabled) guardNodesAvail.firstOrNull() else null
                                                            val res = PingTester.testLiveGeminiConnectivity(timeoutMs = 10000L, activeNode = targetGuard)
                                                            isGeminiTesting = false
                                                            geminiTestStatus = if (res.isSuccess) {
                                                                val via = targetGuard?.remark
                                                                    ?.replace("GoGuard", "VIP", ignoreCase = true)
                                                                    ?.replace("گوگارد", "VIP")
                                                                    ?: "مسیر VIP"
                                                                "✅ $via متصل است (${res.latencyMs}ms)"
                                                            } else {
                                                                "❌ ${res.message}"
                                                            }
                                                        }
                                                    }
                                                },
                                                enabled = !isGeminiTesting,
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, gemAccent.copy(alpha = 0.5f)),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.height(30.dp).tvFocusHighlight(shape = RoundedCornerShape(10.dp), glowColor = gemAccent)
                                            ) {
                                                Text(
                                                    text = if (isGeminiTesting) "در حال تست..." else "تست زنده Gemini",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = gemAccent
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // ITEM: PSIPHON (SERVICE SELECTOR) CARD
                        item(key = "psiphon_opt_card") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryCushion(
                                        shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                        elevation = 4.dp
                                    )
                                    .border(
                                        1.dp,
                                        if (isPsiphonEnabled) Color(0xFFEA580C).copy(alpha = 0.55f) else Color.Transparent,
                                        RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                    )
                                    .padding(
                                        horizontal = if (isSmallScreen) 12.dp else 14.dp,
                                        vertical = if (isSmallScreen) 8.dp else 12.dp
                                    )
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    val onTogglePsiphonSwitch: (Boolean) -> Unit = { enable ->
                                        isPsiphonEnabled = enable
                                        if (enable) {
                                            if (!isUnlimitedTier) {
                                                // Users with dedicated Gemini VIP button must have Gemini OFF when Psiphon is ON (single outbound rule)
                                                isGeminiOptEnabled = false
                                            }
                                            if (visiblePsiphonServices.isEmpty()) {
                                                selectedPsiphonServices = selectedPsiphonServices +
                                                    com.asanvpn.app.service.v2ray.PsiphonService.DEFAULT_NON_GEMINI_SERVICES
                                            }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = Color(0xFFEA580C)) { onTogglePsiphonSwitch(!isPsiphonEnabled) },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Switch(
                                            checked = isPsiphonEnabled,
                                            onCheckedChange = { onTogglePsiphonSwitch(it) },
                                            modifier = Modifier.focusProperties { canFocus = false },
                                            colors = SwitchDefaults.colors(
                                                checkedThumbColor = Color.White,
                                                checkedTrackColor = Color(0xFFEA580C),
                                                uncheckedThumbColor = colors.textSecondary,
                                                uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                            )
                                        )

                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .padding(end = 10.dp),
                                            horizontalAlignment = Alignment.End
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    text = "سایفون اختصاصی سرویس‌ها (Psiphon)",
                                                    fontSize = if (isSmallScreen) 12.5.sp else 13.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = colors.textPrimary,
                                                    textAlign = TextAlign.Right,
                                                    style = androidx.compose.ui.text.TextStyle(
                                                        textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                    )
                                                )
                                                Icon(
                                                    imageVector = Icons.Default.Public,
                                                    contentDescription = null,
                                                    tint = Color(0xFFEA580C),
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                            val guardHandlesGem = !isUnlimitedTier && isGeminiOptEnabled && guardNodesAvail.isNotEmpty()
                                            val selectedNamesText = if (visiblePsiphonServices.isEmpty()) {
                                                "⚠️ هیچ سرویسی انتخاب نشده است"
                                            } else {
                                                visiblePsiphonServices.joinToString("، ") { it.titleFa }
                                            }
                                            Text(
                                                text = when {
                                                    !isPsiphonEnabled -> "غیرفعال: ترافیک سایفون خاموش است"
                                                    visiblePsiphonServices.isEmpty() -> "⚠️ هیچ سرویسی انتخاب نشده است"
                                                    guardHandlesGem && visiblePsiphonServices == setOf(com.asanvpn.app.service.v2ray.PsiphonService.GEMINI) ->
                                                        "جیمینای روی VIP فعال است؛ برای سایر سرویس‌ها دکمه سرویس‌ها را تنظیم کنید"
                                                    guardHandlesGem && com.asanvpn.app.service.v2ray.PsiphonService.GEMINI in visiblePsiphonServices ->
                                                        "فعال برای: $selectedNamesText (Gemini روی VIP)"
                                                    else -> "فعال برای: $selectedNamesText (با سوییچ خودکار)"
                                                },
                                                fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                                color = if (isPsiphonEnabled) Color(0xFFEA580C) else colors.textSecondary,
                                                textAlign = TextAlign.Right,
                                                style = androidx.compose.ui.text.TextStyle(
                                                    textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                )
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (!psiphonTestStatus.isNullOrBlank()) {
                                            Text(
                                                text = psiphonTestStatus ?: "",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (psiphonTestStatus?.startsWith("✅") == true) colors.jadeGreen else Color(0xFFEF4444),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .padding(end = 4.dp),
                                                textAlign = TextAlign.Right,
                                                style = androidx.compose.ui.text.TextStyle(
                                                    textDirection = androidx.compose.ui.text.style.TextDirection.Rtl
                                                )
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = { showPsiphonServicesDialog = true },
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, Color(0xFFEA580C).copy(alpha = 0.5f)),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(30.dp).tvFocusHighlight(shape = RoundedCornerShape(10.dp), glowColor = Color(0xFFEA580C))
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Tune,
                                                contentDescription = null,
                                                tint = Color(0xFFEA580C),
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = "سرویس‌ها (${visiblePsiphonServices.size})",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFFEA580C)
                                            )
                                        }
                                        if (isVpnConnected) {
                                            OutlinedButton(
                                                onClick = {
                                                    if (!isPsiphonEnabled) {
                                                        psiphonTestStatus = "⚠️ ابتدا کلید سایفون را روشن و ذخیره کنید"
                                                    } else if (visiblePsiphonServices.isEmpty()) {
                                                        psiphonTestStatus = "⚠️ ابتدا از دکمه «سرویس‌ها» حداقل یک سرویس انتخاب کنید"
                                                    } else if (!appPrefs.isPsiphonEnabled || !com.asanvpn.app.service.psiphon.PsiphonManager.shouldRunNow) {
                                                        psiphonTestStatus = "⚠️ برای راه‌اندازی سایفون، ابتدا «ذخیره و اعمال تنظیمات» را بزنید"
                                                    } else if (!isPsiphonTesting) {
                                                        isPsiphonTesting = true
                                                        psiphonTestStatus = "در حال تست Psiphon..."
                                                        coroutineScope.launch {
                                                            val res = PingTester.testLivePsiphonConnectivity(timeoutMs = 6000L)
                                                            isPsiphonTesting = false
                                                            psiphonTestStatus = if (res.isConnected) {
                                                                "✅ ${res.message} (${res.latencyMs}ms)"
                                                            } else {
                                                                "❌ ${res.message}"
                                                            }
                                                        }
                                                    }
                                                },
                                                enabled = !isPsiphonTesting,
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.height(30.dp).tvFocusHighlight(shape = RoundedCornerShape(10.dp), glowColor = Color(0xFFEA580C))
                                            ) {
                                                Text(
                                                    text = if (isPsiphonTesting) "در حال تست..." else "تست زنده Psiphon",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color(0xFFEA580C)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ITEM: VOICE CALL & CLUBHOUSE COMPATIBILITY CARD
                    item(key = "voice_call_opt_card") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .luxuryCushion(
                                    shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                    elevation = 4.dp
                                )
                                .border(
                                    1.dp,
                                    if (isVoiceCallOptEnabled) Color(0xFF10B981).copy(alpha = 0.5f) else Color.Transparent,
                                    RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                )
                                .padding(
                                    horizontal = if (isSmallScreen) 12.dp else 14.dp,
                                    vertical = if (isSmallScreen) 8.dp else 12.dp
                                )
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = Color(0xFF10B981)) { isVoiceCallOptEnabled = !isVoiceCallOptEnabled },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Switch(
                                        checked = isVoiceCallOptEnabled,
                                        onCheckedChange = { isVoiceCallOptEnabled = it },
                                        modifier = Modifier.focusProperties { canFocus = false },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = Color(0xFF059669),
                                            uncheckedThumbColor = colors.textSecondary,
                                            uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                        )
                                    )

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                text = "حالت تماس صوتی و کلاب‌هاوس (Voice Call)",
                                                fontSize = if (isSmallScreen) 12.5.sp else 13.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.textPrimary,
                                                textAlign = TextAlign.Right
                                            )
                                            Icon(
                                                imageVector = Icons.Default.PhoneInTalk,
                                                contentDescription = null,
                                                tint = Color(0xFF10B981),
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                        Text(
                                            text = if (isVoiceCallOptEnabled)
                                                "فعال: اتصال انحصاری به سرورهای دارای پروتکل UDP کامل (رفع قطعی صدا در کلاب‌هاوس، دیسکورد، تلگرام و واتساپ)"
                                            else
                                                "غیرفعال: اتصال بر اساس پینگ به تمامی سرورها بدون فیلتر UDP",
                                            fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                            color = if (isVoiceCallOptEnabled) Color(0xFF10B981) else colors.textSecondary,
                                            textAlign = TextAlign.Right
                                        )
                                    }
                                }

                                // Live UDP Connectivity Test Button
                                if (isVpnConnected) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    HorizontalDivider(
                                        color = colors.textSecondary.copy(alpha = 0.2f),
                                        thickness = 0.5.dp
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Button(
                                            onClick = {
                                                if (!isUdpTesting) {
                                                    isUdpTesting = true
                                                    udpTestStatus = "در حال تست ارسال بسته‌های صوتی UDP..."
                                                    coroutineScope.launch {
                                                        val res = PingTester.testLiveUdpConnectivity()
                                                        isUdpTesting = false
                                                        try {
                                                            val prefs = PreferencesManager(context)
                                                            val activeRemark = prefs.selectedServerRemark
                                                            val activeNode = VpnRepository(context).getCachedNodes().firstOrNull { it.remark == activeRemark }
                                                            if (activeNode != null) {
                                                                com.asanvpn.app.data.NodeMetricsCache.saveVoiceCallCompatibility(activeNode, res.isSuccess)
                                                            }
                                                        } catch (_: Exception) {}
                                                        if (res.isSuccess) {
                                                            udpTestStatus = "✅ ${res.message}"
                                                        } else {
                                                            udpTestStatus = "❌ ${res.message}"
                                                        }
                                                    }
                                                }
                                            },
                                            enabled = !isUdpTesting,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Color(0xFF10B981).copy(alpha = 0.15f),
                                                contentColor = Color(0xFF10B981)
                                            ),
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                        ) {
                                            if (isUdpTesting) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(12.dp),
                                                    color = Color(0xFF10B981),
                                                    strokeWidth = 2.dp
                                                )
                                                Spacer(modifier = Modifier.width(4.dp))
                                            }
                                            Text(
                                                text = if (isUdpTesting) "در حال تست..." else "تست ارسال UDP و صدا",
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }

                                        if (udpTestStatus != null) {
                                            Text(
                                                text = udpTestStatus ?: "",
                                                fontSize = 10.sp,
                                                color = if (udpTestStatus?.startsWith("✅") == true) colors.jadeGreen else Color(0xFFEF4444),
                                                textAlign = TextAlign.Right,
                                                modifier = Modifier.weight(1f).padding(start = 6.dp),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ITEM: FAMILY-SAFE / ADULT CONTENT FILTER CARD (LOWEST SETTINGS ITEM)
                    item(key = "family_safe_opt_card") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .luxuryCushion(
                                    shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                    elevation = 4.dp
                                )
                                .border(
                                    1.dp,
                                    if (isFamilySafeEnabled) Color(0xFF0EA5E9).copy(alpha = 0.55f) else Color.Transparent,
                                    RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                                )
                                .padding(
                                    horizontal = if (isSmallScreen) 12.dp else 14.dp,
                                    vertical = if (isSmallScreen) 8.dp else 12.dp
                                )
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = Color(0xFF0EA5E9)) { onFamilySafeToggleClick() },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Switch(
                                        checked = isFamilySafeEnabled,
                                        onCheckedChange = { onFamilySafeToggleClick() },
                                        modifier = Modifier.focusProperties { canFocus = false },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = Color(0xFF0284C7),
                                            uncheckedThumbColor = colors.textSecondary,
                                            uncheckedTrackColor = if (colors.isDark) Color(0xFF1E293B) else Color(0xFFCBD5E1)
                                        )
                                    )

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                text = "مسدودسازی سایت‌های غیراخلاقی (حالت خانواده)",
                                                fontSize = if (isSmallScreen) 12.sp else 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.textPrimary,
                                                textAlign = TextAlign.Right
                                            )
                                            Icon(
                                                imageVector = if (isFamilySafeEnabled) Icons.Default.Lock else Icons.Default.Shield,
                                                contentDescription = null,
                                                tint = Color(0xFF0EA5E9),
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                        Text(
                                            text = if (isFamilySafeEnabled)
                                                "فعال: مسدودسازی خودکار با DNS ایمن پرسرعت و روتینگ مستقیم (بدون کاهش سرعت • قفل‌شده با رمز ۵ رقمی)"
                                            else
                                                "غیرفعال: اولین بار برای فعال‌سازی رمز ۵ رقمی (۲ بار) تنظیم می‌شود و خاموش کردن نیازمند رمز است",
                                            fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                            color = if (isFamilySafeEnabled) Color(0xFF0EA5E9) else colors.textSecondary,
                                            textAlign = TextAlign.Right
                                        )
                                    }
                                }

                                if (hasAnySafePin) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "🔑 تغییر رمز ۵ رقمی",
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF0284C7),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color(0xFF0EA5E9).copy(alpha = 0.12f))
                                                .tvClickable(shape = RoundedCornerShape(8.dp), glowColor = Color(0xFF0EA5E9)) {
                                                    safePinDialogMode = SafePinDialogMode.VERIFY_OLD_TO_CHANGE
                                                }
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // ITEM: BATTERY OPTIMIZATION EXEMPTION (Standard in v2rayNG / Hiddify / Karing)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        item(key = "battery_exemption_card") {
                            val pm = remember(context) { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }
                            var isBatteryIgnored by remember {
                                mutableStateOf(pm?.isIgnoringBatteryOptimizations(context.packageName) == true)
                            }
                            val batterySettingsLauncher = rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult()
                            ) {
                                isBatteryIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
                            }
                            LaunchedEffect(Unit) {
                                isBatteryIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
                            }
                            val batteryCardShape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp)
                            val onBatteryCardClick = {
                                try {
                                    val intent = if (!isBatteryIgnored) {
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    } else {
                                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                    }
                                    batterySettingsLauncher.launch(intent)
                                } catch (_: Exception) {
                                    try {
                                        batterySettingsLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "تنظیمات باتری در این دستگاه در دسترس نیست", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryCushion(
                                        shape = batteryCardShape,
                                        elevation = 4.dp
                                    )
                                    .border(
                                        1.dp,
                                        if (isBatteryIgnored) colors.jadeGreen.copy(alpha = 0.45f) else Color(0xFFF59E0B).copy(alpha = 0.45f),
                                        batteryCardShape
                                    )
                                    .clip(batteryCardShape)
                                    .tvClickable(
                                        shape = batteryCardShape,
                                        glowColor = if (isBatteryIgnored) colors.jadeGreen else Color(0xFFF59E0B)
                                    ) {
                                        onBatteryCardClick()
                                    }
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
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(
                                                if (isBatteryIgnored) colors.jadeGreen.copy(alpha = 0.14f)
                                                else Color(0xFFF59E0B).copy(alpha = 0.14f)
                                            )
                                            .padding(horizontal = 8.dp, vertical = 5.dp)
                                    ) {
                                        Text(
                                            text = if (isBatteryIgnored) "معاف شده ✓" else "تنظیم کنید",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isBatteryIgnored) colors.jadeGreen else Color(0xFFD97706)
                                        )
                                    }

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(start = 10.dp),
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                text = "جلوگیری از قطع در پس‌زمینه (باتری)",
                                                fontSize = if (isSmallScreen) 12.sp else 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.textPrimary,
                                                textAlign = TextAlign.Right
                                            )
                                            Icon(
                                                imageVector = Icons.Default.Bolt,
                                                contentDescription = null,
                                                tint = if (isBatteryIgnored) colors.jadeGreen else Color(0xFFF59E0B),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Text(
                                            text = if (isBatteryIgnored)
                                                "فعال: سیستم عامل اجازه بستن فیلترشکن هنگام خاموشی صفحه را نمی‌دهد"
                                            else
                                                "پیشنهادی برای شیائومی/سامسونگ: لمس کنید تا در خواب صفحه اتصال قطع نشود",
                                            fontSize = if (isSmallScreen) 10.sp else 11.sp,
                                            color = if (isBatteryIgnored) colors.jadeGreen else colors.textSecondary,
                                            textAlign = TextAlign.Right
                                        )
                                    }
                                }
                            }
                        }

                        // ITEM: PHASE 2 & 1 CORE PROTECTION TOGGLES (KillSwitch, Boot Auto-Connect, TLS Fragment)
                        item(key = "advanced_protection_card") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryCushion(
                                        shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                        elevation = 4.dp
                                    )
                                    .padding(horizontal = if (isSmallScreen) 12.dp else 14.dp, vertical = if (isSmallScreen) 10.dp else 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) {
                                            val next = !isTransitionKillSwitchEnabled
                                            isTransitionKillSwitchEnabled = next
                                            appPrefs.isTransitionKillSwitchEnabled = next
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Switch(
                                        checked = isTransitionKillSwitchEnabled,
                                        onCheckedChange = {
                                            isTransitionKillSwitchEnabled = it
                                            appPrefs.isTransitionKillSwitchEnabled = it
                                        },
                                        modifier = Modifier.focusProperties { canFocus = false }
                                    )
                                    Column(modifier = Modifier.weight(1f).padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                                        Text("محافظ نشت هنگام سوییچ (KillSwitch)", fontSize = if (isSmallScreen) 11.5.sp else 12.5.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary, textAlign = TextAlign.Right)
                                        Text("حفظ تانل در زمان تغییر شبکه یا تعویض سرور", fontSize = 10.sp, color = colors.textSecondary, textAlign = TextAlign.Right)
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) {
                                            val next = !isTlsFragmentEnabled
                                            isTlsFragmentEnabled = next
                                            appPrefs.isTlsFragmentFallbackEnabled = next
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Switch(
                                        checked = isTlsFragmentEnabled,
                                        onCheckedChange = {
                                            isTlsFragmentEnabled = it
                                            appPrefs.isTlsFragmentFallbackEnabled = it
                                        },
                                        modifier = Modifier.focusProperties { canFocus = false }
                                    )
                                    Column(modifier = Modifier.weight(1f).padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                                        Text("تکه‌سازی TLS (ضد فیلترینگ SNI)", fontSize = if (isSmallScreen) 11.5.sp else 12.5.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary, textAlign = TextAlign.Right)
                                        Text("فعال فقط برای مسیرهای سازگار TLS/WS/gRPC", fontSize = 10.sp, color = colors.textSecondary, textAlign = TextAlign.Right)
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) {
                                            val next = !isBootAutoConnectEnabled
                                            isBootAutoConnectEnabled = next
                                            appPrefs.isAutoConnectOnBootEnabled = next
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Switch(
                                        checked = isBootAutoConnectEnabled,
                                        onCheckedChange = {
                                            isBootAutoConnectEnabled = it
                                            appPrefs.isAutoConnectOnBootEnabled = it
                                        },
                                        modifier = Modifier.focusProperties { canFocus = false }
                                    )
                                    Column(modifier = Modifier.weight(1f).padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                                        Text("اتصال خودکار پس از روشن شدن دستگاه", fontSize = if (isSmallScreen) 11.5.sp else 12.5.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary, textAlign = TextAlign.Right)
                                        Text("بازگشت خودکار فقط روی اینترنت تاییدشده", fontSize = 10.sp, color = colors.textSecondary, textAlign = TextAlign.Right)
                                    }
                                }
                            }
                        }

                        // ITEM: PHASE 3.2 1-TAP IP/DNS/IPV6 LEAK CHECK CARD
                        item(key = "leak_check_card") {
                            val borderColor = when (leakReport?.severity) {
                                com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.SAFE -> colors.jadeGreen.copy(alpha = 0.5f)
                                com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.WARNING -> Color(0xFFF59E0B).copy(alpha = 0.5f)
                                com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.LEAK_DETECTED -> Color(0xFFEF4444).copy(alpha = 0.55f)
                                null -> colors.skyBlue.copy(alpha = 0.35f)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .luxuryCushion(
                                        shape = RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp),
                                        elevation = 4.dp
                                    )
                                    .border(1.dp, borderColor, RoundedCornerShape(if (isSmallScreen) 16.dp else 20.dp))
                                    .padding(horizontal = if (isSmallScreen) 12.dp else 14.dp, vertical = if (isSmallScreen) 10.dp else 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = {
                                            if (!isLeakTesting) {
                                                isLeakTesting = true
                                                coroutineScope.launch {
                                                    try {
                                                        leakReport = com.asanvpn.app.util.NetworkLeakTester.runQuickLeakCheck()
                                                    } finally {
                                                        isLeakTesting = false
                                                    }
                                                }
                                            }
                                        },
                                        enabled = !isLeakTesting,
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        Text(if (isLeakTesting) "در حال بررسی..." else "شروع تست نشت", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Column(modifier = Modifier.weight(1f).padding(start = 10.dp), horizontalAlignment = Alignment.End) {
                                        Text("تست نشت IP و DNS", fontSize = if (isSmallScreen) 12.sp else 13.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary, textAlign = TextAlign.Right)
                                        Text("بررسی آی‌پی خروجی، IPv6 و نشت DNS", fontSize = 10.sp, color = colors.textSecondary, textAlign = TextAlign.Right)
                                    }
                                }
                                leakReport?.let { rep ->
                                    Text(
                                        text = rep.summaryFa,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = when (rep.severity) {
                                            com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.SAFE -> colors.jadeGreen
                                            com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.WARNING -> Color(0xFFD97706)
                                            com.asanvpn.app.util.NetworkLeakTester.LeakSeverity.LEAK_DETECTED -> Color(0xFFEF4444)
                                        },
                                        textAlign = TextAlign.Right,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text(
                                        text = "IPv6: ${rep.ipv6Status} | DNS: ${rep.dnsStatus}",
                                        fontSize = 9.5.sp,
                                        color = colors.textSecondary,
                                        textAlign = TextAlign.Right,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }

                    // IF WHITELIST IS ENABLED: app selection section
                    if (isEnabled) {
                        // IF WHITELIST IS ENABLED:
                        // Dedicated Full Menu Banner Button
                        item(key = "open_menu_banner") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(colors.jadeGreen.copy(alpha = 0.12f))
                                    .border(1.dp, colors.jadeGreen.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                    .clickable { showAppSelectionMenu = true }
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.OpenInFull,
                                        contentDescription = "باز کردن منوی کامل",
                                        tint = colors.jadeGreen,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = "باز کردن منوی تمام‌صفحه انتخاب برنامه‌ها (${selectedPackages.size})",
                                            fontSize = if (isSmallScreen) 11.5.sp else 12.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.jadeGreen
                                        )
                                        Icon(
                                            imageVector = Icons.Default.Apps,
                                            contentDescription = null,
                                            tint = colors.jadeGreen,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Search bar (hidden on Android TV)
                        if (!isTv) {
                            item(key = "app_search_bar") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .luxuryWell(shape = RoundedCornerShape(14.dp))
                                        .padding(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Search,
                                            contentDescription = "جستجو",
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        TextField(
                                            value = searchQuery,
                                            onValueChange = { searchQuery = it },
                                            placeholder = {
                                                Text(
                                                    text = "جستجوی نام یا شناسه برنامه...",
                                                    fontSize = 11.5.sp,
                                                    color = colors.textSecondary.copy(alpha = 0.7f)
                                                )
                                            },
                                            modifier = Modifier.weight(1f),
                                            singleLine = true,
                                            colors = TextFieldDefaults.colors(
                                                focusedContainerColor = Color.Transparent,
                                                unfocusedContainerColor = Color.Transparent,
                                                focusedIndicatorColor = Color.Transparent,
                                                unfocusedIndicatorColor = Color.Transparent,
                                                cursorColor = colors.jadeGreen,
                                                focusedTextColor = colors.textPrimary,
                                                unfocusedTextColor = colors.textPrimary
                                            )
                                        )
                                        if (searchQuery.isNotEmpty()) {
                                            IconButton(
                                                onClick = { searchQuery = "" },
                                                modifier = Modifier.size(22.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Clear,
                                                    contentDescription = "پاک کردن",
                                                    tint = colors.textSecondary,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Quick Action Buttons
                        item(key = "app_quick_actions") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.jadeGreen.copy(alpha = 0.15f))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = "${selectedPackages.size} برنامه انتخاب شده",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.jadeGreen
                                    )
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = "انتخاب همه",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.skyBlue,
                                        modifier = Modifier
                                            .clickable {
                                                for (app in filteredApps) {
                                                    if (!selectedPackages.contains(app.packageName)) {
                                                        selectedPackages.add(app.packageName)
                                                    }
                                                }
                                            }
                                            .padding(2.dp)
                                    )
                                    Text(
                                        text = "|",
                                        fontSize = 10.5.sp,
                                        color = colors.textSecondary.copy(alpha = 0.4f)
                                    )
                                    Text(
                                        text = "لغو همه",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.coralRed,
                                        modifier = Modifier
                                            .clickable {
                                                selectedPackages.clear()
                                            }
                                            .padding(2.dp)
                                    )
                                }
                            }
                        }

                        // App items
                        if (isLoading) {
                            item(key = "loading_apps") {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(120.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    CircularProgressIndicator(
                                        color = colors.jadeGreen,
                                        modifier = Modifier.size(28.dp),
                                        strokeWidth = 2.5.dp
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "درحال بارگذاری لیست برنامه‌ها...",
                                        fontSize = 11.sp,
                                        color = colors.textSecondary
                                    )
                                }
                            }
                        } else if (filteredApps.isEmpty()) {
                            item(key = "no_apps_found") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(80.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = if (searchQuery.isNotEmpty()) "برنامه‌ای با این مشخصات یافت نشد" else "هیچ برنامه‌ای یافت نشد",
                                        fontSize = 11.5.sp,
                                        color = colors.textSecondary
                                    )
                                }
                            }
                        } else {
                            items(filteredApps, key = { it.packageName }) { app ->
                                val isSelected = selectedPackages.contains(app.packageName)
                                val isPopular = app.packageName in AppFilterHelper.POPULAR_PACKAGES

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (isSelected) colors.jadeGreen.copy(alpha = 0.08f) else Color.Transparent
                                        )
                                        .clickable(enabled = isEnabled) {
                                            if (isSelected) {
                                                selectedPackages.remove(app.packageName)
                                            } else {
                                                selectedPackages.add(app.packageName)
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { checked ->
                                            if (checked) {
                                                if (!selectedPackages.contains(app.packageName)) {
                                                    selectedPackages.add(app.packageName)
                                                }
                                            } else {
                                                selectedPackages.remove(app.packageName)
                                            }
                                        },
                                        enabled = isEnabled,
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = colors.jadeGreen,
                                            uncheckedColor = colors.textSecondary.copy(alpha = 0.5f),
                                            checkmarkColor = Color.White
                                        )
                                    )

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 6.dp),
                                        horizontalAlignment = Alignment.End
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            if (isPopular) {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .background(Color(0xFFF59E0B).copy(alpha = 0.15f))
                                                        .padding(horizontal = 4.dp, vertical = 1.dp)
                                                ) {
                                                    Text(
                                                        text = "محبوب",
                                                        fontSize = 8.5.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = Color(0xFFF59E0B)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = app.name,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (isEnabled) colors.textPrimary else colors.textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                textAlign = TextAlign.Right
                                            )
                                        }
                                        Text(
                                            text = app.packageName,
                                            fontSize = 9.5.sp,
                                            color = colors.textSecondary.copy(alpha = 0.7f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Right
                                        )
                                    }

                                    if (app.iconBitmap != null) {
                                        Image(
                                            bitmap = app.iconBitmap.asImageBitmap(),
                                            contentDescription = app.name,
                                            modifier = Modifier
                                                .size(30.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(30.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (colors.isDark) Color(0xFF1E293B) else Color(0xFFE2E8F0)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Android,
                                                contentDescription = null,
                                                tint = colors.textSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // ==================== 3. FIXED FOOTER (ALWAYS VISIBLE & PINNED AT BOTTOM) ====================
                Spacer(modifier = Modifier.height(if (isSmallScreen) 6.dp else 10.dp))

                if (isVpnConnected) {
                    Text(
                        text = "⚡ جهت اعمال قوانین جدید، پس از ذخیره ارتباط یک‌بار بازنشانی می‌شود.",
                        fontSize = if (isSmallScreen) 9.5.sp else 10.5.sp,
                        color = colors.amberWarning,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(bottom = if (isSmallScreen) 2.dp else 4.dp)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .height(if (isSmallScreen) 40.dp else 46.dp)
                            .tvFocusHighlight(shape = RoundedCornerShape(if (isSmallScreen) 12.dp else 16.dp), glowColor = colors.coralRed),
                        shape = RoundedCornerShape(if (isSmallScreen) 12.dp else 16.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            colors.textSecondary.copy(alpha = 0.3f)
                        )
                    ) {
                        Text(
                            text = "انصراف",
                            fontSize = if (isSmallScreen) 12.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.textSecondary
                        )
                    }

                    Button(
                        onClick = {
                            if (isEnabled && selectedPackages.isEmpty()) {
                                Toast.makeText(
                                    context,
                                    "لطفاً حداقل یک برنامه را انتخاب کنید یا فیلتر را خاموش نمایید",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@Button
                            }
                            onSave(
                                isEnabled,
                                selectedPackages.toSet(),
                                isSpeedOptEnabled,
                                if (isTv) false else isGeminiOptEnabled,
                                if (isTv) false else isPsiphonEnabled,
                                isVoiceCallOptEnabled,
                                isFamilySafeEnabled,
                                pendingFamilySafePinHash,
                                selectedPsiphonServices
                            )
                            onDismiss()
                        },
                        modifier = Modifier
                            .weight(1.5f)
                            .height(if (isSmallScreen) 40.dp else 46.dp)
                            .tvFocusHighlight(shape = RoundedCornerShape(if (isSmallScreen) 12.dp else 16.dp), glowColor = colors.jadeGreen),
                        shape = RoundedCornerShape(if (isSmallScreen) 12.dp else 16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.Transparent
                        ),
                        contentPadding = PaddingValues()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color(0xFF059669), Color(0xFF10B981), Color(0xFF34D399))
                                    ),
                                    shape = RoundedCornerShape(if (isSmallScreen) 12.dp else 16.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                                )
                                Text(
                                    text = "ذخیره و اعمال تنظیمات",
                                    color = Color.White,
                                    fontSize = if (isSmallScreen) 12.sp else 13.5.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAppSelectionMenu) {
        AppSelectionMenuDialog(
            selectedPackages = selectedPackages,
            installedApps = installedApps,
            isLoading = isLoading,
            onDismiss = { showAppSelectionMenu = false }
        )
    }

    if (showPsiphonServicesDialog) {
        PsiphonServicesDialog(
            initialSelectedServices = selectedPsiphonServices,
            isUnlimitedTier = isUnlimitedTier,
            onDismiss = { showPsiphonServicesDialog = false },
            onConfirm = { newServices ->
                selectedPsiphonServices = newServices
                showPsiphonServicesDialog = false
            }
        )
    }

    val activePinMode = safePinDialogMode
    if (activePinMode != null) {
        SafeModePinDialog(
            mode = activePinMode,
            wrongAttempts = wrongSafePinAttempts,
            lockUntilMs = safePinLockUntilMs,
            onDismiss = { safePinDialogMode = null },
            onPinCreated = { newPin ->
                pendingPlainPin = newPin
                pendingFamilySafePinHash = onCreateFamilySafePinHash(newPin)
                isFamilySafeEnabled = true
                wrongSafePinAttempts = 0
                safePinLockUntilMs = 0L
                safePinDialogMode = null
                Toast.makeText(
                    context,
                    "رمز ۵ رقمی با موفقیت ثبت شد (برای اعمال نهایی ذخیره را بزنید)",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onVerifyAttempt = { enteredPin ->
                val now = System.currentTimeMillis()
                if (now < safePinLockUntilMs) {
                    val waitSec = ((safePinLockUntilMs - now) / 1000L).coerceAtLeast(1L)
                    return@SafeModePinDialog "تعداد تلاش ناموفق زیاد است؛ لطفاً $waitSec ثانیه صبر کنید"
                }
                if (verifyCurrentSafePin(enteredPin)) {
                    wrongSafePinAttempts = 0
                    safePinLockUntilMs = 0L
                    when (activePinMode) {
                        SafePinDialogMode.VERIFY_TO_DISABLE -> {
                            isFamilySafeEnabled = false
                            safePinDialogMode = null
                        }
                        SafePinDialogMode.VERIFY_OLD_TO_CHANGE -> {
                            safePinDialogMode = SafePinDialogMode.CREATE_NEW
                        }
                        SafePinDialogMode.CREATE_NEW -> {
                            safePinDialogMode = null
                        }
                    }
                    null
                } else {
                    wrongSafePinAttempts++
                    if (wrongSafePinAttempts >= 5) {
                        safePinLockUntilMs = System.currentTimeMillis() + 30_000L
                    }
                    "رمز ۵ رقمی واردشده اشتباه است ($wrongSafePinAttempts تلاش ناموفق)"
                }
            }
        )
    }
}

@Composable
private fun SafeModePinDialog(
    mode: SafePinDialogMode,
    wrongAttempts: Int,
    lockUntilMs: Long,
    onDismiss: () -> Unit,
    onPinCreated: (String) -> Unit,
    onVerifyAttempt: (String) -> String?
) {
    val colors = LuxuryTheme.colors
    var pinInput by remember(mode) { mutableStateOf("") }
    var confirmPinInput by remember(mode) { mutableStateOf("") }
    var showDigits by remember(mode) { mutableStateOf(false) }
    var errorMsg by remember(mode) { mutableStateOf<String?>(null) }

    val filterFiveDigits: (String) -> String = { raw ->
        FamilySafePinHelper.normalizeDigits(raw).filter { it in '0'..'9' }.take(5)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .luxuryCushion(shape = RoundedCornerShape(24.dp), elevation = 14.dp)
                .padding(18.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (mode == SafePinDialogMode.CREATE_NEW) Color(0xFF0EA5E9).copy(alpha = 0.16f)
                            else Color(0xFFF59E0B).copy(alpha = 0.16f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (mode == SafePinDialogMode.CREATE_NEW) Icons.Default.Shield else Icons.Default.Lock,
                        contentDescription = null,
                        tint = if (mode == SafePinDialogMode.CREATE_NEW) Color(0xFF0EA5E9) else Color(0xFFF59E0B),
                        modifier = Modifier.size(22.dp)
                    )
                }

                Text(
                    text = when (mode) {
                        SafePinDialogMode.CREATE_NEW -> "تعیین رمز ۵ رقمی حالت خانواده"
                        SafePinDialogMode.VERIFY_TO_DISABLE -> "ورود رمز برای غیرفعال‌سازی"
                        SafePinDialogMode.VERIFY_OLD_TO_CHANGE -> "تایید رمز فعلی"
                    },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Black,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center
                )

                Text(
                    text = when (mode) {
                        SafePinDialogMode.CREATE_NEW ->
                            "جهت جلوگیری از خاموش‌شدن اتفاقی فیلتر سایت‌های غیراخلاقی، یک رمز عددی ۵ رقمی وارد کرده و دوباره تکرار کنید:"
                        SafePinDialogMode.VERIFY_TO_DISABLE ->
                            "برای خاموش کردن مسدودسازی سایت‌های غیراخلاقی، رمز ۵ رقمی خود را وارد نمایید:"
                        SafePinDialogMode.VERIFY_OLD_TO_CHANGE ->
                            "ابتدا رمز ۵ رقمی فعلی را جهت تعیین رمز جدید وارد کنید:"
                    },
                    fontSize = 11.5.sp,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center,
                    lineHeight = 17.sp
                )

                OutlinedTextField(
                    value = pinInput,
                    onValueChange = {
                        pinInput = filterFiveDigits(it)
                        errorMsg = null
                    },
                    label = { Text("رمز ۵ رقمی", fontSize = 12.sp) },
                    placeholder = { Text("•••••") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = if (showDigits) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showDigits = !showDigits }) {
                            Icon(
                                imageVector = if (showDigits) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "نمایش رمز",
                                tint = colors.textSecondary
                            )
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF0EA5E9),
                        unfocusedBorderColor = colors.textSecondary.copy(alpha = 0.35f),
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary
                    )
                )

                if (mode == SafePinDialogMode.CREATE_NEW) {
                    OutlinedTextField(
                        value = confirmPinInput,
                        onValueChange = {
                            confirmPinInput = filterFiveDigits(it)
                            errorMsg = null
                        },
                        label = { Text("تکرار رمز ۵ رقمی", fontSize = 12.sp) },
                        placeholder = { Text("•••••") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = if (showDigits) VisualTransformation.None else PasswordVisualTransformation(),
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF0EA5E9),
                            unfocusedBorderColor = colors.textSecondary.copy(alpha = 0.35f),
                            focusedTextColor = colors.textPrimary,
                            unfocusedTextColor = colors.textPrimary
                        )
                    )
                }

                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg!!,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFEF4444),
                        textAlign = TextAlign.Center
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(42.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("انصراف", fontSize = 12.sp, color = colors.textSecondary, fontWeight = FontWeight.Bold)
                    }

                    Button(
                        onClick = {
                            when (mode) {
                                SafePinDialogMode.CREATE_NEW -> {
                                    val err = FamilySafePinHelper.validateNewPinPair(pinInput, confirmPinInput)
                                    if (err != null) {
                                        errorMsg = err
                                    } else {
                                        onPinCreated(FamilySafePinHelper.normalizeDigits(pinInput))
                                    }
                                }
                                SafePinDialogMode.VERIFY_TO_DISABLE,
                                SafePinDialogMode.VERIFY_OLD_TO_CHANGE -> {
                                    if (!FamilySafePinHelper.isValidFiveDigitPin(pinInput)) {
                                        errorMsg = "لطفاً کد ۵ رقمی کامل وارد کنید"
                                    } else {
                                        val err = onVerifyAttempt(pinInput)
                                        if (err != null) {
                                            errorMsg = err
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1.3f).height(42.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (mode == SafePinDialogMode.VERIFY_TO_DISABLE) Color(0xFFEF4444) else Color(0xFF0284C7),
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            text = when (mode) {
                                SafePinDialogMode.CREATE_NEW -> "تایید و فعال‌سازی"
                                SafePinDialogMode.VERIFY_TO_DISABLE -> "خاموش کردن"
                                SafePinDialogMode.VERIFY_OLD_TO_CHANGE -> "تایید رمز"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
