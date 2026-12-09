package com.cyport.android

import android.app.Activity
import android.content.Intent
import android.os.Environment
import android.os.Bundle
import android.os.StatFs
import android.util.AtomicFile
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import org.json.JSONObject

/** CYPACK01 is deliberately distinct from NX2APAK: reverse 8 MiB chunks allow small-space installs. */
object DataPack {
    const val NAME = "Cyberpunk2077-data.cypack"
    fun journal(a: Activity) = File(a.filesDir, "cypack-install.json")
    fun find(a: Activity): File? {
        val roots = mutableListOf(File("/sdcard/cyport-android"), File("/sdcard/Download"), File("/sdcard"))
        a.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
            val volume = dir.absolutePath.substringBefore("/Android/")
            roots.add(File(volume, "Download")); roots.add(File(volume, "cyport-android"))
        }
        return roots.map { File(it, NAME) }.firstOrNull { it.isFile }
    }
    fun pending(a: Activity): Boolean = journal(a).exists() || File(journal(a).path + ".bak").exists()
    fun openIfNeeded(a: Activity): Boolean {
        if (!Environment.isExternalStorageManager()) return false
        if (pending(a) || find(a) != null) {
            a.startActivity(Intent(a, DataInstallActivity::class.java)); return true
        }
        return false
    }
}

class DataInstallActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    @Volatile private var working = true
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 60, 40, 40); setBackgroundColor(Cyber.BG)
        }
        box.addView(TextView(this).apply {
            text = "게임 데이터 설치 중"; textSize = 26f; setTextColor(Cyber.YELLOW)
        })
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        box.addView(bar, LinearLayout.LayoutParams(-1, 60))
        status = TextView(this).apply { textSize = 18f; setTextColor(Cyber.CYAN) }
        box.addView(status)
        box.addView(TextView(this).apply {
            text = "검증을 마친 블록을 저장한 뒤 데이터팩을 줄입니다.\n앱을 닫지 마세요. 중단되면 다음 실행 때 이어 설치합니다.\nPC의 원본 게임과 완성 데이터팩은 보존됩니다."
            textSize = 16f; setTextColor(Cyber.YELLOW); setPadding(0, 32, 0, 0)
        })
        setContentView(box)
        Thread({
            try {
                RandomAccessFile(File(filesDir, "cypack-install.lock"), "rw").use { lock ->
                    lock.channel.lock().use { install() }
                }
                working = false
                runOnUiThread {
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    finish()
                }
            } catch (e: Exception) {
                working = false
                android.util.Log.e("CyPack", "Install failed", e)
                try {
                    val errRoot = File(LogStorage.defaultGameRoot(this@DataInstallActivity)).apply { mkdirs() }
                    File(errRoot, ".cypack-status.txt").writeText("ERROR: ${e.stackTraceToString()}")
                } catch (_: Exception) { }
                runOnUiThread { status.text = "설치가 완료되지 않았습니다.\n${e.message}\n\n문제를 해결하고 앱을 다시 실행하세요.\n데이터팩의 남은 부분과 설치된 파일을 지우지 마세요." }
            }
        }, "CyPack-installer").start()
    }
    @Deprecated("Activity back")
    override fun onBackPressed() { if (!working) { finishAffinity() } }

    private fun install() {
        val atomic = AtomicFile(DataPack.journal(this))
        val old = if (DataPack.pending(this)) JSONObject(atomic.openRead().bufferedReader().use { it.readText() }) else null
        val pack = old?.optString("pack")?.let { File(it) } ?: DataPack.find(this)
            ?: error("${DataPack.NAME} 파일을 Download 또는 cyport-android 폴더에 넣어 주세요.")
        val defaultRoot = File(LogStorage.defaultGameRoot(this)).canonicalFile
        val legacyRoot = File(LogStorage.DEFAULT_GAME_ROOT).canonicalFile
        val root = File(old?.optString("root") ?: defaultRoot.path).canonicalFile
        require(root.path == defaultRoot.path || (old != null && root.path == legacyRoot.path)) { "지원하지 않는 설치 경로" }
        root.mkdirs()
        if (old != null && old.getInt("cursor") == -1 && !pack.exists()) {
            val result = GameFiles.check(this, root)
            require(result.ok && !result.noList) { "완료 직후 복구 검사 실패. 게임 파일을 확인하세요." }
            getSharedPreferences(LogStorage.PREFS_NAME, MODE_PRIVATE).edit().putString(LogStorage.KEY_GAME_ROOT, root.path).commit()
            atomic.delete()
            return
        }
        RandomAccessFile(pack, "rw").use { src ->
            val h = ByteArray(64); src.readFully(h)
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8); b.get(magic)
            require(String(magic, Charsets.US_ASCII) == "CYPACK01" && b.int == 1) { "지원하지 않는 데이터팩" }
            val indexSize = b.int; val start = b.long; val total = b.long
            require(indexSize in 1..(16 * 1024 * 1024) && start == 64L + indexSize && total > 0)
            val digest = ByteArray(32); b.get(digest)
            val index = ByteArray(indexSize); src.readFully(index)
            require(MessageDigest.getInstance("SHA-256").digest(index).contentEquals(digest)) { "데이터팩 색인 손상" }
            val meta = JSONObject(String(index, Charsets.UTF_8))
            require(meta.getString("package") == packageName && meta.getLong("total") == total)
            val id = meta.getString("id")
            require(old == null || old.getString("id") == id) { "이어 설치할 데이터팩이 다릅니다." }
            val files = meta.getJSONArray("files"); val chunks = meta.getJSONArray("chunks")
            val targets = (0 until files.length()).map { i ->
                val rel = files.getJSONArray(i).getString(0)
                require(!rel.startsWith("/") && !rel.contains('\\') && rel.split('/').none { it == ".." || it.isEmpty() })
                File(root, rel).canonicalFile.also { require(it.path.startsWith(root.path + File.separator)) }
            }
            var physical = 0L
            val written = LongArray(files.length())
            // Validate the complete index before opening any destination or truncating the pack.
            for (i in chunks.length() - 1 downTo 0) {
                val c = chunks.getJSONArray(i); val f = c.getInt(0); val off = c.getLong(1); val n = c.getInt(2)
                require(f in targets.indices && n in 1..(8 * 1024 * 1024) && off == written[f])
                written[f] += n
            }
            for (i in 0 until chunks.length()) {
                val c = chunks.getJSONArray(i); require(c.getLong(3) == physical); physical += c.getInt(2)
            }
            require(physical == total)
            targets.indices.forEach { require(written[it] == files.getJSONArray(it).getLong(1)) }
            var cursor = old?.getInt("cursor") ?: (chunks.length() - 1)
            require(cursor in -1 until chunks.length())
            val expected = if (cursor < 0) start else chunks.getJSONArray(cursor).let { start + it.getLong(3) + it.getInt(2) }
            require(src.length() >= expected && src.length() <= start + total) { "데이터팩이 잘렸습니다. 원본 팩을 다시 복사해 주세요." }
            if (old == null) require(src.length() == start + total) { "이어 설치 기록이 없는 축소된 팩입니다." }
            // A committed cursor must have durable destination bytes; never silently skip lost data.
            val committed = LongArray(files.length())
            for (i in chunks.length() - 1 downTo cursor + 1) {
                val c = chunks.getJSONArray(i); committed[c.getInt(0)] += c.getInt(2)
            }
            targets.indices.forEach { if (committed[it] > 0) require(targets[it].length() >= committed[it]) { "설치 중인 파일이 없어졌습니다: ${targets[it].name}" } }
            // Same-volume installations reclaim storage continuously. Different volumes retain the source to completion.
            val shrink = android.system.Os.stat(pack.parentFile!!.canonicalPath).st_dev == android.system.Os.stat(root.path).st_dev
            val needed = if (shrink) 256L * 1024 * 1024 else expected - start + 256L * 1024 * 1024
            require(StatFs(root.path).availableBytes >= needed) { "설치 여유 공간이 부족합니다: 약 ${needed / 1024 / 1024} MB 필요" }
            fun checkpoint(next: Int) {
                val obj = JSONObject().put("id", id).put("pack", pack.absolutePath).put("root", root.path).put("cursor", next)
                val stream = atomic.startWrite()
                try { stream.write(obj.toString().toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
                catch (e: Exception) { atomic.failWrite(stream); throw e }
                if (shrink) {
                    val end = if (next < 0) start else chunks.getJSONArray(next).let { start + it.getLong(3) + it.getInt(2) }
                    src.setLength(end); src.fd.sync()
                }
            }
            checkpoint(cursor)
            val begin = System.nanoTime(); var sessionBytes = 0L; var batch = 0L
            var output: RandomAccessFile? = null; var active = -1
            val buf = ByteArray(8 * 1024 * 1024)
            try {
                while (cursor >= 0) {
                    val c = chunks.getJSONArray(cursor); val f = c.getInt(0); val off = c.getLong(1); val n = c.getInt(2)
                    if (active != f) {
                        output?.fd?.sync(); output?.close()
                        targets[f].parentFile!!.mkdirs()
                        output = RandomAccessFile(targets[f], "rw"); active = f
                        if (off == 0L) output.setLength(0)
                    }
                    src.seek(start + c.getLong(3)); src.readFully(buf, 0, n)
                    val crc = CRC32().apply { update(buf, 0, n) }.value
                    require(crc == c.getString(4).toLong(16)) { "블록 검증 실패: ${targets[f].name}. 원본 팩을 다시 복사하세요." }
                    output!!.seek(off); output.write(buf, 0, n)
                    cursor--; batch += n; sessionBytes += n
                    if (batch >= 64L * 1024 * 1024 || cursor < 0) {
                        output.fd.sync()
                        checkpoint(cursor); batch = 0
                        val remain = if (cursor < 0) 0 else chunks.getJSONArray(cursor).let { it.getLong(3) + it.getInt(2) }
                        val done = total - remain
                        val seconds = (System.nanoTime() - begin) / 1e9
                        val speed = sessionBytes / seconds.coerceAtLeast(0.001)
                        val text = String.format(java.util.Locale.KOREA, "%.2f / %.2f GB (%d%%)\n%.0f MB/s · 남은 시간 약 %d분\n%s\n데이터팩 남은 용량: %.2f GB", done / 1e9, total / 1e9, done * 100 / total, speed / 1e6, (remain / speed / 60).toInt(), targets[f].name, src.length() / 1e9)
                        runOnUiThread { bar.progress = (done * 1000 / total).toInt(); status.text = text }
                        android.util.Log.i("CyPack", "progress=$done/$total pack=${src.length()} cursor=$cursor")
                        File(root, ".cypack-status.txt").writeText("progress=$done/$total pack=${src.length()} cursor=$cursor shrink=$shrink\n$text")
                    }
                }
            } finally { output?.close() }
            targets.indices.forEach { i ->
                if (files.getJSONArray(i).getLong(1) == 0L && !targets[i].exists()) { targets[i].parentFile!!.mkdirs(); targets[i].createNewFile() }
                require(targets[i].length() == files.getJSONArray(i).getLong(1)) { "설치 파일 크기 오류: ${targets[i].name}" }
            }
            getSharedPreferences(LogStorage.PREFS_NAME, MODE_PRIVATE).edit().putString(LogStorage.KEY_GAME_ROOT, root.path).commit()
        }
        require(pack.delete()) { "설치는 끝났지만 데이터팩 삭제가 실패했습니다. 파일 접근 권한을 확인해 주세요." }
        atomic.delete()
        File(root, ".cypack-status.txt").writeText("INSTALL COMPLETE; consumed pack removed")
        android.util.Log.i("CyPack", "INSTALL COMPLETE; consumed pack removed")
    }
}
