package com.asanvpn.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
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
import com.asanvpn.app.util.AppFilterHelper
import com.asanvpn.app.util.AppFilterItem

@Composable
fun AppSelectionMenuDialog(
    selectedPackages: MutableList<String>,
    installedApps: List<AppFilterItem>,
    isLoading: Boolean,
    onDismiss: () -> Unit
) {
    val colors = LuxuryTheme.colors
    val configuration = LocalConfiguration.current
    val isTv = rememberIsTv()
    val screenHeight = configuration.screenHeightDp.dp
    val screenWidth = configuration.screenWidthDp.dp
    val isLandscapeTv = isTv || (screenWidth > screenHeight + 80.dp)
    val isSmallScreen = !isLandscapeTv && (screenHeight < 680.dp || screenWidth <= 365.dp)

    var searchQuery by remember { mutableStateOf("") }
    // 0: All, 1: User Apps, 2: Selected Only, 3: Popular
    var selectedTab by remember { mutableIntStateOf(0) }

    val filteredApps = remember(installedApps, searchQuery, selectedTab, selectedPackages.size) {
        var list = installedApps
        // 1. Tab filter
        list = when (selectedTab) {
            1 -> list.filter { !it.isSystem }
            2 -> list.filter { selectedPackages.contains(it.packageName) }
            3 -> list.filter { it.packageName in AppFilterHelper.POPULAR_PACKAGES }
            else -> list
        }
        // 2. Search query filter
        if (searchQuery.isNotBlank()) {
            val q = searchQuery.trim().lowercase()
            list = list.filter {
                it.name.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        list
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
                .fillMaxHeight(if (isLandscapeTv) 0.92f else if (isSmallScreen) 0.96f else 0.90f)
                .luxuryCushion(
                    shape = RoundedCornerShape(if (isSmallScreen) 22.dp else 28.dp),
                    elevation = 14.dp
                )
                .padding(if (isSmallScreen) 12.dp else 18.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // ==================== 1. HEADER ====================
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
                            contentDescription = "بستن منو",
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
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Apps,
                                contentDescription = null,
                                tint = colors.jadeGreen,
                                modifier = Modifier.size(if (isSmallScreen) 18.dp else 22.dp)
                            )
                            Text(
                                text = "منوی انتخاب برنامه‌ها",
                                fontSize = if (isSmallScreen) 15.sp else 17.sp,
                                fontWeight = FontWeight.Black,
                                color = colors.textPrimary,
                                textAlign = TextAlign.Center
                            )
                        }
                        Text(
                            text = "برنامه‌های مجاز برای عبور از فیلترشکن را تیک بزنید",
                            fontSize = if (isSmallScreen) 10.sp else 11.5.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }

                    // 1-Click Popular Select Button
                    Box(
                        modifier = Modifier
                            .size(if (isSmallScreen) 32.dp else 36.dp)
                            .luxuryCushion(shape = CircleShape, elevation = 2.dp)
                            .clickable {
                                val popular = installedApps.filter { it.packageName in AppFilterHelper.POPULAR_PACKAGES }
                                for (p in popular) {
                                    if (!selectedPackages.contains(p.packageName)) {
                                        selectedPackages.add(p.packageName)
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = "انتخاب برنامه‌های محبوب",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(if (isSmallScreen) 16.dp else 18.dp)
                        )
                    }
                }

                if (!isTv) {
                    Spacer(modifier = Modifier.height(10.dp))

                    // ==================== 2. SEARCH BOX ====================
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
                                        contentDescription = "پاک کردن جستجو",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ==================== 3. FILTER CHIPS ROW ====================
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val tabs = listOf(
                        "همه (${installedApps.size})" to 0,
                        "کاربردی" to 1,
                        "محبوب‌ها" to 3,
                        "تیک‌خورده (${selectedPackages.size})" to 2
                    )
                    for ((label, idx) in tabs) {
                        val isTabSelected = selectedTab == idx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isTabSelected) colors.jadeGreen.copy(alpha = 0.18f)
                                    else if (colors.isDark) Color(0xFF1E293B).copy(alpha = 0.5f)
                                    else Color(0xFFE2E8F0).copy(alpha = 0.6f)
                                )
                                .border(
                                    1.dp,
                                    if (isTabSelected) colors.jadeGreen.copy(alpha = 0.6f) else Color.Transparent,
                                    RoundedCornerShape(10.dp)
                                )
                                .tvClickable(shape = RoundedCornerShape(10.dp), glowColor = colors.jadeGreen) { selectedTab = idx }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                fontSize = if (isSmallScreen) 9.5.sp else 10.5.sp,
                                fontWeight = if (isTabSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isTabSelected) colors.jadeGreen else colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ==================== 4. QUICK ACTIONS BAR ====================
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.jadeGreen.copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "${selectedPackages.size} برنامه مجاز انتخاب شده",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.jadeGreen
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "انتخاب همه موارد",
                            fontSize = 11.sp,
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
                            fontSize = 11.sp,
                            color = colors.textSecondary.copy(alpha = 0.4f)
                        )
                        Text(
                            text = "لغو همه",
                            fontSize = 11.sp,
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

                Spacer(modifier = Modifier.height(6.dp))

                // ==================== 5. FULL-HEIGHT SCROLLABLE APPS LIST ====================
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (isLoading) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                color = colors.jadeGreen,
                                modifier = Modifier.size(32.dp),
                                strokeWidth = 3.dp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "درحال بارگذاری لیست تمام برنامه‌ها...",
                                fontSize = 12.sp,
                                color = colors.textSecondary
                            )
                        }
                    } else if (filteredApps.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (searchQuery.isNotEmpty())
                                    "هیچ برنامه‌ای با عنوان «$searchQuery» یافت نشد"
                                else if (selectedTab == 2)
                                    "هنوز هیچ برنامه‌ای تیک نخورده است"
                                else
                                    "برنامه‌ای در این بخش یافت نشد",
                                fontSize = 12.sp,
                                color = colors.textSecondary,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                val isSelected = selectedPackages.contains(app.packageName)
                                val isPopular = app.packageName in AppFilterHelper.POPULAR_PACKAGES

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (isSelected) colors.jadeGreen.copy(alpha = 0.09f) else Color.Transparent
                                        )
                                        .tvClickable(shape = RoundedCornerShape(12.dp), glowColor = colors.jadeGreen) {
                                            if (isSelected) {
                                                selectedPackages.remove(app.packageName)
                                            } else {
                                                selectedPackages.add(app.packageName)
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    // Left: Checkbox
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
                                        modifier = Modifier.focusProperties { canFocus = false },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = colors.jadeGreen,
                                            uncheckedColor = colors.textSecondary.copy(alpha = 0.5f),
                                            checkmarkColor = Color.White
                                        )
                                    )

                                    // Center: App Name & Package
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 8.dp),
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
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = colors.textPrimary,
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

                                    // Right: App Icon
                                    if (app.iconBitmap != null) {
                                        Image(
                                            bitmap = app.iconBitmap.asImageBitmap(),
                                            contentDescription = app.name,
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (colors.isDark) Color(0xFF1E293B) else Color(0xFFE2E8F0)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Android,
                                                contentDescription = null,
                                                tint = colors.textSecondary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // ==================== 6. BOTTOM CONFIRMATION BUTTON ====================
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isSmallScreen) 44.dp else 50.dp)
                        .tvFocusHighlight(shape = RoundedCornerShape(14.dp), glowColor = colors.jadeGreen),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.jadeGreen,
                        contentColor = Color.White
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "تایید و بازگشت (${selectedPackages.size} برنامه انتخاب شد)",
                            fontSize = if (isSmallScreen) 12.5.sp else 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
