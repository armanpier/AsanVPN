package com.asanvpn.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.asanvpn.app.data.PreferencesManager
import com.asanvpn.app.util.AppLogger
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asanvpn.app.data.VpnRepository
import com.asanvpn.app.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

private const val PIN_LENGTH = 10

@Composable
fun PinScreen(
    isLoading: Boolean,
    errorMessage: String?,
    isSuccess: Boolean,
    lockoutUntil: Long = 0L,
    appVersion: String = "1.3.16",
    newVersionAvailable: String? = null,
    isForceUpdate: Boolean = false,
    isDarkMode: Boolean = false,
    onToggleTheme: () -> Unit = {},
    onCheckUpdate: () -> Unit = {},
    onShareClick: () -> Unit = {},
    onPinComplete: (String) -> Unit,
    onLockoutExpired: () -> Unit = {},
    onCheckLockout: (String, () -> Unit) -> Unit = { _, done -> done() }
) {
    var enteredPin by remember { mutableStateOf("") }
    var screenGlowColor by remember { mutableStateOf(Color.Transparent) }
    val context = LocalContext.current
    val prefs = remember { PreferencesManager(context) }
    var showDebugDialog by remember { mutableStateOf(false) }
    var showAdminAuthDialog by remember { mutableStateOf(false) }
    var adminPasswordInput by remember { mutableStateOf("") }
    var isAdminMode by remember { mutableStateOf(prefs.isAdmin) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val coroutineScope = rememberCoroutineScope()
    var autoSubmitJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val isTv = rememberIsTv()
    val firstKeyFocusRequester = remember { FocusRequester() }
    val clearFocusRequester = remember { FocusRequester() }
    val confirmFocusRequester = remember { FocusRequester() }
    val colors = LuxuryTheme.colors

    // Live lockout ticker
    var currentTime by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lockoutUntil) {
        var tickCounter = 0
        while (true) {
            currentTime = System.currentTimeMillis()
            if (lockoutUntil > 0L && currentTime >= lockoutUntil) {
                onLockoutExpired()
                break
            }
            if (lockoutUntil > currentTime) {
                tickCounter++
                if (tickCounter % 15 == 0) {
                    onCheckLockout(enteredPin.ifEmpty { prefs.savedPin ?: "" }) {}
                }
            }
            delay(1000)
        }
    }

    val isLockedOut = lockoutUntil > currentTime
    val remainingSeconds = if (isLockedOut) maxOf(0L, (lockoutUntil - currentTime) / 1000) else 0L

    // Animate background glow
    val animatedBgColor by animateColorAsState(
        targetValue = screenGlowColor,
        animationSpec = tween(durationMillis = 400),
        label = "screen_glow"
    )

    fun performClickHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                @Suppress("DEPRECATION")
                v?.vibrate(35)
            }
        } catch (e: Exception) {}
    }

    fun performErrorHaptic() {
        try {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 150, 80, 250), -1))
            } else {
                @Suppress("DEPRECATION")
                v?.vibrate(longArrayOf(0, 150, 80, 250), -1)
            }
        } catch (e: Exception) {}
    }

    fun performSuccessHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                @Suppress("DEPRECATION")
                v?.vibrate(80)
            }
        } catch (e: Exception) {}
    }

    // Effect on Error: clear numbers, vibrate, and red glow for 1 second
    LaunchedEffect(errorMessage) {
        if (!errorMessage.isNullOrEmpty()) {
            enteredPin = ""
            performErrorHaptic()
            screenGlowColor = colors.coralRed.copy(alpha = 0.2f)
            delay(1000)
            screenGlowColor = Color.Transparent
        }
    }

    // Effect on Success: vibrate and green glow for 1 second
    LaunchedEffect(isSuccess) {
        if (isSuccess) {
            performSuccessHaptic()
            screenGlowColor = colors.jadeGreen.copy(alpha = 0.25f)
            delay(1000)
            screenGlowColor = Color.Transparent
        }
    }

    fun onDigitPress(digit: String) {
        if (isForceUpdate) {
            onCheckUpdate()
            return
        }
        if (isLockedOut) return
        if (enteredPin.length < PIN_LENGTH && !isLoading && !isSuccess) {
            performClickHaptic()
            val newPin = enteredPin + digit
            enteredPin = newPin
            autoSubmitJob?.cancel()
            if (newPin.length == PIN_LENGTH) {
                onPinComplete(newPin)
            } else if (!isTv && newPin.length == 8) {
                autoSubmitJob = coroutineScope.launch {
                    delay(700L)
                    if (enteredPin.length == 8 && !isLoading && !isSuccess) {
                        onPinComplete(enteredPin)
                    }
                }
            }
        }
    }

    fun onBackspacePress() {
        if (isLockedOut) return
        autoSubmitJob?.cancel()
        if (enteredPin.isNotEmpty() && !isLoading && !isSuccess) {
            performClickHaptic()
            enteredPin = enteredPin.dropLast(1)
        }
    }

    fun cleanPinDigits(raw: String): String {
        val persianDigits = "۰۱۲۳۴۵۶۷۸۹"
        val arabicDigits = "٠١٢٣٤٥٦٧٨٩"
        val sb = StringBuilder()
        for (ch in raw) {
            val pIdx = persianDigits.indexOf(ch)
            if (pIdx >= 0) {
                sb.append(pIdx)
                continue
            }
            val aIdx = arabicDigits.indexOf(ch)
            if (aIdx >= 0) {
                sb.append(aIdx)
                continue
            }
            if (ch in '0'..'9') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun handlePasteFromClipboard() {
        if (isForceUpdate) {
            onCheckUpdate()
            return
        }
        if (isLockedOut) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipData = clipboard?.primaryClip
            if (clipData != null && clipData.itemCount > 0) {
                val rawText = clipData.getItemAt(0)?.text?.toString() ?: ""
                val cleaned = cleanPinDigits(rawText)
                if (cleaned.length >= PIN_LENGTH) {
                    val finalPin = cleaned.take(PIN_LENGTH)
                    enteredPin = finalPin
                    performClickHaptic()
                    Toast.makeText(context, "کد ۱۰ رقمی جای‌گذاری شد", Toast.LENGTH_SHORT).show()
                    onPinComplete(finalPin)
                } else if (cleaned.length == 8) {
                    val finalPin = cleaned
                    enteredPin = finalPin
                    performClickHaptic()
                    Toast.makeText(context, "کد ۸ رقمی جای‌گذاری شد", Toast.LENGTH_SHORT).show()
                    onPinComplete(finalPin)
                } else if (cleaned.isNotEmpty()) {
                    enteredPin = cleaned.take(PIN_LENGTH)
                    performClickHaptic()
                    Toast.makeText(context, "${cleaned.length} رقم جای‌گذاری شد", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "کد عددی در کلیپ‌بورد یافت نشد", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "کلیپ‌بورد خالی است", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "خطا در خواندن کلیپ‌بورد", Toast.LENGTH_SHORT).show()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundBrush)
            .onPreviewKeyEvent { keyEvent ->
                if (showDebugDialog || showAdminAuthDialog) return@onPreviewKeyEvent false
                val digit = mapRemoteDigitKey(keyEvent)
                if (digit != null) {
                    onDigitPress(digit)
                    return@onPreviewKeyEvent true
                }
                if (isRemoteBackspaceKey(keyEvent)) {
                    onBackspacePress()
                    return@onPreviewKeyEvent true
                }
                false
            }
    ) {
        val isLandscapeTv = isTv || (maxWidth > maxHeight + 80.dp)
        val isCompactPhone = !isLandscapeTv && (maxHeight < 710.dp || maxWidth <= 365.dp)
        val isTinyPhone = !isLandscapeTv && (maxHeight < 610.dp)
        LaunchedEffect(isTv, isLandscapeTv) {
            if (isTv) {
                delay(150L)
                try {
                    clearFocusRequester.requestFocus()
                } catch (_: Exception) {}
            } else if (isLandscapeTv) {
                delay(150L)
                try {
                    firstKeyFocusRequester.requestFocus()
                } catch (_: Exception) {}
            }
        }

        // Dynamic Glow Layer
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(animatedBgColor)
        )

        val scrollState = rememberScrollState()

        @Composable
        fun HeaderBar(compact: Boolean = false) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (compact) 0.dp else 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                            .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.skyBlue) { showDebugDialog = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "اطلاعات",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                            .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.skyBlue) { onShareClick() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.QrCode2,
                            contentDescription = "اشتراک‌گذاری برنامه",
                            tint = colors.skyBlue,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                Text(
                    text = if (isTv) "آسان وی‌پی‌ان TV" else "آسان وی‌پی‌ان",
                    fontSize = if (compact) 18.sp else 16.sp,
                    fontWeight = FontWeight.Black,
                    color = colors.textPrimary
                )

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                        .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.amberWarning) { onToggleTheme() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (colors.isDark) Icons.Default.LightMode else Icons.Default.DarkMode,
                        contentDescription = "تغییر تم",
                        tint = if (colors.isDark) Color(0xFFFBBF24) else Color(0xFF6366F1),
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }

        @Composable
        fun UpdateBadge() {
            if (newVersionAvailable != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .luxuryCushion(shape = RoundedCornerShape(18.dp), elevation = 4.dp)
                        .tvClickable(shape = RoundedCornerShape(18.dp), glowColor = colors.jadeGreen) { onCheckUpdate() }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(if (isForceUpdate) colors.coralRed.copy(alpha = 0.2f) else colors.skyBlue.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isForceUpdate) Icons.Default.Warning else Icons.Default.SystemUpdate,
                                    contentDescription = null,
                                    tint = if (isForceUpdate) colors.coralRed else colors.skyBlue,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = if (isForceUpdate) "به‌روزرسانی اجباری موجود است" else "به‌روزرسانی جدید موجود است",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isForceUpdate) colors.coralRed else colors.textPrimary
                                )
                                Text(
                                    text = "نسخه $newVersionAvailable (فوق‌العاده سریع و سبک)",
                                    fontSize = 11.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isForceUpdate) colors.coralRed else colors.jadeGreen)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "به‌روزرسانی",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }

        @Composable
        fun PinInputPanel(compact: Boolean = false) {
            val useCompact = compact || isCompactPhone
            val boxW = if (isTinyPhone) 38.dp else if (useCompact) 42.dp else 46.dp
            val boxH = if (isTinyPhone) 40.dp else if (useCompact) 44.dp else 48.dp
            val boxGap = if (isTinyPhone) 6.dp else if (useCompact) 7.dp else 8.dp
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = if (isTinyPhone) 2.dp else if (useCompact) 6.dp else 12.dp)
            ) {
                Text(
                    text = "کد اشتراک خود را وارد کنید",
                    fontSize = if (isTinyPhone) 17.sp else if (useCompact) 18.5.sp else 21.sp,
                    fontWeight = FontWeight.Black,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(if (useCompact) 2.dp else 4.dp))
                Text(
                    text = if (isTv) "با کلیدهای عددی کنترل یا جای‌گذاری، کد اشتراک را وارد نمایید" else "کد اشتراک اختصاصی خود را وارد یا جای‌گذاری نمایید",
                    fontSize = if (useCompact) 11.5.sp else 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center,
                    maxLines = 1
                )

                Spacer(modifier = Modifier.height(if (isTinyPhone) 8.dp else if (useCompact) 10.dp else 14.dp))

                if (!isTv && !isLandscapeTv) {
                    // Hidden BasicTextField for soft keyboard input (Mobile only — TV uses hardware remote digits)
                    BasicTextField(
                        value = enteredPin,
                        onValueChange = { newRaw ->
                            if (!isLockedOut && !isLoading && !isSuccess) {
                                val cleaned = cleanPinDigits(newRaw).take(PIN_LENGTH)
                                if (cleaned != enteredPin) {
                                    performClickHaptic()
                                    enteredPin = cleaned
                                    if (cleaned.length == PIN_LENGTH) {
                                        onPinComplete(cleaned)
                                    } else if (cleaned.length == 8) {
                                        onPinComplete(cleaned)
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .size(1.dp)
                            .focusRequester(focusRequester),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (enteredPin.length == PIN_LENGTH || enteredPin.length == 8) {
                                    onPinComplete(enteredPin)
                                }
                            }
                        )
                    )
                }

                // 10 Visible Pin Indicator Boxes (Two rows of 5 luxury wells)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(boxGap),
                        modifier = if (isTv) Modifier.padding(6.dp) else Modifier
                    ) {
                        for (rowIdx in 0..1) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(boxGap),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val startIdx = rowIdx * 5
                                for (i in startIdx until startIdx + 5) {
                                    val hasDigit = i < enteredPin.length
                                    val isCurrent = i == enteredPin.length && !isLockedOut
                                    val digitChar = if (hasDigit) enteredPin[i].toString() else null

                                    Box(
                                        modifier = Modifier
                                            .size(width = boxW, height = boxH)
                                            .then(
                                                if (hasDigit) {
                                                    Modifier.luxuryCushion(shape = RoundedCornerShape(if (useCompact) 12.dp else 14.dp), elevation = 3.dp)
                                                } else {
                                                    Modifier.luxuryWell(shape = RoundedCornerShape(if (useCompact) 12.dp else 14.dp))
                                                }
                                            )
                                            .then(
                                                if (isCurrent || isSuccess) {
                                                    Modifier.border(2.dp, colors.jadeGreen, RoundedCornerShape(if (useCompact) 12.dp else 14.dp))
                                                } else Modifier
                                            )
                                            .then(
                                                if (!isTv && !isLandscapeTv) {
                                                    Modifier.clickable {
                                                        focusRequester.requestFocus()
                                                        keyboardController?.show()
                                                    }
                                                } else Modifier
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (digitChar != null) {
                                            Text(
                                                text = digitChar,
                                                fontSize = if (useCompact) 19.sp else 22.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = colors.textPrimary,
                                                textAlign = TextAlign.Center
                                            )
                                        } else if (isCurrent) {
                                            Box(
                                                modifier = Modifier
                                                    .width(2.5.dp)
                                                    .height(18.dp)
                                                    .background(colors.jadeGreen, RoundedCornerShape(1.dp))
                                            )
                                        } else {
                                            Text(
                                                text = "·",
                                                fontSize = 20.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.textMuted,
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Fixed-height slot for Live Preview / Loading / Error so layout NEVER jumps while typing
                Spacer(modifier = Modifier.height(if (useCompact) 6.dp else 8.dp))
                if (isLockedOut) {
                    val mm = remainingSeconds / 60
                    val ss = remainingSeconds % 60
                    val timerStr = String.format("%02d:%02d", mm, ss)

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                            .border(1.dp, colors.coralRed.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                            .padding(vertical = 10.dp, horizontal = 14.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.LockClock,
                                    contentDescription = "قفل موقت",
                                    tint = colors.coralRed,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "ورود ۳ بار ناموفق بود - حساب موقتاً مسدود شد",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.coralRed
                                )
                            }
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = "امکان تلاش مجدد تا: $timerStr",
                                fontSize = 15.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            var isCheckingUnlock by remember { mutableStateOf(false) }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.jadeGreen.copy(alpha = 0.15f))
                                    .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = colors.jadeGreen, enabled = !isCheckingUnlock) {
                                        isCheckingUnlock = true
                                        onCheckLockout(enteredPin.ifEmpty { prefs.savedPin ?: "" }) {
                                            isCheckingUnlock = false
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = if (isCheckingUnlock) "در حال استعلام..." else "🔓 استعلام رفع مسدودی از سرور",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.jadeGreen
                                )
                            }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(if (useCompact) 36.dp else 40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when {
                            isLoading -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(
                                        color = colors.jadeGreen,
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.5.dp
                                    )
                                    Text(
                                        text = "در حال بررسی کد اشتراک...",
                                        fontSize = 12.sp,
                                        color = colors.textSecondary
                                    )
                                }
                            }
                            !errorMessage.isNullOrEmpty() -> {
                                Text(
                                    text = errorMessage,
                                    fontSize = if (useCompact) 11.5.sp else 12.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.coralRed,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                )
                            }
                            enteredPin.isNotEmpty() -> {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(colors.jadeGreen.copy(alpha = 0.08f))
                                            .border(0.8.dp, colors.jadeGreen.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                                            .padding(horizontal = 14.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            text = "کد وارد شده:",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = colors.textSecondary,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            val formattedPin = when {
                                                enteredPin.length == 8 -> enteredPin.take(4) + " " + enteredPin.drop(4)
                                                enteredPin.length > 5 -> enteredPin.take(5) + " " + enteredPin.drop(5)
                                                else -> enteredPin
                                            }
                                            Text(
                                                text = formattedPin,
                                                fontSize = if (useCompact) 15.sp else 16.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = colors.jadeGreen,
                                                letterSpacing = 1.8.sp,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                            else -> {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                                    Text(
                                        text = "${enteredPin.length} از $PIN_LENGTH رقم (یا کد ۸ رقمی قدیمی)",
                                        fontSize = 11.sp,
                                        color = colors.textMuted,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(if (useCompact) 6.dp else 8.dp))

                if (!isTv) {
                    // Paste from Clipboard Button (shown inline on Mobile; TV uses remote action row)
                    Box(
                        modifier = Modifier
                            .luxuryCushion(shape = RoundedCornerShape(14.dp), elevation = 3.dp)
                            .tvClickable(shape = RoundedCornerShape(14.dp), glowColor = colors.skyBlue, enabled = !isLockedOut) {
                                handlePasteFromClipboard()
                            }
                            .padding(horizontal = 14.dp, vertical = if (useCompact) 6.dp else 7.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentPaste,
                                contentDescription = "جای‌گذاری کد",
                                tint = colors.skyBlue,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "جای‌گذاری کد (Paste)",
                                fontSize = if (useCompact) 11.5.sp else 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.skyBlue
                            )
                        }
                    }
                }
            }
        }

        @Composable
        fun KeypadAndFooter(compact: Boolean = false) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (compact) 0.dp else 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)
            ) {
                if (isTv) {
                    // Android TV Remote Controls (hardware remote numeric keys only — zero virtual keyboard)
                    val canSubmit = (enteredPin.length == PIN_LENGTH || enteredPin.length == 8) && !isLoading && !isSuccess && !isLockedOut
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusProperties { down = confirmFocusRequester },
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp)
                                    .focusRequester(clearFocusRequester)
                                    .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                                    .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.coralRed, enabled = !isLockedOut) {
                                        onBackspacePress()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.Backspace,
                                        contentDescription = "پاک کردن",
                                        tint = if (enteredPin.isNotEmpty()) colors.coralRed else colors.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text("پاک کردن", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(50.dp)
                                    .luxuryCushion(shape = RoundedCornerShape(16.dp), elevation = 4.dp)
                                    .tvClickable(shape = RoundedCornerShape(16.dp), glowColor = colors.skyBlue, enabled = !isLockedOut) {
                                        handlePasteFromClipboard()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentPaste,
                                        contentDescription = "جای‌گذاری",
                                        tint = colors.skyBlue,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text("جای‌گذاری", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp)
                                .focusRequester(confirmFocusRequester)
                                .then(
                                    if (canSubmit) {
                                        Modifier
                                            .shadow(6.dp, RoundedCornerShape(18.dp), ambientColor = colors.jadeGreen.copy(alpha = 0.45f))
                                            .background(colors.jadeGreen, RoundedCornerShape(18.dp))
                                    } else {
                                        Modifier.luxuryCushion(shape = RoundedCornerShape(18.dp), elevation = 4.dp)
                                    }
                                )
                                .tvClickable(shape = RoundedCornerShape(18.dp), glowColor = colors.jadeGreen, enabled = !isLoading && !isSuccess && !isLockedOut) {
                                    performClickHaptic()
                                    if (canSubmit) {
                                        onPinComplete(enteredPin)
                                    } else {
                                        Toast.makeText(context, "کد اشتراک باید ۸ یا ۱۰ رقم باشد", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = "تایید و ورود",
                                    tint = if (canSubmit) Color.White else colors.jadeGreen,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "تایید و ورود",
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (canSubmit) Color.White else colors.textPrimary
                                )
                            }
                        }
                    }
                } else {
                    val rows = listOf(
                        listOf("1", "2", "3"),
                        listOf("4", "5", "6"),
                        listOf("7", "8", "9"),
                        listOf("back", "0", "submit")
                    )

                    val keyGap = if (isTinyPhone) 6.dp else if (compact || isCompactPhone) 7.dp else 9.dp
                    val keyHeight = if (isTinyPhone) 44.dp else if (compact || isCompactPhone) 48.dp else 54.dp
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(keyGap)
                        ) {
                            for (row in rows) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(keyGap)
                                ) {
                                    for (item in row) {
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(keyHeight),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            val buttonAlpha = if (isLockedOut) 0.35f else 1f
                                            when (item) {
                                                "back" -> {
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .luxuryCushion(shape = RoundedCornerShape(18.dp), elevation = 4.dp)
                                                            .tvClickable(shape = RoundedCornerShape(18.dp), glowColor = colors.coralRed, enabled = !isLockedOut) {
                                                                onBackspacePress()
                                                            },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.AutoMirrored.Filled.Backspace,
                                                            contentDescription = "پاک کردن",
                                                            tint = colors.textSecondary.copy(alpha = buttonAlpha),
                                                            modifier = Modifier.size(22.dp)
                                                        )
                                                    }
                                                }
                                                "submit" -> {
                                                    val canSubmit = (enteredPin.length == PIN_LENGTH || enteredPin.length == 8) && !isLoading && !isSuccess && !isLockedOut
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .then(
                                                                if (canSubmit) {
                                                                    Modifier
                                                                        .shadow(6.dp, RoundedCornerShape(18.dp), ambientColor = colors.jadeGreen.copy(alpha = 0.45f))
                                                                        .background(colors.jadeGreen, RoundedCornerShape(18.dp))
                                                                } else {
                                                                    Modifier.luxuryCushion(shape = RoundedCornerShape(18.dp), elevation = 3.dp)
                                                                }
                                                            )
                                                            .tvClickable(shape = RoundedCornerShape(18.dp), glowColor = colors.jadeGreen, enabled = canSubmit) {
                                                                performClickHaptic()
                                                                onPinComplete(enteredPin)
                                                            },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.Center
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.Check,
                                                                contentDescription = "تایید",
                                                                tint = if (canSubmit) Color.White else colors.textMuted.copy(alpha = 0.4f),
                                                                modifier = Modifier.size(22.dp)
                                                            )
                                                            if (canSubmit) {
                                                                Spacer(modifier = Modifier.width(4.dp))
                                                                Text(
                                                                    text = "تایید",
                                                                    fontSize = 14.sp,
                                                                    fontWeight = FontWeight.Bold,
                                                                    color = Color.White
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                                else -> {
                                                    val digitMod = if (item == "1") {
                                                        Modifier
                                                            .fillMaxSize()
                                                            .focusRequester(firstKeyFocusRequester)
                                                    } else {
                                                        Modifier.fillMaxSize()
                                                    }
                                                    Box(
                                                        modifier = digitMod
                                                            .luxuryCushion(shape = RoundedCornerShape(18.dp), elevation = 5.dp)
                                                            .tvClickable(shape = RoundedCornerShape(18.dp), glowColor = colors.jadeGreen, enabled = !isLockedOut) {
                                                                onDigitPress(item)
                                                            },
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Text(
                                                            text = item,
                                                            fontSize = if (isTinyPhone) 21.sp else if (isCompactPhone) 23.sp else 26.sp,
                                                            fontWeight = FontWeight.ExtraBold,
                                                            color = colors.textPrimary.copy(alpha = buttonAlpha)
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

                // Telegram Bot Buy / Renew Button (hidden on Android TV)
                if (!isTv) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.94f)
                            .height(if (isTinyPhone) 38.dp else if (isCompactPhone) 42.dp else 46.dp)
                            .shadow(4.dp, RoundedCornerShape(18.dp), ambientColor = colors.coralRed.copy(alpha = 0.2f))
                            .background(colors.coralCtaBrush, RoundedCornerShape(18.dp))
                            .border(1.dp, colors.coralCtaBorder, RoundedCornerShape(18.dp))
                            .tvClickable(shape = RoundedCornerShape(20.dp), glowColor = colors.coralRed) {
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/asan_vpn_p_bot"))
                                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    context.startActivity(intent)
                                } catch (e: Exception) {
                                    Toast.makeText(context, "ربات تلگرام: t.me/asan_vpn_p_bot", Toast.LENGTH_LONG).show()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ShoppingCart,
                                contentDescription = "خرید اشتراک",
                                tint = colors.coralCtaText,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "خرید یا تمدید اشتراک در تلگرام",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = colors.coralCtaText
                            )
                        }
                    }
                }

                // Version and Diagnostic Link
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) { onCheckUpdate() }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (newVersionAvailable != null) {
                                if (isForceUpdate) "به‌روزرسانی اجباری: $newVersionAvailable" else "نسخه جدید: $newVersionAvailable"
                            } else "نسخه $appVersion",
                            fontSize = 11.sp,
                            fontWeight = if (newVersionAvailable != null) FontWeight.Bold else FontWeight.Normal,
                            color = if (newVersionAvailable != null) (if (isForceUpdate) colors.coralRed else colors.skyBlue) else colors.textMuted
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.skyBlue) { showDebugDialog = true }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = "دیباگ",
                            tint = colors.textMuted,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "گزارش وضعیت",
                            fontSize = 11.sp,
                            color = colors.textSecondary
                        )
                    }
                }
            }
        }

        if (isLandscapeTv) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 36.dp, vertical = 22.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1.05f)
                        .fillMaxHeight()
                        .verticalScroll(scrollState),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    HeaderBar(compact = true)
                    UpdateBadge()
                    PinInputPanel(compact = true)
                    Spacer(modifier = Modifier.height(6.dp))
                }

                Box(
                    modifier = Modifier
                        .weight(0.95f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        KeypadAndFooter(compact = true)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .padding(horizontal = if (isCompactPhone) 16.dp else 20.dp, vertical = if (isTinyPhone) 6.dp else if (isCompactPhone) 10.dp else 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
                HeaderBar(compact = isCompactPhone)
                UpdateBadge()
                Spacer(modifier = Modifier.weight(1f))
                PinInputPanel(compact = isCompactPhone)
                Spacer(modifier = Modifier.weight(1f))
                KeypadAndFooter(compact = isCompactPhone)
            }
        }

        // Diagnostics Report Dialog
        if (showDebugDialog) {
            val logVersion by AppLogger.logVersion.collectAsState()
            val currentLogText = remember(logVersion, isAdminMode) {
                if (isAdminMode) AppLogger.getAdminLog() else AppLogger.getUserLog()
            }
            val logScrollState = rememberScrollState()
            LaunchedEffect(currentLogText, logScrollState.maxValue) {
                logScrollState.scrollTo(logScrollState.maxValue)
            }

            AlertDialog(
                onDismissRequest = { showDebugDialog = false },
                title = {
                    Text(
                        text = if (isAdminMode) "گزارش فنی و دیباگ (مدیر)" else "گزارش وضعیت اتصال",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary
                    )
                },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 280.dp)
                                .luxuryWell(shape = RoundedCornerShape(14.dp))
                                .padding(12.dp)
                                .verticalScroll(logScrollState)
                        ) {
                            Text(
                                text = currentLogText,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.textSecondary,
                                lineHeight = 16.sp
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("AsanVPN Debug Log", currentLogText)
                            clipboard.setPrimaryClip(clip)
                            Toast.makeText(context, "گزارش در کلیپ‌بورد کپی شد", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.jadeGreen)
                    ) {
                        Text("کپی لاگ", fontSize = 12.sp)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDebugDialog = false }) {
                        Text("بستن", color = colors.textSecondary)
                    }
                }
            )
        }
    }
}
