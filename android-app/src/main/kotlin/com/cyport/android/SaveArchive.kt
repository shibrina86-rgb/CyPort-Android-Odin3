package com.cyport.android

import java.io.*
import java.util.zip.*

/** PC/Mac saves keep their original bytes. All input is staged before committing new slots. */
object SaveArchive {
    private const val LIMIT = 2L * 1024 * 1024 * 1024
    fun slots(root: File): List<File> = root.listFiles()?.filter { it.isDirectory && File(it, "sav.dat").let { s -> s.isFile && s.length() > 0 } }?.sortedBy { it.name } ?: emptyList()
    fun importZip(input: InputStream, root: File, scratch: File): Int {
        val stage = File(scratch, "save-import-${java.util.UUID.randomUUID()}")
        check(stage.mkdirs()) { "임시 폴더를 만들 수 없습니다." }
        val moved = mutableListOf<File>()
        try {
            var total = 0L; var count = 0
            val names = HashSet<String>()
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val name = e.name.replace('\\', '/')
                    require(name.isNotEmpty() && !name.startsWith('/') && !name.contains(':') && name.split('/').none { it == ".." || it == "." } && name.length < 512) { "ZIP 내부 경로가 올바르지 않습니다." }
                    require(names.add(name) && ++count <= 10000) { "ZIP 항목이 중복되거나 너무 많습니다." }
                    val file = File(stage, name)
                    require(file.canonicalPath.startsWith(stage.canonicalPath + File.separator))
                    if (e.isDirectory) { check(file.mkdirs() || file.isDirectory); continue }
                    check(file.parentFile.mkdirs() || file.parentFile.isDirectory)
                    FileOutputStream(file).use { out ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val n = zip.read(buffer); if (n < 0) break
                            total += n; require(total <= LIMIT) { "세이브 ZIP은 압축 해제 기준 2GB 이하여야 합니다." }
                            out.write(buffer, 0, n)
                        }
                        out.fd.sync()
                    }
                    zip.closeEntry()
                }
            }
            val saves = stage.walkTopDown().filter { it.isDirectory && File(it, "sav.dat").let { s -> s.isFile && s.length() > 0 } }.toList()
            require(saves.isNotEmpty()) { "sav.dat가 들어 있는 세이브 폴더가 없습니다." }
            require(saves.none { a -> saves.any { b -> a != b && b.toPath().startsWith(a.toPath()) } }) { "세이브 폴더 구조가 중첩되어 있습니다." }
            check(root.mkdirs() || root.isDirectory)
            for (save in saves) {
                val match = Regex("(ManualSave|AutoSave|QuickSave|EndGameSave|PointOfNoReturnSave)-[0-9]+", RegexOption.IGNORE_CASE).matchEntire(save.name)
                val prefix = match?.groupValues?.get(1) ?: "ManualSave"
                var target = File(root, if (match != null) save.name else "ManualSave-0")
                var number = 0
                while (target.exists()) target = File(root, "$prefix-${number++}")
                check(save.renameTo(target)) { "세이브를 저장할 공간이 부족하거나 이동할 수 없습니다." }
                moved.add(target)
            }
            return moved.size
        } catch (e: Exception) { moved.forEach { it.deleteRecursively() }; throw e }
        finally { stage.deleteRecursively() }
    }
    fun exportZip(root: File, output: OutputStream): Int {
        val saves = slots(root)
        require(saves.isNotEmpty()) { "내보낼 세이브가 없습니다. 게임에서 먼저 저장해 주세요." }
        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            for (save in saves) for (f in save.walkTopDown().filter { it.isFile }) {
                require(!java.nio.file.Files.isSymbolicLink(f.toPath())) { "세이브에 링크 파일이 있습니다." }
                zip.putNextEntry(ZipEntry(save.name + "/" + f.relativeTo(save).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
            }
        }
        return saves.size
    }
}
