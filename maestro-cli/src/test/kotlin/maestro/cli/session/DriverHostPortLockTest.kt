package maestro.cli.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DriverHostPortLockTest {

    @TempDir
    lateinit var dir: Path

    private val ports = 27001..27020

    private fun acquire(locksDir: Path = dir, preferredMayBeBusy: Boolean = false) =
        DriverHostPortLock.acquire(ports, preferredMayBeBusy = preferredMayBeBusy, locksDir = locksDir)

    @Test
    fun `a lone run gets the first port of the range`() {
        assertEquals(27001, acquire())
        DriverHostPortLock.release(27001, dir)
    }

    @Test
    fun `a busy first port is skipped unless a running driver is expected on it`() {
        ServerSocket(27001).use {
            val other = acquire()!!
            assertNotEquals(27001, other)
            DriverHostPortLock.release(other, dir)

            assertEquals(27001, acquire(preferredMayBeBusy = true))
            DriverHostPortLock.release(27001, dir)
        }
    }

    @Test
    fun `threads acquiring from the same range never collide`() {
        val executor = Executors.newFixedThreadPool(8)
        val results = (0 until 8).map { executor.submit<Int?> { acquire() } }
            .map { it.get(5, TimeUnit.SECONDS)!! }
        executor.shutdown()

        assertEquals(results.size, results.toSet().size, "found duplicate ports: $results")
        results.forEach { DriverHostPortLock.release(it, dir) }
    }

    @Test
    fun `a locked but still empty lock file is not treated as stale`() {
        FileChannel.open(dir.resolve("port-27001.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
            it.lock()
            assertFalse(DriverHostPortLock.tryAcquire(27001, dir))
        }
    }

    @Test
    fun `an unlocked lock file naming a live pid is reclaimed`() {
        Files.writeString(dir.resolve("port-27001.lock"), ProcessHandle.current().parent().get().pid().toString())

        assertTrue(DriverHostPortLock.tryAcquire(27001, dir))
        DriverHostPortLock.release(27001, dir)
    }

    @Test
    fun `an unusable lock directory falls back to the free port check`() {
        val notADirectory = Files.createFile(dir.resolve("file"))

        assertEquals(27001, acquire(notADirectory))
        assertNotEquals(27001, acquire(notADirectory))
    }

    @Test
    fun `a port locked by another process is refused until that process dies`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val other = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"),
            "maestro.cli.session.PortLockHolder", dir.toString(), "27001",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("true", other.inputStream.bufferedReader().readLine())
            assertFalse(DriverHostPortLock.tryAcquire(27001, dir))
        } finally {
            other.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }

        assertTrue(DriverHostPortLock.tryAcquire(27001, dir))
        DriverHostPortLock.release(27001, dir)
    }

    @Test
    fun `a second acquire in the same process does not drop the first lock`() {
        assertTrue(DriverHostPortLock.tryAcquire(27001, dir))
        assertFalse(DriverHostPortLock.tryAcquire(27001, dir))

        val other = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"),
            "maestro.cli.session.PortLockHolder", dir.toString(), "27001",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            assertEquals("false", other.inputStream.bufferedReader().readLine())
        } finally {
            other.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
            DriverHostPortLock.release(27001, dir)
        }
    }
}

/** Second JVM for the cross-process tests: locks a port, reports the result and waits to be killed. */
object PortLockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        println(DriverHostPortLock.tryAcquire(args[1].toInt(), Path.of(args[0])))
        System.`in`.read()
    }
}
