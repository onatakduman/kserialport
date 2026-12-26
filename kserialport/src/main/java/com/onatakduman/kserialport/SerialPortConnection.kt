package com.onatakduman.kserialport

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * An open serial port.
 *
 * Reads wait in `poll()` on the port together with an internal wake-up pipe,
 * so [close] returns at once and ends every active [readFlow] collection
 * immediately, even when the line is idle. The file descriptor itself is
 * closed only after the last reader or writer has let go of it, so its number
 * can never be reused under a read or write still in progress.
 */
class SerialPortConnection(private val fd: FileDescriptor) : Closeable {

    private val fileInputStream: FileInputStream
    private val fileOutputStream: FileOutputStream

    // close() writes one byte here and never drains it, so the read end stays
    // readable and every poll() on it wakes up, now and later.
    private val wakeRead: FileDescriptor
    private val wakeWrite: FileDescriptor

    private val lock = Any()
    private var activeUsers = 0 // guarded by lock
    private var closeRequested = false // guarded by lock
    private var released = false // guarded by lock

    init {
        // Initialize streams with proper error handling to prevent resource leaks
        var inputStream: FileInputStream? = null
        try {
            inputStream = FileInputStream(fd)
            fileOutputStream = FileOutputStream(fd)
            fileInputStream = inputStream
            val pipe = Os.pipe()
            wakeRead = pipe[0]
            wakeWrite = pipe[1]
            setCloseOnExec(wakeRead)
            setCloseOnExec(wakeWrite)
        } catch (e: ErrnoException) {
            inputStream?.close()
            throw IOException("Cannot create wake-up pipe", e)
        } catch (e: Exception) {
            inputStream?.close()
            throw e
        }
    }

    val inputStream: FileInputStream get() = fileInputStream
    val outputStream: FileOutputStream get() = fileOutputStream

    /** True once [close] has been called. */
    val isClosed: Boolean
        get() = synchronized(lock) { closeRequested }

    /**
     * Controls the logging format for data (HEX, BINARY, ASCII).
     * Default is [DataLogger.Format.HEX].
     */
    var logFormat: DataLogger.Format = DataLogger.Format.HEX

    /**
     * Emits data as it arrives from the serial port, on Dispatchers.IO. Each
     * chunk is emitted as soon as the kernel has it; nothing waits to batch
     * more bytes.
     *
     * The flow completes normally when [close] is called and throws
     * [IOException] when the device goes away (hang-up, EOF, read error).
     * Each collector reads from the port on its own, so use a single
     * collector, or share it with `shareIn` if several need the data.
     */
    val readFlow: Flow<ByteArray> =
            flow {
                        if (!acquire()) return@flow
                        try {
                            val buffer = ByteArray(1024)
                            val fds = arrayOf(pollFd(fd), pollFd(wakeRead))
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (!waitReadable(fds)) {
                                    if (isClosed) break
                                    continue // poll timeout: re-check cancellation
                                }
                                val size = fileInputStream.read(buffer)
                                if (size > 0) {
                                    val data = buffer.copyOf(size)
                                    DataLogger.log("SerialPort (RX)", data, logFormat)
                                    emit(data)
                                } else {
                                    if (isClosed) break
                                    throw IOException("Serial port closed by the device (end of stream)")
                                }
                            }
                        } finally {
                            release()
                        }
                    }
                    .flowOn(Dispatchers.IO)

    /**
     * Writes data to the serial port on Dispatchers.IO.
     *
     * @throws IOException if the port is closed or the write fails
     */
    suspend fun write(data: ByteArray) =
            withContext(Dispatchers.IO) {
                if (!acquire()) throw IOException("Serial port is closed")
                try {
                    DataLogger.log("SerialPort (TX)", data, logFormat)
                    fileOutputStream.write(data)
                    fileOutputStream.flush()
                } finally {
                    release()
                }
            }

    /**
     * Closes the port. Safe to call more than once and from any thread; returns
     * immediately. Active [readFlow] collections complete right away.
     */
    override fun close() {
        synchronized(lock) {
            if (closeRequested) return
            closeRequested = true
            try {
                Os.write(wakeWrite, byteArrayOf(1), 0, 1)
            } catch (e: Exception) {
                Log.w(TAG, "Error waking readers", e)
            }
            if (activeUsers == 0) releaseLocked()
        }
    }

    /**
     * Waits until the port has data (true), or until close() was called or the
     * poll timed out (false). Hang-up and error conditions count as readable
     * so the following read() reports them.
     */
    private fun waitReadable(fds: Array<StructPollfd>): Boolean {
        fds.forEach { it.revents = 0 }
        try {
            Os.poll(fds, POLL_TIMEOUT_MS)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) return false
            throw IOException("poll() failed on serial port", e)
        }
        if (fds[1].revents.toInt() != 0) return false // close() requested
        val revents = fds[0].revents.toInt()
        if (revents and OsConstants.POLLNVAL != 0) {
            throw IOException("Serial port file descriptor is no longer valid")
        }
        return revents != 0
    }

    /** Registers a reader/writer; false if the port is already closed. */
    private fun acquire(): Boolean = synchronized(lock) {
        if (closeRequested) return false
        activeUsers++
        true
    }

    private fun release() = synchronized(lock) {
        activeUsers--
        if (closeRequested && activeUsers == 0) releaseLocked()
    }

    private fun releaseLocked() {
        if (released) return
        released = true
        try {
            SerialPortJNI.close(fd)
        } catch (e: Throwable) {
            // Throwable, not Exception: a missing native lib surfaces as an
            // UnsatisfiedLinkError and close() must never crash the host app.
            Log.w(TAG, "Error closing file descriptor", e)
        }
        closeQuietly(wakeRead)
        closeQuietly(wakeWrite)
    }

    companion object {
        private const val TAG = "SerialPortConnection"

        // Only bounds how long a collector that was cancelled without close()
        // keeps its IO thread. Incoming data and close() wake poll() at once.
        private const val POLL_TIMEOUT_MS = 250

        private fun pollFd(descriptor: FileDescriptor) = StructPollfd().apply {
            fd = descriptor
            events = OsConstants.POLLIN.toShort()
        }

        // Os.fcntlInt is public only since API 30. Below that the flag is left
        // out: calling it could throw a NoSuchMethodError, which is an Error
        // and would escape while the port is being opened.
        private fun setCloseOnExec(descriptor: FileDescriptor) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            try {
                Os.fcntlInt(descriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            } catch (_: ErrnoException) {
                // Not critical: only keeps the pipe out of child processes.
            }
        }

        private fun closeQuietly(descriptor: FileDescriptor) {
            try {
                Os.close(descriptor)
            } catch (_: Exception) {
            }
        }
    }
}
