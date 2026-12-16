package com.asanvpn.app.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

object AppShareHelper {

    const val DEFAULT_PUBLIC_SHARE_URL =
        "https://drive.google.com/file/d/1Uwd1jj3AtZSX7Fdz95xYzAFaq7L6cYeP/view?usp=drivesdk"

    fun resolvePublicShareUrl(vararg candidates: String?): String {
        for (raw in candidates) {
            val cleaned = raw?.trim().orEmpty()
            if (cleaned.isNotEmpty()) {
                val lower = cleaned.lowercase()
                val exposesInternal = lower.contains("armanpier") ||
                    lower.contains("asanvpn-dashboard") ||
                    lower.contains("arvanedge")
                if (!exposesInternal && (cleaned.startsWith("https://") || cleaned.startsWith("http://"))) {
                    return cleaned
                }
            }
        }
        return DEFAULT_PUBLIC_SHARE_URL
    }

    fun copyToClipboard(context: Context, text: String, label: String = "لینک دانلود آسان وی‌پی‌ان") {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            clipboard?.setPrimaryClip(clip)
            Toast.makeText(context, "لینک دانلود مستقیم در کلیپ‌بورد کپی شد", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "خطا در کپی لینک", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareTextLink(context: Context, url: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "دانلود آسان وی‌پی‌ان")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "دانلود مستقیم آسان وی‌پی‌ان (نسخه اختصاصی بدون فیلتر و پرسرعت):\n$url"
                )
            }
            val chooser = Intent.createChooser(intent, "اشتراک‌گذاری آسان وی‌پی‌ان")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (_: Exception) {}
    }

    /**
     * Copies current running APK to cache and shares via Android system share sheet
     * (allows Quick Share / Nearby Share / Bluetooth / Telegram offline transmission).
     */
    fun shareApkFile(context: Context) {
        try {
            val appInfo = context.applicationInfo
            val sourceApk = File(appInfo.sourceDir)
            if (!sourceApk.exists()) {
                Toast.makeText(context, "فایل نصبی یافت نشد", Toast.LENGTH_SHORT).show()
                return
            }

            val cacheDir = File(context.cacheDir, "shared_apk")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val targetApk = File(cacheDir, "AsanVPN-Universal.apk")

            if (!targetApk.exists() || targetApk.length() != sourceApk.length()) {
                sourceApk.copyTo(targetApk, overwrite = true)
            }
            targetApk.setReadable(true, false)

            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetApk
            )

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "فایل نصبی آسان وی‌پی‌ان")
                putExtra(
                    Intent.EXTRA_TEXT,
                    "فایل نصبی نسخه Universal آسان وی‌پی‌ان (قابل نصب روی تمام گوشی‌ها)"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            val chooser = Intent.createChooser(intent, "ارسال فایل نصبی برنامه")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "امکان ارسال مستقیم فایل وجود ندارد. لینک اشتراک‌گذاری شد.", Toast.LENGTH_SHORT).show()
            shareTextLink(context, DEFAULT_PUBLIC_SHARE_URL)
        }
    }
}
