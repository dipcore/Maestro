package maestro.drivers

import dadb.AdbShellResponse
import dadb.AdbShellStream
import dadb.Dadb
import maestro.MaestroException
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Timings of the Android reconnect logic. Injectable so that tests run fast. */
internal data class LinkTimeouts(
    /** Total time allowed for one outage, whatever the number of attempts and nested calls. */
    val outageMs: Long = 600_000,
    /** Rebuild time granted when the device shows up again after its outage budget ran out. */
    val graceMs: Long = 60_000,
    /** Regular gRPC deadline, also the longest a single rebuild step may take. */
    val callMs: Long = 120_000,
    /** An unanswered call is checked against the device this often, and dropped once the driver is gone. */
    val watchMs: Long = 10_000,
    val deviceInfoMs: Long = 5_000,
    val slowDeviceInfoMs: Long = 30_000,
    val probeMs: Long = 10_000,
    /** A link that was silent for this long is probed before it is used. */
    val idleMs: Long = 5_000,
    val pollMs: Long = 2_000,
    val servingMs: Long = 60_000,
    val servingProbeMs: Long = 3_000,
    val rebootPollMs: Long = 1_000,
    val adbConnectIntervalMs: Long = 15_000,
    /** Longest any single step may hold up close(), which runs on Ctrl-C. */
    val closeMs: Long = 5_000,
)

/**
 * What we know about the adb link to one device: bounded access to dadb, which has no read timeout,
 * and the time budget of the current outage.
 */
internal class DeviceLink(private val dadb: Dadb) {

    @Volatile var timeouts = LinkTimeouts()
    var adbConnect: (String) -> Unit = ::runAdbConnect

    @Volatile private var outageEndsAt: Long? = null
    @Volatile private var outageLimitMs = 0L
    @Volatile private var lastContactAt: Long? = null
    private var lastAdbConnectAt: Long? = null

