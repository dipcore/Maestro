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

package maestro.cli.runner.resultview

import io.ktor.util.encodeBase64
import maestro.device.Device
import maestro.device.Platform
import maestro.cli.runner.CommandState
import maestro.cli.runner.CommandStatus
import maestro.orchestra.AssertWithAICommand
import maestro.orchestra.ElementSelector
import maestro.orchestra.LaunchAppCommand
import maestro.orchestra.MaestroCommand
import maestro.orchestra.RepeatCommand
import maestro.orchestra.TapOnElementCommand
import maestro.orchestra.TapOnPointV2Command
import maestro.utils.Insight
import maestro.utils.chunkStringByWordCount
import org.fusesource.jansi.Ansi
import org.fusesource.jansi.AnsiConsole
import org.fusesource.jansi.internal.CLibrary
import sun.misc.Signal
import java.io.PrintStream
import kotlin.system.exitProcess

class AnsiResultView(
    private val prompt: String? = null,
    private val printCommandLogs: Boolean = true,
    private val useEmojis: Boolean = true,
    // Whether we are attached to an interactive terminal. When false, fall back to append-only
    // output (no cursor control codes). Based on stdout, so a redirected stdin does not matter.
    private val isInteractive: Boolean = isTerminal(CLibrary.STDOUT_FILENO),
    stderrIsTerminal: Boolean = isTerminal(CLibrary.STDERR_FILENO),
) : ResultView {

    private val startTimestamp = System.currentTimeMillis()

    private val frames = mutableListOf<Frame>()

    // Number of physical terminal rows occupied by the last printed frame.
    // Null means no frame has been printed yet.
    private var previousFrameRows: Int? = null

    private var cursorHidden = false

    private var lastFrame = ""

    // Set on shutdown and Ctrl+C so renderFrame stops emitting cursor-control codes
    // afterwards, otherwise an in-flight repaint racing with the
    // signal handler would re-hide the cursor we just restored.
    @Volatile private var shuttingDown = false

    init {
        if (isInteractive) {
            // Restore the cursor on every exit path. The shutdown hook covers normal exit
            // and SIGTERM; the SIGINT handler below handles Ctrl+C synchronously so we
            // beat any in-flight renderFrame to the last byte on the wire.
            Runtime.getRuntime().addShutdownHook(Thread(::onShutdown))
            runCatching {
                Signal.handle(Signal("INT")) {
                    onShutdown()
                    exitProcess(130)
                }
            }
            if (stderrIsTerminal) routeMarkers(this)
        }
    }

    internal fun onShutdown() {
        shuttingDown = true
        synchronized(this) { showCursor() }
    }

    /** Writes a stderr line above the live frame, so the next redraw does not leave stale rows. */
    @Synchronized
    private fun printAboveFrame(printLine: () -> Unit) {
        val rows = previousFrameRows
        if (shuttingDown || rows == null) return printLine()

        eraseFrame(rows)
        System.out.flush()
        printLine()
        print(lastFrame)
        System.out.flush()
    }

    override fun setState(state: UiState) {
        when (state) {
            is UiState.Running -> renderRunningState(state)
            is UiState.Error -> renderErrorState(state)
        }
    }

    fun getFrames(): List<Frame> {
        return frames.toList()
    }

    private fun renderErrorState(state: UiState.Error) {
        renderFrame {
            fgRed()
            render(state.message)
            render("\n")
        }
    }

    private fun renderRunningState(state: UiState.Running) = renderFrame {
        state.device?.let {
            render("Running on ${state.device.description}\n")
        }
        render("\n")
        if (state.onFlowStartCommands.isNotEmpty()) {
            render(" ║\n")
            render(" ║  > On Flow Start\n")
            render(" ║\n")
            renderCommands(state.onFlowStartCommands)
        }
        render(" ║\n")
        render(" ║  > Flow: ${state.flowName}\n")
        render(" ║\n")
        renderCommands(state.commands)
        render(" ║\n")
        if (state.onFlowCompleteCommands.isNotEmpty()) {
            render(" ║\n")
            render(" ║  > On Flow Complete\n")
            render(" ║\n")
            renderCommands(state.onFlowCompleteCommands)
        }
        renderPrompt()
    }

    private fun Ansi.renderPrompt() {
        prompt?.let {
            render(" ║\n")
            render(" ║  $prompt\n")
        }
    }

    private fun Ansi.renderCommands(
        commands: List<CommandState>,
        indent: Int = 0,
    ) {
        commands
            .filter { it.command.asCommand()?.visible() ?: true }
            .forEach { renderCommand(it, indent) }
    }

    private fun Ansi.renderCommand(commandState: CommandState, indent: Int) {
        val statusSymbol = status(commandState.status)

        fgDefault()
        renderLineStart(indent)
        render(statusSymbol)
        render(" ".repeat(2))
        render(
            commandState.displayedDescription()
                .replace("(?<!\\\\)\\\$\\{.*?}".toRegex()) { match ->
                    "@|cyan ${match.value}|@"
                }
        )

        if (commandState.status == CommandStatus.SKIPPED) {
            render(" (skipped)")
        } else if (commandState.status == CommandStatus.WARNED) {
            render(" (warned)")
        } else if (commandState.numberOfRuns != null) {
            val repeat = commandState.command.asCommand() as? RepeatCommand
            if (repeat?.trackIterations != true) {
                val timesWord = if (commandState.numberOfRuns == 1) "time" else "times"
                render(" (completed ${commandState.numberOfRuns} $timesWord)")
            }
            // For trackIterations repeats the live "Repeat N/M times" label is in
            // descriptionOverride (set via labeledCommand in metadata) — no extra suffix needed.
        }

        render("\n")

        if (printCommandLogs && commandState.logMessages.isNotEmpty()) {
            printLogMessages(indent, commandState)
        }

        if (commandState.insight.level != Insight.Level.NONE) {
            printInsight(indent, commandState.insight)
        }


        val subCommandsHasNotPending = (commandState.subCommands
            ?.any { subCommand -> subCommand.status != CommandStatus.PENDING } ?: false)
        val onStartHasNotPending = (commandState.subOnStartCommands
            ?.any { subCommand -> subCommand.status != CommandStatus.PENDING } ?: false)
        val onCompleteHasNotPending = (commandState.subOnCompleteCommands
            ?.any { subCommand -> subCommand.status != CommandStatus.PENDING } ?: false)
        val expandSubCommands = commandState.status in setOf(CommandStatus.RUNNING, CommandStatus.FAILED) &&
                (subCommandsHasNotPending || onStartHasNotPending || onCompleteHasNotPending)

        if (expandSubCommands) {
            commandState.subOnStartCommands?.let {
                render(" ║\n")
                render(" ║  > On Flow Start\n")
                render(" ║\n")
                renderCommands(it)
            }

            commandState.subCommands?.let { subCommands ->
                renderCommands(subCommands, indent + 1)
            }

            commandState.subOnCompleteCommands?.let {
                render(" ║\n")
                render(" ║  > On Flow Complete\n")
                render(" ║\n")
                renderCommands(it)
            }
        }
    }

    private fun Ansi.printLogMessages(indent: Int, commandState: CommandState) {
        renderLineStart(indent + 1)
        render("   ")   // Space that a status symbol would normally occupy
        render("@|yellow Log messages:|@\n")

        commandState.logMessages.forEach {
            renderLineStart(indent + 2)
            render("   ")   // Space that a status symbol would normally occupy
            render(it)
            render("\n")
        }
    }

    private fun Ansi.printInsight(indent: Int, insight: Insight) {
        val color = when (insight.level) {
            Insight.Level.WARNING -> "yellow"
            Insight.Level.INFO -> "cyan"
            else -> "default"
        }
        val level = insight.level.toString().lowercase().replaceFirstChar(Char::uppercase)
        renderLineStart(indent + 1)
        render("   ")   // Space that a status symbol would normally occupy
        render("@|$color $level:|@\n")

        insight.message.split("\n").forEach { paragraph ->
            paragraph.chunkStringByWordCount(12).forEach { chunkedMessage ->
                renderLineStart(indent + 2)
                render("   ")   // Space that a status symbol would normally occupy
                render(chunkedMessage)
                render("\n")
            }
        }
    }

    private fun Ansi.renderLineStart(indent: Int) {
        render(" ║    ")
        repeat(indent) {
            render("  ")
        }
    }

    private fun renderFrame(block: Ansi.() -> Any) {
        // Build the rendered frame (with jansi `@|color ...|@` markup expanded into ANSI escapes).
        val rendered = StringBuilder().apply {
            val ansi = Ansi()
            ansi.block()
            append(ansi)
        }.toString()

        // For row counting, work from the visible text only — strip escapes so SGR colors
        // don't inflate the perceived line width and break wrap math.
        val rows = countPhysicalRows(stripAnsiEscapes(rendered))
        renderFrame(rendered, rows)
    }

    @Synchronized
    private fun renderFrame(frame: String, rows: Int) {
        if (shuttingDown) return
        if (!isInteractive) {
            // Non-TTY: append-only. No cursor control codes — keeps CI logs clean.
            print(frame)
            frames.add(createFrame(frame))
            previousFrameRows = rows
            return
        }

        if (!cursorHidden) {
            // ESC[?25l — hide cursor while we own the bottom of the screen.
            print("[?25l")
            cursorHidden = true
        }

        previousFrameRows?.let { eraseFrame(it) }

        print(frame)
        System.out.flush()
        frames.add(createFrame(frame))
        previousFrameRows = rows
        lastFrame = frame
    }

    private fun eraseFrame(rows: Int) {
        // Move cursor up to the start of the previous frame, then erase to end of screen.
        // ESC[<N>A = cursor up N rows; ESC[0J = erase from cursor to end of screen.
        if (rows > 0) print("[${rows}A[0J")
    }

    private fun countPhysicalRows(plain: String): Int {
        // Each logical line (newline-delimited) wraps to ceil(visibleWidth / terminalWidth)
        // physical rows. The last line counts only if it has any content.
        val width = terminalWidth()
        val lines = plain.split('\n')
        var rows = 0
        for ((index, line) in lines.withIndex()) {
            val visibleWidth = visibleWidth(line)
            val wrappedRows = if (visibleWidth == 0) {
                // Blank lines still occupy one row, except a trailing empty segment
                // produced by a final '\n' which leaves the cursor at column 0 of the next row.
                if (index == lines.lastIndex) 0 else 1
            } else {
                (visibleWidth + width - 1) / width
            }
            rows += wrappedRows
        }
        return rows
    }

    private fun terminalWidth(): Int {
        val w = runCatching { AnsiConsole.getTerminalWidth() }.getOrDefault(0)
        return if (w > 0) w else DEFAULT_TERMINAL_WIDTH
    }

    private fun showCursor() {
        // ESC[?25h — restore cursor visibility unconditionally on every exit path.
        // Printing it when the cursor is already visible is a no-op, so we don't
        // need to track whether we ever hid it.
        runCatching { System.out.print("[?25h"); System.out.flush() }
        cursorHidden = false
    }

    private fun createFrame(frame: String): Frame {
        val content = frame.encodeBase64()
        return Frame(System.currentTimeMillis() - startTimestamp, content)
    }

    private fun status(status: CommandStatus): String {
        if (useEmojis) {
            return when (status) {
                CommandStatus.COMPLETED -> "✅ "
                CommandStatus.FAILED -> "❌ "
                CommandStatus.RUNNING -> "⏳ "
                CommandStatus.PENDING -> "\uD83D\uDD32 " // 🔲
                CommandStatus.WARNED -> "⚠️ "
                CommandStatus.SKIPPED -> "⚪️ "
            }
        } else {
            return when (status) {
                CommandStatus.COMPLETED -> "+ "
                CommandStatus.FAILED -> "X "
                CommandStatus.RUNNING -> "> "
                CommandStatus.PENDING -> "  "
                CommandStatus.WARNED -> "! "
                CommandStatus.SKIPPED -> "- "
            }
        }
    }

    private fun visibleWidth(line: String): Int {
        // Approximate display width: most codepoints count as 1, common wide ranges
        // (CJK, emoji, symbols-and-pictographs) count as 2. Good enough for wrap math.
        var width = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            width += if (isWideCodePoint(cp)) 2 else 1
            i += Character.charCount(cp)
        }
        return width
    }

    private fun isWideCodePoint(cp: Int): Boolean {
        return (cp in 0x1100..0x115F) ||
                (cp in 0x2E80..0x303E) ||
                (cp in 0x3041..0x33FF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x4E00..0x9FFF) ||
                (cp in 0xA000..0xA4CF) ||
                (cp in 0xAC00..0xD7A3) ||
                (cp in 0xF900..0xFAFF) ||
                (cp in 0xFE30..0xFE4F) ||
                (cp in 0xFF00..0xFF60) ||
                (cp in 0xFFE0..0xFFE6) ||
                (cp in 0x1F300..0x1F64F) ||
                (cp in 0x1F680..0x1F6FF) ||
                (cp in 0x1F900..0x1F9FF) ||
                (cp in 0x20000..0x2FFFD) ||
                (cp in 0x30000..0x3FFFD)
    }

    private fun stripAnsiEscapes(s: String): String = ANSI_ESCAPE_REGEX.replace(s, "")

    data class Frame(val timestamp: Long, val content: String)

    private class MarkerStream(target: PrintStream) : PrintStream(target, true) {
        override fun println(x: String?) {
            val view = markerView
            if (view != null && x != null && MARKER_REGEX.matches(x)) {
                view.printAboveFrame { super.println(x) }
            } else {
                super.println(x)
            }
        }
    }

    companion object {
        private const val DEFAULT_TERMINAL_WIDTH = 80

        // The NAME=value lines that flows and repeat blocks print to stderr for wrapper scripts.
        private val MARKER_REGEX = Regex("^[A-Z][A-Z0-9_]*=.*")

        @Volatile private var markerView: AnsiResultView? = null

        private fun isTerminal(fileDescriptor: Int) = CLibrary.isatty(fileDescriptor) != 0

        private fun routeMarkers(view: AnsiResultView) {
            markerView = view
            if (System.err !is MarkerStream) System.setErr(MarkerStream(System.err))
        }

        // Matches CSI sequences (ESC [ ... final-byte) and standalone ESC codes used by jansi.
        private val ANSI_ESCAPE_REGEX = Regex("\\[[0-?]*[ -/]*[@-~]")
    }
}

