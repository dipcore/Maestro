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

package maestro.utils

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

object CommandLine {

    private const val DRAIN_GRACE_MS = 1000L

    data class Result(val exitCode: Int, val stdout: String, val stderr: String)

    /**
     * Runs a program (no shell is involved) with optional arguments, working directory, environment,
     * and timeout. Stdin is closed. A background grandchild holding the output open is not waited for.
     *
     * @param command The command to run, as a string or list of arguments.
     * @param args Optional list of arguments (if command is a program name).
     * @param workingDirectory The working directory for the command, or null for current.
     * @param environment Environment variables to set, or null for default.
     * @param timeout Timeout in milliseconds, or null for no timeout.
     * @return The exit code and captured output.
     * @throws TimeoutException If the process times out. Its descendants are killed too.
     * @throws InterruptedException If interrupted. The process tree is killed and the flag stays set.
     * @throws Exception If the process fails to start.
     */
    fun runCommand(
        command: String,
        args: List<String>? = null,
        workingDirectory: String? = null,
        environment: Map<String, String>? = null,
        timeout: Long? = null,
    ): Result {
        val commandList =
            when {
                args != null -> parseCommand(command) + args
                else -> parseCommand(command)
            }
        val commandString = commandList.joinToString(" ")
        val processBuilder =
            ProcessBuilder(commandList).apply {
                workingDirectory?.let { directory(File(it)) }
                environment?.let { environment().putAll(it) }
                redirectErrorStream(false)
            }
        val process =
            try {
                processBuilder.start()
            } catch (e: Exception) {
                throw Exception("Failed to start command: $commandString", e)
            }
        val deadline = timeout?.let { System.currentTimeMillis() + it }

        try {
            process.outputStream.close()
            val stdout = StreamDrain(process.inputStream)
            val stderr = StreamDrain(process.errorStream)

            if (timeout != null) {
                if (!process.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                    destroyTree(process)
                    throw TimeoutException("Command '$commandString' timed out after $timeout ms")
                }
            } else {
                process.waitFor()
            }

            val remaining = deadline?.let { it - System.currentTimeMillis() } ?: DRAIN_GRACE_MS
            val drainDeadline = System.currentTimeMillis() + remaining.coerceIn(100L, DRAIN_GRACE_MS)

            return Result(process.exitValue(), stdout.await(drainDeadline), stderr.await(drainDeadline))
        } catch (e: InterruptedException) {
            destroyTree(process)
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun destroyTree(process: Process) {
        // Snapshot first: children are re-parented once the parent dies.
        val descendants = process.descendants().toList()
        // Via the handle, as Process.destroyForcibly blocks while a stream is being read.
        process.toHandle().destroyForcibly()
        descendants.forEach { it.destroyForcibly() }
    }

    /** Reads [stream] on a daemon thread, discarding whatever arrives after [await]. */
    private class StreamDrain(stream: InputStream) {
        private val buffer = ByteArrayOutputStream()

        @Volatile private var done = false

        private val reader = thread(isDaemon = true) {
            val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
            runCatching {
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    if (!done) buffer.write(chunk, 0, read)
                }
            }
        }

        fun await(deadline: Long): String {
            reader.join((deadline - System.currentTimeMillis()).coerceAtLeast(1L))
            done = true
            return buffer.toByteArray().decodeToString()
        }
    }

    /**
     * Parses a command string into a list of arguments, handling quotes and escapes. A backslash
     * only escapes a quote, backslash or whitespace, and is literal inside single quotes.
     */
    fun parseCommand(cmd: String?): List<String> {
        val line = cmd?.trim().orEmpty()
        if (line.isEmpty()) return emptyList()

        val args = mutableListOf<String>()
        val current = StringBuilder()
        var inSingleQuote = false
        var inDoubleQuote = false
        var escape = false
        var hasArgument = false

        line.forEach { c ->
            if (escape) {
                escape = false
                if (c != '"' && c != '\'' && c != '\\' && !c.isWhitespace()) current.append('\\')
                current.append(c)
                return@forEach
            }
            when {
                c == '\\' && !inSingleQuote -> {
                    escape = true
                    hasArgument = true
                }
                c == '"' && !inSingleQuote -> {
                    inDoubleQuote = !inDoubleQuote
                    hasArgument = true
                }
                c == '\'' && !inDoubleQuote -> {
                    inSingleQuote = !inSingleQuote
                    hasArgument = true
                }
                c.isWhitespace() && !inSingleQuote && !inDoubleQuote -> {
                    if (hasArgument) {
                        args += current.toString()
                        current.clear()
                        hasArgument = false
                    }
                }
                else -> {
                    current.append(c)
                    hasArgument = true
                }
            }
        }
        if (escape) current.append('\\')
        if (hasArgument) {
            args += current.toString()
        }
        return args
    }

    /** Normalizes newlines and trims surrounding whitespace of command output. */
    fun normalizeCommandLineOutput(output: String): String {
        return output.replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
    }
}
