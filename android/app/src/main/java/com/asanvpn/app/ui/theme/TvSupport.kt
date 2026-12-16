package com.asanvpn.app.ui.theme

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.asanvpn.app.BuildConfig

fun isTvDevice(context: Context): Boolean {
    if (BuildConfig.IS_TV_EDITION) return true
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
    return try {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    } catch (_: Exception) {
        false
    }
}

@Composable
fun rememberIsTv(): Boolean {
    val context = LocalContext.current
    return remember(context) { isTvDevice(context) }
}

/**
 * Adds an unmistakable D-pad focus ring and subtle zoom when focused, ensuring smooth
 * TV remote navigation while keeping mobile visuals identical when unfocused.
 * Place directly before `.clickable { ... }` or use [tvClickable].
 */
fun Modifier.tvFocusHighlight(
    shape: Shape = RoundedCornerShape(16.dp),
    glowColor: Color = Color(0xFF10B981),
    focusedScale: Float = 1.04f
): Modifier = composed {
    var isFocused by remember { mutableStateOf(false) }
    this
        .scale(if (isFocused) focusedScale else 1f)
        .onFocusChanged { isFocused = it.isFocused || it.hasFocus }
        .then(
            if (isFocused) {
                Modifier
                    .border(2.5.dp, glowColor, shape)
                    .border(1.dp, Color.White.copy(alpha = 0.85f), shape)
            } else {
                Modifier
            }
        )
}

fun Modifier.tvClickable(
    shape: Shape = RoundedCornerShape(16.dp),
    glowColor: Color = Color(0xFF10B981),
    enabled: Boolean = true,
    focusedScale: Float = 1.03f,
    onClick: () -> Unit
): Modifier = this
    .tvFocusHighlight(shape = shape, glowColor = glowColor, focusedScale = focusedScale)
    .clickable(enabled = enabled, onClick = onClick)

fun mapRemoteDigitKey(event: KeyEvent): String? {
    if (event.type != KeyEventType.KeyDown) return null
    return when (event.nativeKeyEvent.keyCode) {
        AndroidKeyEvent.KEYCODE_0, AndroidKeyEvent.KEYCODE_NUMPAD_0 -> "0"
        AndroidKeyEvent.KEYCODE_1, AndroidKeyEvent.KEYCODE_NUMPAD_1 -> "1"
        AndroidKeyEvent.KEYCODE_2, AndroidKeyEvent.KEYCODE_NUMPAD_2 -> "2"
        AndroidKeyEvent.KEYCODE_3, AndroidKeyEvent.KEYCODE_NUMPAD_3 -> "3"
        AndroidKeyEvent.KEYCODE_4, AndroidKeyEvent.KEYCODE_NUMPAD_4 -> "4"
        AndroidKeyEvent.KEYCODE_5, AndroidKeyEvent.KEYCODE_NUMPAD_5 -> "5"
        AndroidKeyEvent.KEYCODE_6, AndroidKeyEvent.KEYCODE_NUMPAD_6 -> "6"
        AndroidKeyEvent.KEYCODE_7, AndroidKeyEvent.KEYCODE_NUMPAD_7 -> "7"
        AndroidKeyEvent.KEYCODE_8, AndroidKeyEvent.KEYCODE_NUMPAD_8 -> "8"
        AndroidKeyEvent.KEYCODE_9, AndroidKeyEvent.KEYCODE_NUMPAD_9 -> "9"
        else -> null
    }
}

fun isRemoteBackspaceKey(event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return event.nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DEL
}
