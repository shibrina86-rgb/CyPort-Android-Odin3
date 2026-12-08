package com.cyport.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for both the Odin 3 edition fork and upstream K1rAQu/CyPort-Android.
 * Installing an update is always user-initiated via a confirmation dialog (or skipped).
 */
object UpdateChecker {
    const val DEFAULT_ODIN3_REPO = "shibrina86-rgb/CyPort-Android-Odin3"
    const val UPSTREAM_REPO = "K1rAQu/CyPort-Android"

    private const val KEY_AUTO_CHECK = "upd_auto_check"
    private const val KEY_SKIPPED_TAG = "upd_skipped_tag"
    private const val KEY_REPO = "upd_repo"

    data class ReleaseInfo(
        val tagName: String,
        val versionCode: Int,
        val notes: String,
        val apkName: String?,
        val apkUrl: String?,
        val apkSizeBytes: Long,
        val htmlUrl: String,
    )

    data class CheckResult(
        val repo: String,
        val currentVersionCode: Int,
        val odinRelease: ReleaseInfo?,
        val upstreamTag: String?,
        val error: String?,
    ) {
        val hasNewerOdin: Boolean
            get() = odinRelease != null && odinRelease.versionCode > currentVersionCode
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(LogStorage.PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoCheckEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_CHECK, enabled).apply()
    }

    fun getRepo(ctx: Context): String =
        prefs(ctx).getString(KEY_REPO, DEFAULT_ODIN3_REPO)?.takeIf { it.contains('/') } ?: DEFAULT_ODIN3_REPO

    fun getSkippedTag(ctx: Context): String = prefs(ctx).getString(KEY_SKIPPED_TAG, "") ?: ""

    fun setSkippedTag(ctx: Context, tag: String) {
        prefs(ctx).edit().putString(KEY_SKIPPED_TAG, tag).apply()
    }

    fun releasesPageUrl(ctx: Context): String = "https://github.com/${getRepo(ctx)}/releases"

