package com.github.logviewer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportLogFileUtils {
    /** Exports a chronological array of log entries to a shareable file. */
    suspend fun exportLogs(
        cacheDir: File?,
        logs: Array<LogItem>?,
    ): File? {
        if (logs.isNullOrEmpty()) return null
        return writeExport({ cacheDir }) { file ->
            file.bufferedWriter().use { writer ->
                for (log in logs) writer.appendLine(log.origin)
            }
        }
    }

    internal suspend fun exportHistory(history: LogcatHistory, cacheDir: () -> File?): File? =
        history.withSnapshot { copy ->
            writeExport(cacheDir) { file -> file.outputStream().buffered().use { copy(it) } }
        }

    @Suppress("PrintStackTrace")
    private suspend fun writeExport(cacheDir: () -> File?, write: suspend (File) -> Unit): File? =
        withContext(Dispatchers.IO) {
            val directory = cacheDir() ?: return@withContext null
            if (directory.isFile) return@withContext null
            ensureActive()
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            val file = File(directory, dateFormat.format(Date()) + ".log")
            var created = false
            var complete = false
            try {
                created = file.createNewFile()
                if (!created) return@withContext null
                write(file)
                ensureActive()
                complete = true
                file
            } catch (e: IOException) {
                e.printStackTrace()
                null
            } finally {
                if (created && !complete) file.delete()
            }
        }
}
