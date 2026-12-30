/*
 *
 *  Copyright (c) 2022 mobile.dev inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *
 */

package maestro.cli.session

import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.ServerSocket
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Reserves driver host ports across `maestro` processes with OS file locks held until the process exits.
 * Lock files are never deleted, since that would let two processes lock different files for one port.
 */
object DriverHostPortLock {

    private val logger = LoggerFactory.getLogger(DriverHostPortLock::class.java)

    // One channel per file: closing a second channel can drop the JVM's lock. Null when locking is unavailable.
    private val held = mutableMapOf<Path, FileChannel?>()

    /**
     * Reserves the first port of [range] if possible, otherwise a random other one. Returns null if all are taken.
     * With [preferredMayBeBusy] the first port is accepted even if a driver already listens on it.
     */
    fun acquire(
        range: IntRange,
        excluded: Set<Int> = emptySet(),
        preferredMayBeBusy: Boolean = false,
        locksDir: Path,
    ): Int? {
        val candidates = listOf(range.first) + range.drop(1).shuffled()
        return candidates.firstOrNull { port ->
            if (port in excluded || !tryAcquire(port, locksDir)) return@firstOrNull false
            val usable = (preferredMayBeBusy && port == range.first) || isBindable(port)
            if (!usable) release(port, locksDir)
            usable
        }
    }

    /** Locks [port] for this process. Falls back to an in-process reservation if [locksDir] is unusable. */
    @Synchronized
    fun tryAcquire(port: Int, locksDir: Path): Boolean {
        val lockFile = lockFile(port, locksDir)
        if (lockFile in held) return false

        var channel: FileChannel? = null
        try {
            Files.createDirectories(locksDir)
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            if (channel.tryLock() == null) {
                channel.close()
                return false
            }
        } catch (ignored: OverlappingFileLockException) {
            channel?.close()
            return false
        } catch (e: IOException) {
            channel?.close()
            channel = null
            logger.warn("Cannot lock $lockFile, only checking that port $port is free: $e")
        }
        held[lockFile] = channel
        return true
    }

    @Synchronized
    fun release(port: Int, locksDir: Path) {
        held.remove(lockFile(port, locksDir))?.close()
    }

    private fun lockFile(port: Int, locksDir: Path): Path = locksDir.resolve("port-$port.lock").toAbsolutePath()

    private fun isBindable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { /* probe close */ }
            true
        } catch (ignored: Exception) {
            false
        }
    }
}
