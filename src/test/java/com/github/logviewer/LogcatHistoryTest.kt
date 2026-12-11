package com.github.logviewer

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LogcatHistoryTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun exportIncludesOlderLogsInArrivalOrder() =
        runBlocking {
            val exportDirectory = files.newFolder()
            val lines = List(2_110) { index -> log("日志 $index").origin }
            LogcatHistory(files.newFolder()).use { history ->
                lines.forEach { history.append(it) }

                val file = checkNotNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                assertEquals(lines, file.readLines())
            }
        }

    @Test
    fun clearStartsANewExportHistoryAndCloseRemovesTheTemporaryFile() =
        runBlocking {
            val historyDirectory = files.newFolder()
            val exportDirectory = files.newFolder()
            val afterClear = log("after Clear").origin
            LogcatHistory(historyDirectory).use { history ->
                history.append(log("before Clear").origin)
                history.clear()
                assertNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                history.append(afterClear)

                val file = checkNotNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                assertEquals(listOf(afterClear), file.readLines())
            }
            assertEquals(emptyList<String>(), historyDirectory.list()?.toList())
        }

    @Test
    fun exportPreservesAllBytesWhenTheSpoolChannelWritesShort() =
        runBlocking {
            LogcatHistory(files.newFolder()) { SpoolChannel(it, ::writeThreeBytes) }.use { history ->
                history.append("多字节 log text")

                val copy = ByteArrayOutputStream()
                history.copyTo(copy)
                assertEquals("多字节 log text\n", copy.toString(Charsets.UTF_8.name()))
            }
        }

    @Test
    fun clearRetiresTheIdleSpoolWithoutWaitingForAnotherAppend() {
        val directory = files.newFolder()
        val clearThread = Thread.currentThread()
        lateinit var channel: SpoolChannel
        LogcatHistory(directory) { SpoolChannel(it).also { channel = it } }.use { history ->
            history.append("about to be cleared")
            assertTrue(channel.isOpen)
            assertEquals(emptyList<String>(), directory.list()?.toList())

            history.clear()

            channel.awaitClosed()
            assertNotSame(clearThread, channel.closeThread)
        }
    }

    @Test
    fun exportRequestedBeforeClearCopiesThePreviousHistory() =
        runBlocking {
            val directory = PausedExportDirectory(files.newFolder())
            val channels = mutableListOf<SpoolChannel>()
            LogcatHistory(files.newFolder()) { SpoolChannel(it).also(channels::add) }.use { history ->
                history.append("before Clear")
                val pinned = channels.single()
                val export =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ExportLogFileUtils.exportHistory(history, directory::resolve)
                    }
                try {
                    directory.awaitExport()
                    history.clear()
                    history.append("after Clear")
                    assertTrue("Spool closed before the export could read it", pinned.isOpen)
                } finally {
                    directory.resumeExport()
                }

                assertEquals("before Clear\n", export.await()?.readText())
                pinned.awaitClosed()
            }
        }

    @Test
    fun exportRequestedBeforeAppendCopiesOnlyItsOriginalBytePrefix() =
        runBlocking {
            val directory = PausedExportDirectory(files.newFolder())
            LogcatHistory(files.newFolder()).use { history ->
                history.append("original 多字节")
                val export =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ExportLogFileUtils.exportHistory(history, directory::resolve)
                    }
                try {
                    directory.awaitExport()
                    history.append("later append")
                } finally {
                    directory.resumeExport()
                }

                assertEquals("original 多字节\n", export.await()?.readText())
            }
        }

    @Test
    fun exportPinsTheCompletedPrefixWhileAnAppendIsBlockedInIO() =
        runBlocking {
            val directory = PausedExportDirectory(files.newFolder())
            val writeGate = IoGate()
            LogcatHistory(files.newFolder()) { path ->
                SpoolChannel(path) { channel, source ->
                    writeGate.pause()
                    channel.write(source)
                }
            }.use { history ->
                history.append("completed row")
                val writer = async(Dispatchers.IO) { history.append("x".repeat(16_384)) }
                try {
                    writeGate.awaitEntry()
                    val export =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            ExportLogFileUtils.exportHistory(history, directory::resolve)
                        }
                    try {
                        directory.awaitExport()
                        writeGate.resume()
                        writer.await()
                    } finally {
                        directory.resumeExport()
                    }

                    assertEquals("completed row\n", export.await()?.readText())
                } finally {
                    writeGate.resume()
                }
            }
        }

    @Test
    fun cancelledExportReleasesTheSpoolAfterHistoryCloses() =
        runBlocking {
            val exportDirectory = files.newFolder()
            val directory = PausedExportDirectory(exportDirectory)
            lateinit var channel: SpoolChannel
            val history = LogcatHistory(files.newFolder()) { SpoolChannel(it).also { channel = it } }
            history.use {
                history.append("row pinned before destruction")
                val export =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ExportLogFileUtils.exportHistory(history, directory::resolve)
                    }
                try {
                    directory.awaitExport()
                    history.close()
                    assertTrue("Pinned spool closed before the export released it", channel.isOpen)
                    export.cancel()
                } finally {
                    directory.resumeExport()
                }
                export.join()

                channel.awaitClosed()
                assertEquals(emptyList<String>(), exportDirectory.list()?.toList())
            }
        }

    @Test
    fun exportCannotRetryAnIncompleteHistoryAfterAPartialSpoolWrite() =
        runBlocking {
            val exportDirectory = files.newFolder()
            lateinit var failedChannel: SpoolChannel
            var injectFailure = true
            var writes = 0
            LogcatHistory(files.newFolder()) { path ->
                if (injectFailure) {
                    SpoolChannel(path) { channel, source ->
                        when (writes++) {
                            0 -> writeThreeBytes(channel, source)
                            1 -> throw IOException("Test spool write failure")
                            else -> channel.write(source)
                        }
                    }.also { failedChannel = it }
                } else {
                    SpoolChannel(path)
                }
            }.use { history ->
                history.append("received before write error")
                assertNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                failedChannel.awaitClosed()
                history.append("later in the failed history")
                assertNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                assertEquals(emptyList<String>(), exportDirectory.list()?.toList())

                injectFailure = false
                history.clear()
                history.append("new history after Clear")
                val exported = ExportLogFileUtils.exportHistory(history) { exportDirectory }
                assertEquals("new history after Clear\n", exported?.readText())
            }
        }

    @Test
    fun prematureEofRetiresTheBrokenSpoolUntilClear() =
        runBlocking {
            val exportDirectory = files.newFolder()
            lateinit var channel: SpoolChannel
            LogcatHistory(files.newFolder()) { SpoolChannel(it).also { channel = it } }.use { history ->
                history.append("record at risk")
                history.copyTo(ByteArrayOutputStream())
                val broken = channel
                broken.truncate(0)

                assertNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })
                broken.awaitClosed()
                history.append("record after failure")
                assertNull(ExportLogFileUtils.exportHistory(history) { exportDirectory })

                history.clear()
                history.append("record after Clear")
                assertEquals(
                    "record after Clear\n",
                    ExportLogFileUtils.exportHistory(history) { exportDirectory }?.readText(),
                )
            }
        }

    @Test
    fun failedExportWritePropagatesAndDoesNotDamageTheSpoolForRetry() =
        runBlocking {
            val line = "byte content ".repeat(2_000)
            val error = IOException("Test destination write failure")
            LogcatHistory(files.newFolder()).use { history ->
                history.append(line)
                val failing =
                    object : ByteArrayOutputStream() {
                        private var failed = false

                        override fun write(buffer: ByteArray, offset: Int, count: Int) {
                            if (size() > 0 && !failed) {
                                failed = true
                                super.write(buffer, offset, count / 2)
                                throw error
                            }
                            super.write(buffer, offset, count)
                        }
                    }
                assertSame(error, runCatching { history.copyTo(failing) }.exceptionOrNull())

                val copy = ByteArrayOutputStream()
                history.copyTo(copy)
                assertEquals("$line\n", copy.toString(Charsets.UTF_8.name()))
            }
        }

    @Test
    fun exportAlreadyInProgressSurvivesClearAndExcludesLaterWrites() =
        runBlocking {
            val directory = files.newFolder()
            val oldLine = "old row ".repeat(2_000)
            LogcatHistory(directory).use { history ->
                val oldGeneration = history.generation
                history.append(oldLine)
                val copy =
                    object : ByteArrayOutputStream() {
                        override fun write(buffer: ByteArray, offset: Int, count: Int) {
                            if (size() == 0) {
                                history.clear()
                                history.append("old queued line", oldGeneration)
                                history.append("new line")
                            }
                            super.write(buffer, offset, count)
                        }
                    }

                history.copyTo(copy)
                assertEquals("$oldLine\n", copy.toString(Charsets.UTF_8.name()))
                val next = ByteArrayOutputStream()
                history.copyTo(next)
                assertEquals("new line\n", next.toString(Charsets.UTF_8.name()))
                assertEquals(emptyList<String>(), directory.list()?.toList())
            }
        }

    private suspend fun LogcatHistory.copyTo(output: OutputStream) {
        withSnapshot { copy -> copy(output) }
    }

    private class PausedExportDirectory(
        private val directory: File,
    ) {
        private val gate = IoGate()

        fun resolve(): File {
            gate.pause()
            return directory
        }

        fun awaitExport() = gate.awaitEntry()

        fun resumeExport() = gate.resume()
    }

    private class IoGate {
        private val entered = CountDownLatch(1)
        private val resume = CountDownLatch(1)

        fun pause() {
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }

        fun awaitEntry() = assertTrue("IO did not reach the gate", entered.await(5, TimeUnit.SECONDS))

        fun resume() = resume.countDown()
    }

    private class SpoolChannel(
        path: File,
        private val write: (FileChannel, ByteBuffer) -> Int = FileChannel::write,
    ) : FileChannel() {
        private val channel = RandomAccessFile(path, "rw").channel
        private val closed = CountDownLatch(1)
        lateinit var closeThread: Thread
            private set

        fun awaitClosed() = assertTrue("Spool channel was not closed", closed.await(5, TimeUnit.SECONDS))

        override fun write(source: ByteBuffer): Int = write(channel, source)

        override fun implCloseChannel() {
            channel.close()
            closeThread = Thread.currentThread()
            closed.countDown()
        }

        override fun size(): Long = channel.size()

        override fun position(): Long = channel.position()

        override fun position(position: Long): FileChannel = apply { channel.position(position) }

        override fun read(target: ByteBuffer): Int = channel.read(target)

        override fun read(target: ByteBuffer, position: Long): Int = channel.read(target, position)

        override fun read(targets: Array<out ByteBuffer>, offset: Int, length: Int): Long =
            channel.read(targets, offset, length)

        override fun write(source: ByteBuffer, position: Long): Int = channel.write(source, position)

        override fun write(sources: Array<out ByteBuffer>, offset: Int, length: Int): Long =
            channel.write(sources, offset, length)

        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long =
            channel.transferTo(position, count, target)

        override fun transferFrom(source: ReadableByteChannel, position: Long, count: Long): Long =
            channel.transferFrom(source, position, count)

        override fun truncate(size: Long): FileChannel = apply { channel.truncate(size) }

        override fun force(metaData: Boolean) = channel.force(metaData)

        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer =
            channel.map(mode, position, size)

        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = channel.lock(position, size, shared)

        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? =
            channel.tryLock(position, size, shared)
    }

    private fun writeThreeBytes(channel: FileChannel, source: ByteBuffer): Int {
        val limit = source.limit()
        try {
            source.limit(minOf(limit, source.position() + 3))
            return channel.write(source)
        } finally {
            source.limit(limit)
        }
    }
}
