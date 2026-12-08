package com.cyport.android

import android.content.Context
import android.os.Environment
import java.io.File

object BundledLsfg {
    private const val MIN_DLL_BYTES = 65536L

    fun ensure(ctx: Context) {
        val target = File(ctx.filesDir, "cp2077_data/lsfg/Lossless.dll")
        if (target.isFile && target.length() > MIN_DLL_BYTES) return
        val temp = File(target.parentFile, "Lossless.dll.tmp")
        try {
            check(target.parentFile.mkdirs() || target.parentFile.isDirectory)
            val fromAsset = runCatching {
                ctx.assets.open("builtin/Lossless.dll").use { input ->
                    temp.outputStream().use { input.copyTo(it) }
                }
                true
            }.getOrDefault(false)
            if (!fromAsset) {
                val extCandidates = listOf(
                    File("/sdcard/cyport-android/Lossless.dll"),
                    File(Environment.getExternalStorageDirectory(), "cyport-android/Lossless.dll"),
                )
                val ext = extCandidates.firstOrNull { it.isFile && it.length() > MIN_DLL_BYTES && it.canRead() }
                    ?: return
                ext.inputStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
            }
            if (!temp.renameTo(target)) {
                target.delete()
                check(temp.renameTo(target))
            }
        } catch (e: Exception) {
            android.util.Log.w("CyPort", "Optional bundled LSFG setup skipped", e)
        } finally {
            temp.delete()
        }
    }
}
