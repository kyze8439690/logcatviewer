package com.github.logviewer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.coroutines.EmptyCoroutineContext

/** Keeps unfiltered session history in private cache without retaining the parsed rows. */
internal class LogcatHistory(
    private val cacheDir: File,
    private val openChannel: (File) -> FileChannel = { RandomAccessFile(it, "rw").channel },
) : Closeable {
    // Appends and flushes take ioLock first, then metadataLock. Callers on main only take metadataLock.
    private val ioLock = Any()
    private val metadataLock = Any()
    private var spool: Spool? = null
    private var failed = false
    private var closed = false

    @Volatile
    var generation: Long = 0
        private set

    @Suppress("PrintStackTrace")
    fun append(line: String, entryGeneration: Long = generation) {
        synchronized(ioLock) {
            var target: Spool? = null
            try {
                val active = spoolForAppend(entryGeneration) ?: return
                target = active
                val bytes = line.toByteArray(Charsets.UTF_8)
                active.writer.write(bytes)
                active.writer.write('\n'.code)
                synchronized(metadataLock) { active.length += bytes.size + 1L }
            } catch (e: IOException) {
                target?.writeFailure = e
                retireFailedGeneration(entryGeneration)
                e.printStackTrace()
            }
        }
    }

    fun clear() {
        synchronized(metadataLock) {
            generation++
            failed = false
            retireSpoolLocked()
        }
    }

    /** Invalidates the history immediately; the descriptor closes on IO after its last export. */
    override fun close() {
        synchronized(metadataLock) {
            closed = true
            retireSpoolLocked()
        }
    }

    /** Pins the completed byte prefix before [use] can suspend or dispatch to IO. */
    suspend fun <T> withSnapshot(use: suspend (suspend (OutputStream) -> Unit) -> T): T? {
        val (source, length) =
            synchronized(metadataLock) {
                val active = spool ?: return null
                if (active.length == 0L) return null
                active.references++
                active to active.length
            }
        try {
            return use { output -> copyPrefix(source, length, output) }
        } finally {
            synchronized(metadataLock) { releaseSpoolLocked(source) }
        }
    }

    private fun spoolForAppend(entryGeneration: Long): Spool? {
        synchronized(metadataLock) {
            if (closed || entryGeneration != generation || failed) return null
            spool?.let { return it }
        }
        val opened = openSpool(entryGeneration)
        synchronized(metadataLock) {
            if (!closed && entryGeneration == generation) {
                spool = opened
                return opened
            }
        }
        opened.close()
        return null
    }

    private fun retireFailedGeneration(entryGeneration: Long) {
        synchronized(metadataLock) {
            if (entryGeneration != generation) return
            failed = true
            retireSpoolLocked()
        }
    }

    private fun retireSpoolLocked() {
        val old = spool ?: return
        spool = null
        releaseSpoolLocked(old)
    }

    private fun releaseSpoolLocked(source: Spool) {
        source.references--
        if (source.references == 0) {
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                synchronized(ioLock) { source.close() }
            }
        }
    }

    private fun openSpool(entryGeneration: Long): Spool {
        val path = File.createTempFile("logcat-history-", ".log", cacheDir)
        try {
            val channel = openChannel(path)
            // Android keeps the open file readable after unlink. Process death then releases the disk space.
            if (path.delete()) return Spool(channel, entryGeneration)
            channel.close()
            throw IOException("Could not unlink log history")
        } finally {
            if (path.exists()) path.delete()
        }
    }

    private suspend fun copyPrefix(source: Spool, length: Long, output: OutputStream) {
        val context = currentCoroutineContext()
        synchronized(ioLock) {
            context.ensureActive()
            try {
                source.flushPrefix(length)
            } catch (e: IOException) {
                source.writeFailure = e
                throw e
            } finally {
                if (source.writeFailure != null) retireFailedGeneration(source.generation)
            }
        }
        val buffer = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
        var offset = 0L
        while (offset < length) {
            context.ensureActive()
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), length - offset).toInt())
            val count = try {
                source.read(buffer, offset)
            } catch (e: IOException) {
                retireFailedGeneration(source.generation)
                throw e
            }
            output.write(buffer.array(), 0, count)
            offset += count
        }
    }

    private class Spool(
        private val channel: FileChannel,
        val generation: Long,
    ) : Closeable {
        val writer = SpoolOutputStream(channel).buffered()
        var length = 0L
        var references = 1 // Active history holds one reference; each export holds another.
        var writeFailure: IOException? = null

        fun flushPrefix(length: Long) {
            if (channel.position() >= length) return
            writeFailure?.let { throw it }
            try {
                writer.flush()
            } catch (e: IOException) {
                writeFailure = e
                // A failed later write may still have reached the pinned prefix.
                if (channel.position() < length) throw e
            }
        }

        fun read(buffer: ByteBuffer, offset: Long): Int {
            val count = channel.read(buffer, offset)
            if (count <= 0) throw EOFException("Log history ended during export")
            return count
        }

        @Suppress("PrintStackTrace")
        override fun close() {
            try {
                // With the history and all exports done, the unused buffered suffix can be discarded.
                channel.close()
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
    }

    private class SpoolOutputStream(
        private val channel: FileChannel,
    ) : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val pending = ByteBuffer.wrap(bytes, offset, length)
            while (pending.hasRemaining()) {
                if (channel.write(pending) <= 0) throw IOException("Log history write made no progress")
            }
        }
    }
}