    fun currentVersionCode(ctx: Context): Int = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    }.getOrDefault(0)

    internal fun parseVersionCode(text: String?): Int {
        if (text.isNullOrBlank()) return 0
        Regex("""\d+\.\d+\.(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("""(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    private fun fetchLatestRelease(repo: String): Pair<ReleaseInfo?, String?> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.github.com/repos/$repo/releases/latest")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CyPort-Odin3")
            }
            val code = conn.responseCode
            if (code == 404) {
                return null to null
            }
            if (code !in 200..299) {
                return null to "HTTP $code"
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            val tag = j.optString("tag_name", "")
            val name = j.optString("name", tag)
            val verCode = maxOf(parseVersionCode(tag), parseVersionCode(name))
            val notes = j.optString("body", "")
            val htmlUrl = j.optString("html_url", "https://github.com/$repo/releases")
            val assets = j.optJSONArray("assets")
            var chosenName: String? = null
            var chosenUrl: String? = null
            var chosenSize = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val an = a.optString("name", "")
                    if (!an.endsWith(".apk", ignoreCase = true)) continue
                    val prefer = an.contains("odin3", ignoreCase = true)
                    if (chosenUrl == null || prefer) {
                        chosenName = an
                        chosenUrl = a.optString("browser_download_url", "")
                        chosenSize = a.optLong("size", 0L)
                        if (prefer) break
                    }
                }
            }
            ReleaseInfo(tag, verCode, notes, chosenName, chosenUrl, chosenSize, htmlUrl) to null
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun checkAsync(ctx: Context, callback: (CheckResult) -> Unit) {
        val appCtx = ctx.applicationContext
        val repo = getRepo(appCtx)
        val cur = currentVersionCode(appCtx)
        Thread {
            val (odinRel, odinErr) = fetchLatestRelease(repo)
            val (upRel, _) = fetchLatestRelease(UPSTREAM_REPO)
            callback(CheckResult(repo, cur, odinRel, upRel?.tagName, odinErr))
        }.start()
    }

    fun formatStatusText(ctx: Context, result: CheckResult?): String {
        val cur = currentVersionCode(ctx)
        if (result == null) {
            return tr(
                "현재 버전 v0.1.$cur · 자동 확인 ${if (isAutoCheckEnabled(ctx)) "켜짐" else "꺼짐"}",
                "Текущая v0.1.$cur · автопроверка ${if (isAutoCheckEnabled(ctx)) "вкл" else "выкл"}",
            )
        }
        val odinTxt = when {
            result.error != null -> tr("확인 실패 (${result.error})", "ошибка (${result.error})")
            result.odinRelease == null -> tr("릴리스 없음", "релизов нет")
            result.hasNewerOdin -> tr("새 버전 있음: ${result.odinRelease.tagName}", "доступно: ${result.odinRelease.tagName}")
            else -> tr("최신 (${result.odinRelease.tagName})", "актуально (${result.odinRelease.tagName})")
        }
        val upTxt = result.upstreamTag ?: "-"
        return tr(
            "현재: v0.1.$cur · Odin3 GitHub: $odinTxt\n원본 업스트림($UPSTREAM_REPO): $upTxt",
            "Текущая: v0.1.$cur · Odin3 GitHub: $odinTxt\nАпстрим ($UPSTREAM_REPO): $upTxt",
        )
    }

    fun showUpdateDialog(activity: Activity, result: CheckResult) {
        val rel = result.odinRelease ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val sizeText = if (rel.apkSizeBytes > 0) "${rel.apkSizeBytes / (1024 * 1024)} MB" else "?"
        val notesLines = rel.notes.lines().filter { it.isNotBlank() }.take(10).joinToString("\n")
        val msg = buildString {
            append(tr("현재 버전: v0.1.${result.currentVersionCode}\n", "Текущая версия: v0.1.${result.currentVersionCode}\n"))
            append(tr("새 버전: ${rel.tagName} ($sizeText)\n", "Новая версия: ${rel.tagName} ($sizeText)\n"))
            if (!result.upstreamTag.isNullOrBlank()) {
                append(tr("원본 업스트림 최신: ${result.upstreamTag}\n", "Апстрим: ${result.upstreamTag}\n"))
            }
            if (notesLines.isNotBlank()) {
                append("\n$notesLines")
            }
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(tr("Odin 3 업데이트 사용 가능", "Доступно обновление Odin 3"))
            .setMessage(msg)
            .setNegativeButton(tr("나중에", "Позже"), null)
            .setNeutralButton(tr("이 버전 건너뛰기", "Пропустить версию")) { _, _ ->
                setSkippedTag(activity, rel.tagName)
                Toast.makeText(activity, tr("${rel.tagName} 알림을 건너뜁니다.", "Версия ${rel.tagName} пропущена."), Toast.LENGTH_SHORT).show()
            }
        if (!rel.apkUrl.isNullOrBlank()) {
            builder.setPositiveButton(tr("업데이트 설치", "Установить")) { _, _ ->
                downloadAndInstall(activity, rel)
            }
        } else {
            builder.setPositiveButton(tr("릴리스 열기", "Открыть релиз")) { _, _ ->
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.htmlUrl)))
            }
        }
        builder.show()
    }

    private fun downloadAndInstall(activity: Activity, rel: ReleaseInfo) {
        val apkUrl = rel.apkUrl ?: return
        if (!activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle(tr("앱 설치 권한 필요", "Нужно разрешение на установку"))
                .setMessage(tr(
                    "GitHub에서 받은 APK를 바로 설치하려면 '이 출처의 앱 허용'이 필요합니다. 설정에서 허용한 뒤 다시 업데이트를 눌러 주세요.",
                    "Разрешите установку из этого источника, затем повторите обновление.",
                ))
                .setPositiveButton(tr("설정 열기", "Настройки")) { _, _ ->
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                }
                .setNegativeButton(tr("취소", "Отмена"), null)
                .show()
            return
        }

        val progressDlg = AlertDialog.Builder(activity)
            .setTitle(tr("업데이트 다운로드 중", "Загрузка обновления"))
            .setMessage(tr("연결 중…", "Подключение…"))
            .setCancelable(false)
            .show()

        Thread {
            val outDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            outDir.listFiles()?.forEach { if (it.name.endsWith(".apk") || it.name.endsWith(".tmp")) it.delete() }
            val safeName = "cyport-odin3-v${rel.versionCode}.apk"
            val tmpFile = File(outDir, "$safeName.tmp")
            val apkFile = File(outDir, safeName)
            var err: String? = null
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "CyPort-Odin3")
                }
                val code = conn.responseCode
                if (code !in 200..299) throw IllegalStateException("HTTP $code")
                val total = conn.contentLengthLong.let { if (it > 0) it else rel.apkSizeBytes }
                conn.inputStream.use { input ->
                    tmpFile.outputStream().use { output ->
                        val buf = ByteArray(65536)
                        var copied = 0L
                        var lastUi = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 250) {
                                lastUi = now
                                val msg = if (total > 0) {
                                    val pct = (copied * 100 / total).coerceIn(0, 100)
                                    "$pct% (${copied / (1024 * 1024)} / ${total / (1024 * 1024)} MB)"
                                } else {
                                    "${copied / (1024 * 1024)} MB"
                                }
                                activity.runOnUiThread {
                                    if (progressDlg.isShowing) progressDlg.setMessage(msg)
                                }
                            }
                        }
                    }
                }
                check(tmpFile.length() > 100_000) { "Downloaded APK too small" }
                if (!tmpFile.renameTo(apkFile)) {
                    apkFile.delete()
                    check(tmpFile.renameTo(apkFile))
                }
            } catch (e: Exception) {
                tmpFile.delete()
                err = e.message ?: e.javaClass.simpleName
            } finally {
                conn?.disconnect()
            }

            activity.runOnUiThread {
                if (progressDlg.isShowing) progressDlg.dismiss()
                if (err != null) {
                    Toast.makeText(activity, tr("다운로드 실패: $err", "Ошибка загрузки: $err"), Toast.LENGTH_LONG).show()
                } else {
                    val uri = LogFileProvider.uriForUpdateApk(activity, apkFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                }
            }
        }.start()
    }
}
