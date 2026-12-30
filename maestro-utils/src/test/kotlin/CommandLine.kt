import maestro.utils.CommandLine
import maestro.utils.CommandLine.normalizeCommandLineOutput
import maestro.utils.CommandLine.parseCommand
import maestro.utils.CommandLine.runCommand
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CommandLineTest {

    @Test
    fun `parseCommand returns empty list for null or blank input`() {
        assertEquals(emptyList<String>(), parseCommand(null))
        assertEquals(emptyList<String>(), parseCommand(""))
        assertEquals(emptyList<String>(), parseCommand("   "))
    }

    @Test
    fun `parseCommand parses simple space-separated command`() {
        assertEquals(listOf("echo", "hello", "world"), parseCommand("echo hello world"))
    }

    @Test
    fun `parseCommand handles double quotes`() {
        assertEquals(listOf("echo", "hello world"), parseCommand("echo \"hello world\""))
    }

    @Test
    fun `parseCommand handles single quotes`() {
        assertEquals(listOf("echo", "hello world"), parseCommand("echo 'hello world'"))
    }

    @Test
    fun `parseCommand handles escaped spaces and quotes`() {
        assertEquals(listOf("echo", "hello world"), parseCommand("echo hello\\ world"))
        assertEquals(listOf("echo", "hello\"world"), parseCommand("echo hello\\\"world"))
        assertEquals(listOf("echo", "hello'world"), parseCommand("echo hello\\'world"))
    }

    @Test
    fun `parseCommand handles mixed quotes and escapes`() {
        assertEquals(listOf("cmd", "a b", "c"), parseCommand("cmd \"a b\" c"))
        assertEquals(listOf("cmd", "a b", "c"), parseCommand("cmd 'a b' c"))
        assertEquals(listOf("cmd", "a b", "c d"), parseCommand("cmd \"a b\" 'c d'"))
        assertEquals(listOf("cmd", "a b", "c d"), parseCommand("cmd 'a b' \"c d\""))
    }

    @Test
    fun `normalizeCommandLineOutput normalizes newlines and trims`() {
        assertEquals("foo\nbar\nbaz", normalizeCommandLineOutput("foo\r\nbar\rbaz  \n\n"))
        assertEquals("a\\b \"c\"", normalizeCommandLineOutput("a\\b \"c\"\n"))
    }

    @Test
    fun `runCommand returns exit code and both streams`() {
        val result = runCommand("sh -c \"echo out; echo err >&2; exit 3\"")

        assertEquals(CommandLine.Result(3, "out\n", "err\n"), result)
    }

    @Test
    fun `parseCommand keeps backslashes that do not escape anything`() {
        assertEquals(listOf("C:\\tools\\adb.exe", "devices"), parseCommand("C:\\tools\\adb.exe devices"))
        assertEquals(listOf("echo", "a\\b"), parseCommand("echo \"a\\b\""))
        assertEquals(listOf("grep", "a\\\\.b\\\"c"), parseCommand("grep 'a\\\\.b\\\"c'"))
        assertEquals(listOf("echo", "a\\"), parseCommand("echo a\\"))
    }

    @Test
    fun `parseCommand keeps empty quoted arguments`() {
        assertEquals(listOf("cmd", "", "x", ""), parseCommand("cmd \"\" x ''"))
    }

    @Test
    fun `runCommand does not deadlock on output larger than the pipe buffer`() {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            runCommand("sh -c \"head -c 1000000 /dev/zero; head -c 1000000 /dev/zero >&2\"")
        }
    }

    @Test
    fun `runCommand closes stdin of the child`() {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            runCommand("cat")
        }
    }

    @Test
    fun `runCommand returns when a background grandchild keeps stdout open`() {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            runCommand("sh -c \"sleep 20 & echo hi\"")
        }
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            runCommand("sh -c \"sleep 20 & echo hi\"", timeout = 3000)
        }
    }

    @Test
    fun `runCommand kills descendants on timeout`() {
        val marker = File.createTempFile("maestro", "marker").apply { delete() }
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertThrows(TimeoutException::class.java) {
                runCommand("sh -c \"(sleep 2; touch ${marker.absolutePath}) & wait\"", timeout = 500)
            }
        }
        Thread.sleep(3000)
        assertFalse(marker.exists())
    }

    @Test
    fun `runCommand kills the process tree and keeps the interrupt flag when interrupted`() {
        val pidFile = File.createTempFile("maestro", "pid").apply { deleteOnExit() }
        var thrown: Throwable? = null
        var interrupted = false
        val runner = thread {
            try {
                runCommand("sh -c \"sleep 20 & echo \$! > ${pidFile.absolutePath}; wait\"")
            } catch (e: Throwable) {
                thrown = e
                interrupted = Thread.currentThread().isInterrupted
            }
        }
        while (!pidFile.readText().endsWith("\n")) Thread.sleep(10)

        runner.interrupt()
        runner.join(5000)

        assertInstanceOf(InterruptedException::class.java, thrown)
        assertTrue(interrupted)
        val child = ProcessHandle.of(pidFile.readText().trim().toLong())
        if (child.isPresent) child.get().onExit().get(5, TimeUnit.SECONDS)
    }
}
