package maestro.cli.session

import maestro.cli.db.KeyValueStore
import maestro.device.Platform
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

class SessionStore(private val keyValueStore: KeyValueStore) {

    data class Session(
        val id: String,
        val platform: Platform,
        val deviceId: String?,
        val driverHostPort: Int?,
    )

    /** Keeps other processes off the store, so a session can be chosen and recorded in one step. */
    fun <T> atomically(block: () -> T): T = keyValueStore.locked(block)

    fun heartbeat(session: Session) {
        keyValueStore.locked {
            keyValueStore.set(
                key = key(session),
                value = System.currentTimeMillis().toString(),
            )

            pruneInactiveSessions()
        }
    }

    private fun pruneInactiveSessions() {
        keyValueStore.keys()
            .forEach { key ->
                val lastHeartbeat = keyValueStore.get(key)?.toLongOrNull()
                if (lastHeartbeat != null && System.currentTimeMillis() - lastHeartbeat >= TimeUnit.SECONDS.toMillis(21)) {
                    keyValueStore.delete(key)
                }
            }
    }

    fun delete(session: Session) {
        keyValueStore.locked {
            keyValueStore.delete(key(session))
        }
    }

    /** True when another active session uses the same device as [session]. */
    fun hasActiveSessions(session: Session): Boolean =
        keyValueStore.locked {
            activeSessionsOnDevice(session).isNotEmpty()
        }

    fun activeDriverPorts(): Set<Int> =
        keyValueStore.locked {
            activeSessions().mapNotNull { it.driverHostPort }.toSet()
        }

    /** Other active sessions on the same device. An unknown device id on either side matches the whole platform. */
    fun activeSessionsOnDevice(session: Session): List<Session> =
        keyValueStore.locked {
            activeSessions().filter {
                it.id != session.id &&
                    it.platform == session.platform &&
                    (it.deviceId == null || session.deviceId == null || it.deviceId == session.deviceId)
            }
        }

    private fun activeSessions(): List<Session> =
        keyValueStore
            .keys()
            .filter { key ->
                val lastHeartbeat = keyValueStore.get(key)?.toLongOrNull()
                lastHeartbeat != null && System.currentTimeMillis() - lastHeartbeat < TimeUnit.SECONDS.toMillis(21)
            }
            .mapNotNull(::parse)

    private fun key(session: Session): String = with(session) {
        "$platform|${deviceId.orEmpty()}|${driverHostPort ?: ""}|$id"
    }

    // Older CLI versions write "<platform>_<id>", with no device or port
    private fun parse(key: String): Session? {
        val parts = key.split("|")
        val platformName = if (parts.size == 4) parts[0] else key.substringBefore("_")
        val platform = Platform.values().find { it.name == platformName } ?: return null
        if (parts.size != 4) return Session(key.substringAfter("_"), platform, null, null)
        return Session(parts[3], platform, parts[1].ifEmpty { null }, parts[2].toIntOrNull())
    }

    companion object {
        val default by lazy {
            SessionStore(
                KeyValueStore(
                    dbFile = Paths
                        .get(System.getProperty("user.home"), ".maestro", "sessions")
                        .toFile()
                        .also { it.parentFile.mkdirs() }
                )
            )
        }
    }
}
