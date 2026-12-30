package maestro.cli.session

import maestro.cli.db.KeyValueStore
import maestro.cli.db.runTogether
import maestro.device.Platform
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SessionStoreTest {

    @TempDir
    lateinit var dir: Path

    private val ports = 27101..27120

    private val sessions by lazy { SessionStore(KeyValueStore(dir.resolve("sessions").toFile())) }

    private fun session(id: String, deviceId: String?, port: Int? = null, platform: Platform = Platform.ANDROID) =
        SessionStore.Session(id, platform, deviceId, port)

    private fun choose(session: SessionStore.Session, isTestRun: Boolean = true) =
        chooseDriverHostPort(sessions, session, isTestRun, reusesRunner = false, locksDir = dir, ports = ports)

    private fun choosePort(session: SessionStore.Session, isTestRun: Boolean = true): Int? =
        choose(session, isTestRun).also { it.release() }.port

    @Test
    fun `a session on another device is not shared`() {
        sessions.heartbeat(session("a", "192.168.1.10:5555"))

        assertFalse(sessions.hasActiveSessions(session("b", "192.168.1.11:5555")))
    }

    @Test
    fun `a session on the same device is shared until it is deleted`() {
        val first = session("a", "emulator-5554")
        sessions.heartbeat(first)
        val second = session("b", "emulator-5554")

        assertTrue(sessions.hasActiveSessions(second))
        sessions.delete(first)
        assertFalse(sessions.hasActiveSessions(second))
    }

    @Test
    fun `an unknown device id shares any session of the platform`() {
        sessions.heartbeat(session("a", "emulator-5554"))

        assertTrue(sessions.hasActiveSessions(session("b", null)))
        assertFalse(sessions.hasActiveSessions(session("c", null, platform = Platform.IOS)))
    }

    @Test
    fun `the port of the active session on the device is reused`() {
        sessions.heartbeat(session("a", "emulator-5554", port = 27110))

        assertEquals(27110, choosePort(session("b", "emulator-5554")))
    }

    @Test
    fun `a new device gets the first port not used by an active session`() {
        assertEquals(27101, choosePort(session("a", "emulator-5554")))

        sessions.heartbeat(session("a", "emulator-5554", port = 27101))

        val other = choosePort(session("b", "emulator-5556"))!!
        assertTrue(other in ports && other != 27101, "got $other")
    }

    @Test
    fun `on iOS only a test run takes a port from the range`() {
        assertNull(choosePort(session("a", "simulator", platform = Platform.IOS), isTestRun = false))
        assertEquals(27101, choosePort(session("b", "simulator", platform = Platform.IOS)))
        assertEquals(27101, choosePort(session("c", "emulator-5554"), isTestRun = false))
    }

    @Test
    fun `a session appearing after the choice does not turn it into a shared one`() {
        val choice = choose(session("a", "emulator-5554"))
        sessions.heartbeat(session("b", "emulator-5554"))

        assertFalse(choice.isShared)
        DriverHostPortLock.release(choice.port!!, dir)
    }

    @Test
    fun `releasing a choice frees only a port it locked`() {
        val own = choose(session("a", "emulator-5554"))
        sessions.heartbeat(session("a", "emulator-5554", port = own.port))
        choose(session("b", "emulator-5554")).release()
        assertFalse(DriverHostPortLock.tryAcquire(own.port!!, dir))

        own.release()
        assertTrue(DriverHostPortLock.tryAcquire(own.port!!, dir))
        DriverHostPortLock.release(own.port!!, dir)
    }

    @Test
    fun `a session through a host is not shared with another device`() {
        sessions.heartbeat(session("a", "192.168.1.10:5555"))

        val other = sessionDeviceId(listedId = null, host = "192.168.1.11", port = 5555, deviceId = null) { null }
        val same = sessionDeviceId(listedId = null, host = "192.168.1.10", port = 5555, deviceId = "ignored") { null }

        assertFalse(sessions.hasActiveSessions(session("b", other)))
        assertTrue(sessions.hasActiveSessions(session("c", same)))
    }

    // What dadb would open on each host, whatever "--device" says
    private fun hostId(host: String, discovered: String?) =
        sessionDeviceId(listedId = null, host = host, port = null, deviceId = "ignored") { discovered }

    @Test
    fun `a host with no port takes the serial of the device discovered there`() {
        sessions.heartbeat(session("a", "emulator-5554"))

        assertEquals("emulator-5554", hostId("localhost", "emulator-5554"))
        assertTrue(sessions.hasActiveSessions(session("b", hostId("localhost", "emulator-5554"))))
        assertNull(hostId("localhost", null))
    }

    @Test
    fun `two hosts with no port are separate devices`() {
        sessions.heartbeat(session("a", hostId("192.168.1.10", "192.168.1.10:5555")))

        assertFalse(sessions.hasActiveSessions(session("b", hostId("192.168.1.11", "192.168.1.11:5555"))))
    }

    @Test
    fun `processes registering on one device at once leave a single opener`() {
        sessions

        val results = runTogether(SessionRegistrar::class.java, 6) { listOf(dir.toString(), "p$it") }

        assertEquals(1, results.count { it == "opens" }, results.toString())
        assertEquals(5, results.count { it == "shares 27101" }, results.toString())
    }
}

object SessionRegistrar {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = Path.of(args[0])
        val sessions = SessionStore(KeyValueStore(dir.resolve("sessions").toFile()))
        val session = SessionStore.Session(args[1], Platform.ANDROID, "emulator-5554", null)
        println("ready")
        readln()
        val (choice, record) = registerSession(
            sessions, session, requestedPort = null, isTestRun = true,
            reusesRunner = false, locksDir = dir, ports = 27101..27120,
        )
        println(if (choice.isShared) "shares ${record.driverHostPort}" else "opens")
        // Holds the port lock until the test has read every result
        System.`in`.read()
    }
}
