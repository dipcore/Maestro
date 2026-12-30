package maestro.cli.db

import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class KeyValueStore(private val dbFile: File) {
    // A separate file, because the database itself is replaced on every write
    private val lockFile = File(dbFile.absolutePath + ".lock")
    private val lock = locks.computeIfAbsent(lockFile.absolutePath) { ReentrantLock() }

    init {
        dbFile.createNewFile()
    }

    fun get(key: String): String? = locked { getCurrentDB()[key] }

    fun set(key: String, value: String): Unit = locked {
        val db = getCurrentDB()
        db[key] = value
        commit(db)
    }

    fun delete(key: String): Unit = locked {
        val db = getCurrentDB()
        db.remove(key)
        commit(db)
    }

    fun keys(): List<String> = locked { getCurrentDB().keys.toList() }

    /** Runs [block] while other threads and processes are kept off the store. Reentrant. */
    fun <T> locked(block: () -> T): T = lock.withLock {
        val channel = if (lock.holdCount == 1) lockAcrossProcesses() else null
        try {
            block()
        } finally {
            channel?.close()
        }
    }

    /** Null when the file cannot be locked in time, in which case the store is used unlocked. */
    private fun lockAcrossProcesses(): FileChannel? {
        var channel: FileChannel? = null
        return try {
            channel = FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCK_TIMEOUT_SECONDS)
            while (channel.tryLock() == null) {
                if (System.nanoTime() > deadline) throw IOException("Timed out")
                Thread.sleep(10)
            }
            channel
        } catch (e: Exception) {
            channel?.close()
            if (e is InterruptedException) throw e
            logger.warn("Cannot lock $lockFile: $e")
            null
        }
    }

    private fun getCurrentDB(): MutableMap<String, String> {
        if (!dbFile.exists()) return mutableMapOf()
        return dbFile
            .readLines()
            .mapNotNull { line ->
                val parts = line.split("=", limit = 2)
                if (parts.size == 2) parts[0] to parts[1] else null
            }
            .toMap()
            .toMutableMap()
    }

    private fun commit(db: MutableMap<String, String>) {
        val content = db.map { (key, value) -> "$key=$value" }
            .joinToString("\n")
        var temp: Path? = null
        try {
            temp = Files.createTempFile(dbFile.absoluteFile.parentFile.toPath(), dbFile.name, ".tmp")
            Files.writeString(temp, content)
            Files.move(temp, dbFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            logger.warn("Cannot replace $dbFile, writing it in place: $e")
            dbFile.writeText(content)
        } finally {
            temp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private companion object {
        const val LOCK_TIMEOUT_SECONDS = 5L
        val logger = LoggerFactory.getLogger(KeyValueStore::class.java)

        // Shared by every store on the same file, as the JVM refuses a second file lock
        val locks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
