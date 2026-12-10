package com.onatakduman.kserialport

import android.os.SystemClock
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.FileDescriptor
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises SerialPortConnection's read/close lifecycle over a pipe (no serial
 * hardware or root needed) and the native error reporting.
 */
@RunWith(AndroidJUnit4::class)
class SerialPortConnectionTest {

    private lateinit var readEnd: FileDescriptor
    private lateinit var writeEnd: FileDescriptor
    private lateinit var connection: SerialPortConnection

    @Before
    fun setUp() {
        val pipe = Os.pipe()
        readEnd = pipe[0]
        writeEnd = pipe[1]
        connection = SerialPortConnection(readEnd)
    }

    @After
    fun tearDown() {
        connection.close()
        try {
            Os.close(writeEnd)
        } catch (_: Exception) {
        }
    }

    @Test
    fun dataArrivesWithoutBatchingDelay() = runBlocking {
        val received = Channel<ByteArray>(Channel.UNLIMITED)
        val job = launch(Dispatchers.Default) { connection.readFlow.collect { received.send(it) } }
        delay(300) // let the collector reach poll()

        val sentAt = SystemClock.elapsedRealtime()
        Os.write(writeEnd, byteArrayOf(1, 2, 3), 0, 3)
        val data = withTimeout(2_000) { received.receive() }
        val latency = SystemClock.elapsedRealtime() - sentAt

        assertArrayEquals(byteArrayOf(1, 2, 3), data)
        assertTrue("latency was $latency ms", latency < 50)
        job.cancel()
    }

    @Test
    fun closeEndsIdleCollectionImmediately() = runBlocking {
        val finished = CompletableDeferred<Long>()
        launch(Dispatchers.Default) {
            connection.readFlow.collect {}
            finished.complete(SystemClock.elapsedRealtime())
        }
        delay(300)

        val closeStart = SystemClock.elapsedRealtime()
        connection.close()
        val closeTook = SystemClock.elapsedRealtime() - closeStart
        val endedAfter = withTimeout(2_000) { finished.await() } - closeStart

        assertTrue("close() took $closeTook ms", closeTook < 50)
        assertTrue("collection ended $endedAfter ms after close()", endedAfter < 100)
        assertTrue(connection.isClosed)
    }

    @Test
    fun closeIsIdempotentAndWritesFailAfterwards() = runBlocking {
        connection.close()
        connection.close()
        try {
            connection.write(byteArrayOf(1))
            fail("write after close must throw")
        } catch (e: IOException) {
            assertEquals("Serial port is closed", e.message)
        }
        // A collection started after close() completes at once.
        withTimeout(1_000) { connection.readFlow.collect { fail("no data expected") } }
    }

    @Test
    fun endOfStreamIsReportedAsIOException() = runBlocking {
        val result = async(Dispatchers.Default) {
            runCatching { connection.readFlow.collect {} }.exceptionOrNull()
        }
        delay(300)
        Os.close(writeEnd) // the "device" goes away
        val error = withTimeout(2_000) { result.await() }
        assertTrue("got $error", error is IOException)
    }

    @Test
    fun cancelledCollectorReleasesItsThread() = runBlocking {
        val job = launch(Dispatchers.Default) { connection.readFlow.collect {} }
        delay(300)
        val start = SystemClock.elapsedRealtime()
        job.cancel()
        withTimeout(2_000) { job.join() }
        val took = SystemClock.elapsedRealtime() - start
        assertTrue("cancel took $took ms", took < 1_000)
    }

    @Test
    fun openReportsErrno() {
        try {
            SerialPortJNI.open("/dev/kserialport-does-not-exist", 0)
            fail("open must throw")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("No such file or directory"))
        }
    }

    @Test
    fun configureReportsErrnoOnNonTty() {
        val pipe = Os.pipe()
        try {
            SerialPortJNI.configure(pipe[0], 115200, 8, 1, 0)
            fail("configure on a pipe must throw")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("tcgetattr"))
        } finally {
            Os.close(pipe[0])
            Os.close(pipe[1])
        }
    }

    @Test
    fun configureWorksOnPseudoTerminal() {
        val fd = SerialPortJNI.open("/dev/ptmx", 0)!!
        try {
            assertTrue(SerialPortJNI.configure(fd, 115200, 8, 1, 2))
            assertTrue(SerialPortJNI.configure(fd, 9600, 7, 2, 1))
            try {
                SerialPortJNI.configure(fd, 0, 8, 1, 0)
                fail("baud 0 must be rejected")
            } catch (e: IOException) {
                assertTrue(e.message, e.message!!.contains("Unsupported baud rate: 0"))
            }
        } finally {
            SerialPortJNI.close(fd)
        }
    }

    @Test
    fun nativeLibraryLoads() {
        assertTrue(SerialPort.isNativeLibraryLoaded)
    }

    @Test(expected = IllegalArgumentException::class)
    fun baudZeroIsRejected() {
        SerialPort("/dev/ttyS0", baudRate = 0)
    }
}