    // A stuck dadb call cannot be interrupted, so its thread is abandoned. The cap stops a pile-up.
    private val executor = ThreadPoolExecutor(0, MAX_THREADS, 10, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "maestro-device-link").apply { isDaemon = true }
    }

    val isSuspect: Boolean
        get() = outageEndsAt != null || lastContactAt.let { it == null || now() - it > timeouts.idleMs }

    val isExhausted: Boolean
        get() = outageEndsAt != null && remainingMs() <= 0

    /** Time left in the current outage. */
    fun remainingMs(): Long = outageEndsAt?.let { it - now() } ?: timeouts.outageMs

    /** The device answered, so any outage is over. */
    fun onContact() {
        outageEndsAt = null
        lastContactAt = now()
    }

    /** Forgets the outage without having heard from the device, so the next call probes it. */
    fun endOutage() {
        outageEndsAt = null
        lastContactAt = null
    }

    fun startOutage(limitMs: Long) {
        outageLimitMs = limitMs
        outageEndsAt = now() + limitMs
    }

    /** Joins the current outage or starts one. Once it is used up, fails fast unless the device is back. */
    fun joinOutage() {
        if (outageEndsAt == null) {
            startOutage(timeouts.outageMs)
        } else if (isExhausted) {
            if (!isReady()) throw outageError()
            startOutage(timeouts.graceMs)
        }
    }

    fun outageError(cause: Throwable? = null) = MaestroException.DriverTimeout(
        "Android driver unreachable: the device was not usable again within ${outageLimitMs / 1000}s",
        cause = cause,
    )

    /**
     * Boot completed, package service and window service up. A resumed activity is not required: a
     * box in standby has none. No `uiautomator dump` either, it conflicts with our own driver.
     */
    fun isReady(): Boolean =
        probe("getprop sys.boot_completed") == "1" &&
            probe("pm path android")?.contains("package:") == true &&
            probe("service check window")?.endsWith(": found") == true

    fun isAnswering(): Boolean = probe("true") != null

    /** Trimmed output of a short [command], or null when the device does not answer. */
    fun probe(command: String): String? = try {
        shell(command, timeouts.probeMs).output.trim()
    } catch (e: IOException) {
        null
    }

    /** Like [Dadb.shell], but gives up after [timeoutMs] unless [keepWaiting] says the device is alive. */
    fun shell(command: String, timeoutMs: Long, keepWaiting: () -> Boolean = { false }): AdbShellResponse {
        val stream = AtomicReference<AdbShellStream?>()
        val abandoned = AtomicBoolean()
        return bounded(timeoutMs, keepWaiting, onAbandon = { abandoned.set(true); stream.get()?.close() }) {
            dadb.openShell(command).use {
                stream.set(it)
                if (abandoned.get()) throw IOException("Abandoned: $command")
                it.readAll()
            }
        }
    }

    /** Runs [block] on a helper thread and throws an [IOException] when it takes longer than [timeoutMs]. */
    fun <T> bounded(
        timeoutMs: Long,
        keepWaiting: () -> Boolean = { false },
        onAbandon: () -> Unit = {},
        block: () -> T,
    ): T {
        val future = try {
            executor.submit(Callable(block))
        } catch (e: RejectedExecutionException) {
            throw IOException("Too many device calls are stuck", e)
        }
        try {
            while (true) {
                try {
                    return future.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    if (!keepWaiting()) throw IOException("No answer from the device within ${timeoutMs}ms", e)
                }
            }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } finally {
            if (!future.isDone) {
                future.cancel(true)
                // Closing a stream writes to a direct connection, so it can get stuck as well
                runCatching { executor.execute { runCatching(onAbandon) } }
            }
        }
    }

    /** Drops a dead direct connection and asks the adb server to dial a network device again. */
    fun revive() {
        // Without this a direct (--host/--port) dadb keeps using its dead socket. No-op via the adb server.
        try {
            bounded(timeouts.probeMs) { dadb.close() }
        } catch (e: IOException) {
            LOGGER.debug("Could not close the adb connection: ${e.message}")
        }

        val name = dadb.toString()
        if (!NETWORK_DEVICE.matches(name) || dadb.javaClass.name == "dadb.DadbImpl") return
        if (lastAdbConnectAt.let { it != null && now() - it < timeouts.adbConnectIntervalMs }) return
        adbConnect(name)
        lastAdbConnectAt = now()
    }

    fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    /** True when [e] proves that the command never reached the device, so sending it again is safe. */
    fun neverSent(e: Exception): Boolean = generateSequence<Throwable>(e) { it.cause }.any {
        it is ConnectException || it.message?.startsWith("Command failed (host:transport") == true
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun runAdbConnect(device: String) {
        val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        val candidates = listOfNotNull("adb", sdk?.let { File(it, "platform-tools/adb").path })
        for (adb in candidates) {
            val process = try {
                // Dadb.list() always uses the server on 5037
                ProcessBuilder(adb, "-P", "5037", "connect", device)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (e: IOException) {
                continue
            }
            try {
                process.waitFor(ADB_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } finally {
                process.destroyForcibly()
            }
            return
        }
        LOGGER.warn("adb not found, cannot run adb connect $device")
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger(DeviceLink::class.java)
        private val NETWORK_DEVICE = Regex("""\S+:\d+""")
        private const val MAX_THREADS = 8
        private const val ADB_CONNECT_TIMEOUT_MS = 10_000L
    }
}

/**
 * Hides the "Command failed (tcp:7001): closed" that a dadb forwarder thread throws when the device
 * goes away. Nothing can catch it there, and the driver recovers on its own.
 */
internal class DeadForwarderHandler(
    private val previous: Thread.UncaughtExceptionHandler?,
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        val isForwarderNoise = throwable is IOException &&
            MESSAGE.matches(throwable.message.orEmpty()) &&
            throwable.stackTrace.any { it.className.startsWith("dadb.forwarding") }
        when {
            isForwarderNoise -> LOGGER.debug("Ignoring dead dadb forwarder on ${thread.name}: ${throwable.message}")
            previous != null -> previous.uncaughtException(thread, throwable)
            else -> {
                // What the JVM does when there is no default handler
                System.err.print("Exception in thread \"${thread.name}\" ")
                throwable.printStackTrace()
            }
        }
    }

    private companion object {
        val LOGGER = LoggerFactory.getLogger(DeadForwarderHandler::class.java)
        val MESSAGE = Regex("""Command failed \(tcp:\d+\): closed""")
    }
}
