package com.cyport.android

import android.app.*
import android.content.*
import android.net.Uri
import java.io.File

object SaveTransfer {
    const val IMPORT = 1006
    const val EXPORT = 1007
    private fun root(a: Activity) = File(a.filesDir, "cp2077_data/home/Library/Application Support/CD Projekt Red/Cyberpunk 2077/saves")
    private fun ready(a: Activity): Boolean {
        val running = (a.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).runningAppProcesses.orEmpty().any { it.processName == a.packageName + ":game" }
        if (running) AlertDialog.Builder(a).setMessage("게임을 완전히 종료한 뒤 세이브를 가져오거나 내보내 주세요.").setPositiveButton("확인", null).show()
        return !running
    }
    fun pick(a: Activity, importing: Boolean) {
        if (!ready(a)) return
        if (!importing && SaveArchive.slots(root(a)).isEmpty()) {
            AlertDialog.Builder(a).setMessage("내보낼 세이브가 없습니다. 게임에서 먼저 저장해 주세요.").setPositiveButton("확인", null).show(); return
        }
        val intent = if (importing) Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        } else Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "Cyberpunk2077-saves-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())}.zip")
        }
        a.startActivityForResult(intent, if (importing) IMPORT else EXPORT)
    }
    fun transfer(a: Activity, uri: Uri, importing: Boolean) {
        if (!ready(a)) return
        val progress = ProgressDialog(a).apply { setMessage("세이브를 처리하고 있습니다…"); setCancelable(false); show() }
        Thread {
            val result = runCatching {
                if (importing) {
                    val input = a.contentResolver.openInputStream(uri) ?: error("ZIP 파일을 열 수 없습니다.")
                    val n = input.use { SaveArchive.importZip(it, root(a), a.cacheDir) }
                    "${n}개 세이브를 가져왔습니다. 기존 세이브는 보존했습니다."
                } else {
                    // Build locally first so a failed read cannot create a successful-looking ZIP.
                    val tmp = File.createTempFile("save-export-", ".zip", a.cacheDir)
                    try {
                        val n = tmp.outputStream().use { SaveArchive.exportZip(root(a), it) }
                        val output = a.contentResolver.openOutputStream(uri, "wt") ?: error("저장할 파일을 열 수 없습니다.")
                        output.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                        "${n}개 세이브를 ZIP으로 내보냈습니다. PC 세이브 폴더에 압축을 풀어 주세요."
                    } finally { tmp.delete() }
                }
            }
            a.runOnUiThread { progress.dismiss(); AlertDialog.Builder(a).setTitle(if (result.isSuccess) "세이브 전송 완료" else "세이브 전송 실패").setMessage(result.getOrElse { it.message ?: it.toString() }).setPositiveButton("확인", null).show() }
        }.start()
    }
}
