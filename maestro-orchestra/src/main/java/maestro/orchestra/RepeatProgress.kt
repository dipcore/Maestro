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
 * Why: the live count of completed iterations is tracked per-command in [Orchestra.CommandMetadata],
 * but that data is bound to an [Orchestra] instance and not reachable from a JVM shutdown hook.
 * A shutdown hook is the only place we can react to Ctrl-C, so the count has to live somewhere
 * the hook can read. Each `repeat` registers a tracker on entry, updates it after each iteration,
 * and unregisters on normal exit; whatever remains when the JVM is going down is what was
 * interrupted.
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
    private val hookInstalled = AtomicLong(0)

    fun register(label: String, target: Int?): Entry {
        installHookIfNeeded()
        val entry = Entry(id = nextId.incrementAndGet(), label = label, target = target)
        active[entry.id] = entry
        return entry
    }

    /**
     * Emit `MAESTRO_ITERATIONS=<n>` for [entry] exactly once, then remove it from the registry.
     * Safe to call from both the normal `finally` path and the shutdown hook concurrently —
     * [Entry.reported] guarantees only one emission wins the race.
     */
    fun reportAndComplete(entry: Entry) {
        if (entry.reported.compareAndSet(false, true)) {
            System.err.println("MAESTRO_ITERATIONS=${entry.counter.get()}")
        }
        active.remove(entry.id)
    }

    fun complete(entry: Entry) {
        active.remove(entry.id)
    }

    /**
     * Snapshot of currently-active entries. Used by the shutdown hook and by tests.
     */
    fun snapshot(): List<Entry> = active.values.sortedBy { it.id }

    /**
     * Build the summary line(s) for the given entries. Returns empty string when there are no
     * active entries, so callers can `if (s.isNotEmpty()) print(s)`.
     *
     * Format per entry: `MAESTRO_ITERATIONS=<n>`
     * When multiple flagged repeats are active simultaneously, one line is emitted per entry.
     */
    fun buildSummary(entries: List<Entry> = snapshot()): String {
        if (entries.isEmpty()) return ""
        return entries.joinToString(separator = "\n") { entry ->
            "MAESTRO_ITERATIONS=${entry.counter.get()}"
        }
    }

    private fun installHookIfNeeded() {
        if (hookInstalled.compareAndSet(0, 1)) {
            try {
                Runtime.getRuntime().addShutdownHook(Thread(::onShutdown, "maestro-repeat-progress"))
            } catch (ignored: Throwable) {
                // Adding a shutdown hook can fail if the JVM is already shutting down; harmless.
            }
        }
    }

    private fun onShutdown() {
        try {
            for (entry in snapshot()) {
                if (entry.reported.compareAndSet(false, true)) {
                    System.err.println("MAESTRO_ITERATIONS=${entry.counter.get()}")
                }
            }
        } catch (ignored: Throwable) {
            // Must not throw from a shutdown hook.
        }
    }

    /**
     * Test-only: wipe the registry so tests don't see leakage from other tests in the same JVM.
     */
    fun resetForTesting() {
        active.clear()
    }
}