// Helper launcher to play around with presentation
fun main() {
    val view = AnsiResultView("> Press [ENTER] to restart the Flow\n")

    view.setState(
        UiState.Running(
            flowName = "Flow for playing around",
            device = Device.Connected("device", "description", Platform.ANDROID, Device.DeviceType.EMULATOR),
            onFlowStartCommands = listOf(),
            onFlowCompleteCommands = listOf(),
            commands = listOf(
                CommandState(
                    command = MaestroCommand(launchAppCommand = LaunchAppCommand("com.example.example")),
                    status = CommandStatus.COMPLETED,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                ),
                CommandState(
                    command = MaestroCommand(
                        assertWithAICommand = AssertWithAICommand(
                            assertion = "There are no bananas visible",
                            optional = true
                        ),
                    ),
                    status = CommandStatus.WARNED,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                    insight = Insight(
                        message = """
                        |Assertion is false: There are no bananas visible
                        |Reasoning: The screen shows a login screen and no images of bananas are present.
                        """.trimMargin(),
                        level = Insight.Level.WARNING,
                    ),
                ),
                CommandState(
                    command = MaestroCommand(
                        tapOnElement = TapOnElementCommand(
                            selector = ElementSelector("id", "login")
                        ),
                    ),
                    status = CommandStatus.SKIPPED,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                ),
                CommandState(
                    command = MaestroCommand(
                        tapOnElement = TapOnElementCommand(
                            selector = ElementSelector("id", "login"),
                            label = "Use JS value: \${output.some_var}",
                        ),
                    ),
                    status = CommandStatus.RUNNING,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                ),
                CommandState(
                    command = MaestroCommand(tapOnPointV2Command = TapOnPointV2Command(point = "50%, 25%")),
                    status = CommandStatus.PENDING,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                ),
                CommandState(
                    command = MaestroCommand(tapOnPointV2Command = TapOnPointV2Command(point = "50%, 25%")),
                    status = CommandStatus.FAILED,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                    insight = Insight("This is insight message", Insight.Level.NONE),
                ),
                CommandState(
                    command = MaestroCommand(tapOnPointV2Command = TapOnPointV2Command(point = "50%, 25%")),
                    status = CommandStatus.FAILED,
                    subOnStartCommands = listOf(),
                    subOnCompleteCommands = listOf(),
                    insight = Insight("This is an error message", Insight.Level.INFO),
                ),
            )
        )
    )
}
