package com.asanvpn.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.asanvpn.app.service.v2ray.PsiphonService
import com.asanvpn.app.ui.theme.LuxuryTheme
import com.asanvpn.app.ui.theme.luxuryCushion
import com.asanvpn.app.ui.theme.rememberIsTv
import com.asanvpn.app.ui.theme.tvClickable
import com.asanvpn.app.ui.theme.tvFocusHighlight

@Composable
fun PsiphonServicesDialog(
    initialSelectedServices: Set<PsiphonService>,
    isUnlimitedTier: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (Set<PsiphonService>) -> Unit
) {
    val colors = LuxuryTheme.colors
    val configuration = LocalConfiguration.current
    val isTv = rememberIsTv()
    val isLandscapeTv = isTv || (configuration.screenWidthDp > configuration.screenHeightDp + 80)
    val closeFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isLandscapeTv) {
        if (isLandscapeTv) {
            kotlinx.coroutines.delay(120L)
            try { closeFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    var selectedServices by remember(initialSelectedServices, isUnlimitedTier) {
        val base = if (isUnlimitedTier) initialSelectedServices - PsiphonService.GEMINI else initialSelectedServices
        mutableStateOf(base.toMutableSet() as Set<PsiphonService>)
    }

    val toggleService: (PsiphonService) -> Unit = { svc ->
        selectedServices = if (svc in selectedServices) {
            selectedServices - svc
        } else {
            selectedServices + svc
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(if (isLandscapeTv) 0.72f else 0.92f)
                .widthIn(max = if (isLandscapeTv) 680.dp else 440.dp)
                .luxuryCushion(shape = RoundedCornerShape(24.dp), elevation = 12.dp)
                .border(1.dp, Color(0xFFEA580C).copy(alpha = 0.4f), RoundedCornerShape(24.dp))
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(34.dp)
                            .focusRequester(closeFocusRequester)
                            .tvFocusHighlight(shape = RoundedCornerShape(10.dp), glowColor = Color(0xFFEA580C))
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "بستن",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                        horizontalAlignment = Alignment.End
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "سرویس‌های عبوری از سایفون",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                                textAlign = TextAlign.Right,
                                style = TextStyle(textDirection = TextDirection.Rtl)
                            )
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = Color(0xFFEA580C),
                                modifier = Modifier.size(17.dp)
                            )
                        }
                        Text(
                            text = "فقط سرویس‌های تیک‌خورده از IP سایفون عبور می‌کنند (بقیه از سرور اصلی با سرعت کامل)",
                            fontSize = 10.5.sp,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Right,
                            style = TextStyle(textDirection = TextDirection.Rtl)
                        )
                    }
                }

                // Service toggles
                val allServices = if (isUnlimitedTier) {
                    PsiphonService.entries.filter { it != PsiphonService.GEMINI }
                } else {
                    PsiphonService.entries
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (isLandscapeTv) 290.dp else 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isLandscapeTv) {
                        allServices.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pair.forEach { svc ->
                                    Box(modifier = Modifier.weight(1f)) {
                                        PsiphonServiceRowCard(
                                            service = svc,
                                            checked = svc in selectedServices,
                                            onToggle = { toggleService(svc) }
                                        )
                                    }
                                }
                                if (pair.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    } else {
                        allServices.forEach { svc ->
                            PsiphonServiceRowCard(
                                service = svc,
                                checked = svc in selectedServices,
                                onToggle = { toggleService(svc) }
                            )
                        }
                    }
                }

                // Footer buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .tvFocusHighlight(shape = RoundedCornerShape(12.dp), glowColor = colors.textSecondary),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("انصراف", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = colors.textSecondary)
                    }

                    Button(
                        onClick = { onConfirm(selectedServices) },
                        modifier = Modifier
                            .weight(1.4f)
                            .height(42.dp)
                            .tvFocusHighlight(shape = RoundedCornerShape(12.dp), glowColor = Color(0xFFEA580C)),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                        contentPadding = PaddingValues()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(listOf(Color(0xFFEA580C), Color(0xFFF97316))),
                                    shape = RoundedCornerShape(12.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (selectedServices.isEmpty()) "اعمال (بدون سرویس)" else "ذخیره و اعمال (${selectedServices.size})",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PsiphonServiceRowCard(
    service: PsiphonService,
    checked: Boolean,
    onToggle: () -> Unit
) {
    val colors = LuxuryTheme.colors
    val accent = Color(0xFFEA580C)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (checked) accent.copy(alpha = 0.12f)
                else if (colors.isDark) Color(0xFF0F172A).copy(alpha = 0.65f) else Color(0xFFF1F5F9)
            )
            .border(
                1.dp,
                if (checked) accent.copy(alpha = 0.55f) else colors.textSecondary.copy(alpha = 0.18f),
                RoundedCornerShape(14.dp)
            )
            .tvClickable(shape = RoundedCornerShape(14.dp), glowColor = accent) { onToggle() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.focusProperties { canFocus = false },
            colors = CheckboxDefaults.colors(
                checkedColor = accent,
                uncheckedColor = colors.textSecondary,
                checkmarkColor = Color.White
            )
        )

        Column(
            modifier = Modifier.weight(1f).padding(start = 6.dp),
            horizontalAlignment = Alignment.End
        ) {
            Text(
                text = service.titleFa,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Right,
                style = TextStyle(textDirection = TextDirection.Rtl)
            )
            Text(
                text = service.subtitleFa,
                fontSize = 10.sp,
                color = if (checked) accent else colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Right,
                style = TextStyle(textDirection = TextDirection.Rtl)
            )
        }
    }
}
