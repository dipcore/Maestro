package maestro.cli.session

import maestro.device.Platform
import org.slf4j.LoggerFactory
import java.nio.file.Path

/** One-time decision on whether the device's driver is shared and on which port. A null [port] means driver default. */
internal class DriverHostPortChoice(
    val port: Int?,
    val isShared: Boolean,
    private val lockedIn: Path? = null,
) {

    /** Frees the port lock, if this choice took one. */
    fun release() {
        if (port != null && lockedIn != null) DriverHostPortLock.release(port, lockedIn)
    }
}

internal fun chooseDriverHostPort(
    sessions: SessionStore,
    session: SessionStore.Session,
    isTestRun: Boolean,
    reusesRunner: Boolean,
    locksDir: Path,
    ports: IntRange,
): DriverHostPortChoice {
    val others = sessions.activeSessionsOnDevice(session)
    val shared = others.isNotEmpty()
    // On iOS only `test` uses the range, other commands expect a runner on the driver default port
    val usesDefault = session.platform == Platform.WEB || (session.platform == Platform.IOS && !isTestRun)
    if (shared || usesDefault) {
        return DriverHostPortChoice(others.firstNotNullOfOrNull { it.driverHostPort }, shared)
    }
    val port = DriverHostPortLock.acquire(ports, sessions.activeDriverPorts(), reusesRunner, locksDir)
        ?: error("No available driver host ports in $ports")
    return DriverHostPortChoice(port, shared, locksDir)
}

/** With "--host" no listed device is known. Without a port it is the serial [discover] finds, or unknown. */
internal fun sessionDeviceId(
    listedId: String?,
    host: String?,
    port: Int?,
    deviceId: String?,
    discover: (String) -> String?,
): String? {
    if (listedId != null || host == null) return listedId ?: deviceId
    return if (port != null) "$host:$port" else discover(host)
}

/** Chooses the port and records the session in one step, so two processes cannot both open the driver. */
internal fun registerSession(
    sessions: SessionStore,
    session: SessionStore.Session,
    requestedPort: Int?,
    isTestRun: Boolean,
    reusesRunner: Boolean,
    locksDir: Path,
    ports: IntRange,
): Pair<DriverHostPortChoice, SessionStore.Session> = sessions.atomically {
    val choice = chooseDriverHostPort(sessions, session, isTestRun, reusesRunner, locksDir, ports)
    val record = session.copy(driverHostPort = requestedPort ?: choice.port)
    runCatching { sessions.heartbeat(record) }
        .onFailure { LoggerFactory.getLogger(SessionStore::class.java).error("Failed to record session", it) }
    choice to record
}
