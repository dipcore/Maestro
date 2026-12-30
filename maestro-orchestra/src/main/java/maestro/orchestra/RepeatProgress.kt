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

package maestro.orchestra

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-global registry of active `repeat` blocks across all running Orchestra instances.
 *
 * Why: a JVM shutdown hook is the only place we can react to Ctrl-C, and it cannot reach
 * [Orchestra.CommandMetadata], which is bound to an [Orchestra] instance and whose `numberOfRuns`
 * is the iteration in progress for tracked repeats. Each `repeat` registers a tracker on entry,
 * sets its completed count after each iteration, and unregisters on normal exit. Whatever remains
 * when the JVM is going down is what was interrupted.
 *
 * Each entry stays cheap (a few fields + an AtomicLong), and the registry is concurrent-safe
 * so multiple flows (e.g. studio + test) running in the same JVM don't trip over each other.
 */
object RepeatProgress {

    data class Entry(
        val id: Long,
        val label: String,
        val target: Int?,
        val counter: AtomicLong = AtomicLong(0),
        val reported: AtomicBoolean = AtomicBoolean(false),
    )

    private val nextId = AtomicLong(0)
    private val active = ConcurrentHashMap<Long, Entry>()
    private val hookInstalled = AtomicBoolean(false)

    fun register(label: String, target: Int?): Entry {
        installHookIfNeeded()
        val entry = Entry(id = nextId.incrementAndGet(), label = label, target = target)
        active[entry.id] = entry
        return entry
    }

    /**
     * Emit `MAESTRO_ITERATIONS=<completed iterations>` for [entry] exactly once, then remove it.
     * Synchronized with [reportActive] so that the shutdown hook cannot interleave with it.
     */
    @Synchronized
    fun reportAndComplete(entry: Entry) {
        report(entry)
        active.remove(entry.id)
    }

    /**
     * Report every still-active entry, innermost first, so that `tail -1` reads the outermost one.
     * This is what the shutdown hook runs on Ctrl-C.
     */
    @Synchronized
    fun reportActive() {
        try {
            active.values.sortedByDescending { it.id }.forEach(::report)
        } catch (ignored: Throwable) {
            // Must not throw from a shutdown hook.
        }
    }

    private fun report(entry: Entry) {
        if (entry.reported.compareAndSet(false, true)) {
            System.err.println("MAESTRO_ITERATIONS=${entry.counter.get()}")
        }
    }

    private fun installHookIfNeeded() {
        if (hookInstalled.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(Thread(::reportActive, "maestro-repeat-progress"))
            } catch (ignored: Throwable) {
                // Adding a shutdown hook can fail if the JVM is already shutting down; harmless.
            }
        }
    }

    /**
     * Test-only: wipe the registry so tests don't see leakage from other tests in the same JVM.
     */
    fun resetForTesting() {
        active.clear()
    }
}
