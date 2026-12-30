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

package maestro.drivers

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.protobuf.ByteString
import dadb.AdbShellPacket
import dadb.AdbShellResponse
import dadb.AdbShellStream
import dadb.Dadb
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Status
import io.grpc.StatusRuntimeException
import maestro.*
import maestro.MaestroDriverStartupException.AndroidDriverTimeoutException
import maestro.MaestroDriverStartupException.AndroidInstrumentationSetupFailure
import maestro.UiElement.Companion.toUiElementOrNull
import maestro.android.AndroidAppFiles
import maestro.android.AndroidLaunchArguments.toAndroidLaunchArguments
import maestro.android.chromedevtools.AndroidWebViewHierarchyClient
import maestro.utils.BlockingStreamObserver
import maestro.utils.MaestroTimer
import maestro.utils.Metrics
import maestro.utils.MetricsProvider
import maestro.utils.ScreenshotUtils
import maestro.utils.StringUtils.toRegexSafe
import maestro_android.*
import net.dongliu.apk.parser.ApkFile
import okio.*
import org.slf4j.LoggerFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.use

private val logger = LoggerFactory.getLogger(Maestro::class.java)

private const val DefaultDriverHostPort = 7001

class AndroidDriver(
    private val dadb: Dadb,
    hostPort: Int? = null,
    private var emulatorName: String = "",
    private val metricsProvider: Metrics = MetricsProvider.getInstance(),
    ) : Driver {
    @Volatile
    private var open = false
    private val hostPort: Int = hostPort ?: DefaultDriverHostPort

    private val metrics = metricsProvider.withPrefix("maestro.driver").withTags(mapOf("platform" to "android", "emulatorName" to emulatorName))

    internal val link = DeviceLink(dadb)

    // Held while the driver connection is set up or rebuilt. Its holder talks to the device directly,
    // everyone else goes through withRecovery.
    private val driverLock = ReentrantLock()

    // Counts the rebuilds, so that a second thread that lost the same connection does not rebuild it again
    @Volatile
    private var generation = 0

    @Volatile
    private var channel = newChannel()
    private val blockingStub get() = MaestroDriverGrpc.newBlockingStub(channel)
    private val blockingStubWithTimeout get() = blockingStub.withDeadlineAfter(link.timeouts.callMs, TimeUnit.MILLISECONDS)
    private val asyncStub get() = MaestroDriverGrpc.newStub(channel)
    private val documentBuilderFactory = DocumentBuilderFactory.newInstance()

    private val androidWebViewHierarchyClient = AndroidWebViewHierarchyClient(dadb)

    private var instrumentationSession: AdbShellStream? = null
    private var proxySet = false

    // Set by close(), which runs in the shutdown hook while the flow thread may still be reconnecting
    @Volatile
    private var closing = false

    @Volatile
    private var isLocationMocked = false
    private var chromeDevToolsEnabled = false

    // Tighter keepalives than 2min/20s made the driver miss pings and killed healthy connections
    private fun newChannel(): ManagedChannel = ManagedChannelBuilder.forAddress("localhost", this.hostPort)
        .usePlaintext()
        .keepAliveTime(2, TimeUnit.MINUTES)
        .keepAliveTimeout(20, TimeUnit.SECONDS)
        .keepAliveWithoutCalls(true)
        .build()

    /**
     * After an outage the old channel is stuck on a socket that dadb's forwarder accepted and then
     * abandoned (about 140s), so it is replaced and never reused.
     */
    private fun replaceChannel() {
        channel.shutdownNow()
        channel = newChannel()
    }

    override fun name(): String {
        return "Android Device ($dadb)"
    }

    override fun open() = locked {
        ensureNotClosing()
        if (attachToOwner(waitMs = link.timeouts.servingMs)) return@locked
        allocateForwarder()
        installMaestroApks()
        startInstrumentationSession(hostPort)

        try {
            awaitLaunch()
        } catch (ignored: InterruptedException) {
            instrumentationSession?.close()
        }
    }

    /**
     * Uses the driver that another Maestro process serves on our port. While that process holds the
     * port without serving, waits up to [waitMs]. Returns false when the port is ours to use.
     */
    private fun attachToOwner(waitMs: Long): Boolean {
        if (hostPort in PORT_TO_FORWARDER) return false // Held by this process, not by another owner
        val deadline = System.currentTimeMillis() + waitMs
        while (!isHostPortFree()) {
            // The first check makes sure that the driver runs on our device and not on another one
            if (isDriverListening() && isDriverServing()) {
                LOGGER.info("Using the driver that another Maestro process serves on port $hostPort")
                open = true
                return true
            }
            ensureNotClosing()
            if (System.currentTimeMillis() >= deadline) {
                throw AndroidDriverTimeoutException("Port $hostPort is held by another process, but no Maestro driver answers on it")
            }
            link.sleep(link.timeouts.pollMs)
        }
        return false
    }

    private fun isHostPortFree(): Boolean = try {
        ServerSocket(hostPort).close()
        true
    } catch (e: IOException) {
        false
    }

    private fun isDriverServing(): Boolean = try {
        deviceInfo(link.timeouts.servingProbeMs)
        true
    } catch (e: StatusRuntimeException) {
        replaceChannel()
        false
    }

    private fun startInstrumentationSession(port: Int = 7001) {
        val startTime = System.currentTimeMillis()
        val apiLevel = getDeviceApiLevel()

        val instrumentationCommand = buildString {
            append("am instrument -w ")
            if (apiLevel >= 26) append("-m ")
            append("-e debug false ")
            append("-e class 'dev.mobile.maestro.MaestroDriverService#grpcServer' ")
            append("-e port $port ")
            append("dev.mobile.maestro.test/androidx.test.runner.AndroidJUnitRunner &\n")
        }

        open = true
        val timeout = getStartupTimeout()
        while (System.currentTimeMillis() - startTime < timeout) {
            ensureNotClosing()
            instrumentationSession = step { dadb.openShell(instrumentationCommand) }

            if (step { instrumentationSession.successfullyStarted() }) {
                return
            }

            instrumentationSession?.close()
            Thread.sleep(100)
        }
        throw AndroidInstrumentationSetupFailure("Maestro instrumentation could not be initialized")
    }

    private fun getDeviceApiLevel(): Int {
        val response = deviceShell("getprop ro.build.version.sdk", readOnly = true)
        if (response.exitCode != 0) {
            throw IOException("Failed to get device API level: ${response.errorOutput}")
        }
        return response.output.trim().toIntOrNull() ?: throw IOException("Invalid API level: ${response.output}")
    }


    private fun allocateForwarder() {
        if (FORWARDER_NOISE_SILENCED.compareAndSet(false, true)) {
            Thread.setDefaultUncaughtExceptionHandler(DeadForwarderHandler(Thread.getDefaultUncaughtExceptionHandler()))
        }
        closeForwarder()
        PORT_TO_ALLOCATION_POINT[hostPort]?.let {
            LOGGER.warn("Port $hostPort was already allocated. Allocation point: $it")
        }

        PORT_TO_FORWARDER[hostPort] = dadb.tcpForward(
            hostPort,
            hostPort
        )
        PORT_TO_ALLOCATION_POINT[hostPort] = Exception().stackTraceToString()
    }

    private fun closeForwarder() {
        val forwarder = PORT_TO_FORWARDER[hostPort] ?: return
        // Frees the port at once, then waits 5s for threads that may be stuck on a dead device
        try {
            link.bounded(FORWARDER_CLOSE_MS) { forwarder.close() }
        } catch (e: Exception) {
            if (e is InterruptedException) throw e
            LOGGER.debug("Forwarder on port $hostPort is still closing: ${e.message}")
        }
        PORT_TO_FORWARDER.remove(hostPort)
    }

    private fun awaitLaunch() {
        val startTime = System.currentTimeMillis()

        val timeout = getStartupTimeout()
        while (System.currentTimeMillis() - startTime < timeout) {
            ensureNotClosing()
            if (isDriverListening()) return
            Thread.sleep(100)
        }

        throw AndroidDriverTimeoutException("Maestro Android driver did not start up in time  ---  emulator [ ${emulatorName} ] & port  [ dadb.open( tcp:${hostPort} ) ]")
    }

    override fun close() {
        closing = true
        // The flow thread leaves its waits once closing is set, but a dadb call can keep it for longer
        val hasLock = driverLock.tryLock(link.timeouts.closeMs, TimeUnit.MILLISECONDS)
        try {
            closeDriver(canUninstall = hasLock)
        } finally {
            if (hasLock) driverLock.unlock()
        }
    }

    private fun closeDriver(canUninstall: Boolean) {
        val deviceAnswers = try {
            link.shell("getprop sys.boot_completed", link.timeouts.closeMs)
            true
        } catch (e: IOException) {
            LOGGER.warn("Device does not answer, leaving the driver installed: ${e.message}")
            false
        }
        if (deviceAnswers && proxySet) {
            closeStep("reset proxy") { resetProxy() }
        }
        if (deviceAnswers && isLocationMocked) {
            closeStep("disable location updates") {
                blockingStub.withDeadlineAfter(link.timeouts.closeMs, TimeUnit.MILLISECONDS)
                    .disableLocationUpdates(emptyRequest {  })
            }
            isLocationMocked = false
        }

        closeStep("close port forwarder") { closeForwarder() }
        PORT_TO_ALLOCATION_POINT.remove(hostPort)

        if (!canUninstall) {
            LOGGER.warn("Driver is still being set up by another thread, leaving it installed")
        } else if (deviceAnswers) {
            closeStep("uninstall driver from device") { uninstallMaestroApks() }
        }
        closeStep("close instrumentation session") { step { instrumentationSession?.close() } }
        instrumentationSession = null
        closeStep("close web view client") { step { androidWebViewHierarchyClient.close() } }

        LOGGER.info("[Start] Shutdown GRPC channel")
        channel.shutdownNow()
        if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
            throw TimeoutException("Couldn't close Maestro Android driver due to gRPC timeout")
        }
        LOGGER.info("[Done] Shutdown GRPC channel")
    }

    /** A failed step must not keep the next ones from running. */
    private fun closeStep(name: String, block: () -> Unit) {
        LOGGER.info("[Start] $name")
        try {
            block()
            LOGGER.info("[Done] $name")
        } catch (e: Exception) {
            if (e is InterruptedException) throw e
            LOGGER.warn("[Failed] $name", e)
        }
    }

    override fun deviceInfo(): DeviceInfo {
        return runDeviceCall(readOnly = true) {
            val response = try {
                deviceInfo(link.timeouts.deviceInfoMs)
            } catch (e: StatusRuntimeException) {
                // A slow driver is not a dead one: ask again with more time before rebuilding it
                if (e.status.code != Status.Code.DEADLINE_EXCEEDED || !isDriverListening()) throw e
                deviceInfo(link.timeouts.slowDeviceInfoMs)
            }

            DeviceInfo(
                platform = Platform.ANDROID,
                widthPixels = response.widthPixels,
                heightPixels = response.heightPixels,
                widthGrid = response.widthPixels,
                heightGrid = response.heightPixels,
            )
        }
    }

    private fun deviceInfo(deadlineMs: Long) = blockingStub
        .withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
        .deviceInfo(deviceInfoRequest {})

    override fun launchApp(
        appId: String,
        launchArguments: Map<String, Any>,
    ) {
        metrics.measured("operation", mapOf("command" to "launchApp", "appId" to appId)) {
            locked {
                if(!open) // pick device flow, no open() invocation
                    open()
            }

            if (!isPackageInstalled(appId)) {
                throw IllegalArgumentException("Package $appId is not installed")
            }

            val arguments = launchArguments.toAndroidLaunchArguments()
            runDeviceCall {
                blockingStubWithTimeout.launchApp(
                    launchAppRequest {
                        this.packageName = appId
                        this.arguments.addAll(arguments)
                    }
                ) ?: throw IllegalStateException("Maestro driver failed to launch app")
            }
        }
    }

    override fun stopApp(appId: String) {
        metrics.measured("operation", mapOf("command" to "stopApp", "appId" to appId)) {
            // Note: If the package does not exist, this call does *not* throw an exception
            shell("am force-stop $appId")
        }
    }

    override fun killApp(appId: String) {
        metrics.measured("operation", mapOf("command" to "killApp", "appId" to appId)) {
            // Kill is the adb command needed to trigger System-initiated Process Death
            shell("am kill $appId")
        }
    }

    /**
     * Reboots the device and blocks until [appId] is resumed and the driver serves again, all within
     * [timeoutMs]. The restart is detected by a new boot id: `sys.boot_completed` still reads 1 while
     * the old system is going down.
     */
    override fun reboot(appId: String, timeoutMs: Long) {
        metrics.measured("operation", mapOf("command" to "reboot", "appId" to appId)) {
            locked {
                link.startOutage(timeoutMs)
                try {
                    rebootWithinOutage(appId, timeoutMs)
                    link.onContact()
                } catch (e: Throwable) {
                    link.endOutage() // The next command gets a budget of its own
                    throw e
                }
            }
        }
    }

    private fun rebootWithinOutage(appId: String, timeoutMs: Long) {
        ensureNotClosing()
        if (!isDriverListening()) reconnectWithinOutage()

        val bootId = readBootId()
            ?: throw MaestroException.DriverTimeout("Device not rebooted: its boot id could not be read")

        LOGGER.info("Rebooting device (boot id $bootId); waiting for $appId to resume")
        val refusal = sendReboot()

        var restarted = false
        var answering = true
        while (!link.isExhausted) {
            ensureNotClosing()
            if (!restarted) {
                val current = readBootId()
                answering = current != null
                restarted = answering && current != bootId
            }
            if (restarted) {
                val resumed = isAppResumed(appId)
                if (resumed == true) {
                    LOGGER.info("$appId resumed after reboot")
                    // Rebuilt here so that the next command does not pay for it
                    reconnectWithinOutage()
                    return
                }
                answering = resumed != null
            }
            if (!answering) link.revive()
            link.sleep(link.timeouts.rebootPollMs)
        }

        throw MaestroException.DriverTimeout(
            "Device did not reboot with $appId resumed within ${timeoutMs}ms" +
                when {
                    !answering && restarted -> " (restarted, but then the device stopped answering)"
                    !answering -> " (the device stopped answering$refusal)"
                    restarted -> " (restarted, but $appId never resumed)"
                    else -> " (no restart detected$refusal)"
                }
        )
    }

    /** Throws when the device says why it refuses. Returns a note for the timeout message otherwise. */
    private fun sendReboot(): String {
        val response = try {
            link.shell("reboot", link.timeouts.probeMs)
        } catch (e: IOException) {
            return "" // The connection usually dies before the command returns
        }
        if (response.exitCode == 0) return ""
        val output = response.allOutput.trim()
        if (output.isEmpty()) return ", reboot exited with ${response.exitCode}"
        throw MaestroException.InvalidCommand("The device refused to reboot: $output")
    }

    private fun readBootId(): String? =
        link.probe("cat /proc/sys/kernel/random/boot_id")?.takeIf { BOOT_ID.matches(it) }

    /** Null when the device does not answer. API 31+ prints `topResumedActivity`, API 30 only `ResumedActivity:`. */
    private fun isAppResumed(appId: String): Boolean? =
        link.probe("dumpsys activity activities | grep -m1 -E 'topResumedActivity|ResumedActivity:'")
            ?.contains(" $appId/")

    override fun clearAppState(appId: String) {
        metrics.measured("operation", mapOf("command" to "clearAppState", "appId" to appId)) {
            if (!isPackageInstalled(appId)) {
                return@measured
            }

            shell("pm clear $appId")
        }
    }

    override fun clearKeychain() {
        // No op
    }

    override fun tap(point: Point) {
        metrics.measured("operation", mapOf("command" to "tap")) {
            runDeviceCall {
                blockingStubWithTimeout.tap(
                    tapRequest {
                        x = point.x
                        y = point.y
                    }
                ) ?: throw IllegalStateException("Response can't be null")
            }
        }
    }

    override fun longPress(point: Point) {
        metrics.measured("operation", mapOf("command" to "longPress")) {
            deviceShell("input swipe ${point.x} ${point.y} ${point.x} ${point.y} 3000")
        }
    }

    override fun pressKey(code: KeyCode) {
        metrics.measured("operation", mapOf("command" to "pressKey")) {
            val intCode: Int = when (code) {
                KeyCode.ENTER -> 66
                KeyCode.BACKSPACE -> 67
                KeyCode.BACK -> 4
                KeyCode.VOLUME_UP -> 24
                KeyCode.VOLUME_DOWN -> 25
                KeyCode.HOME -> 3
                KeyCode.LOCK -> 276
                KeyCode.REMOTE_UP -> 19
                KeyCode.REMOTE_DOWN -> 20
                KeyCode.REMOTE_LEFT -> 21
                KeyCode.REMOTE_RIGHT -> 22
                KeyCode.REMOTE_CENTER -> 23
                KeyCode.REMOTE_PLAY_PAUSE -> 85
                KeyCode.REMOTE_STOP -> 86
                KeyCode.REMOTE_NEXT -> 87
                KeyCode.REMOTE_PREVIOUS -> 88
                KeyCode.REMOTE_REWIND -> 89
                KeyCode.REMOTE_FAST_FORWARD -> 90
                KeyCode.POWER -> 26
                KeyCode.ESCAPE -> 111
                KeyCode.TAB -> 62
                KeyCode.REMOTE_SYSTEM_NAVIGATION_UP -> 280
                KeyCode.REMOTE_SYSTEM_NAVIGATION_DOWN -> 281
                KeyCode.REMOTE_BUTTON_A -> 96
                KeyCode.REMOTE_BUTTON_B -> 97
                KeyCode.REMOTE_MENU -> 82
                KeyCode.TV_INPUT -> 178
                KeyCode.TV_INPUT_HDMI_1 -> 243
                KeyCode.TV_INPUT_HDMI_2 -> 244
                KeyCode.TV_INPUT_HDMI_3 -> 245
            }

            deviceShell("input keyevent $intCode")
            Thread.sleep(300)
        }
    }

    override fun contentDescriptor(excludeKeyboardElements: Boolean): TreeNode {
        return metrics.measured("operation", mapOf("command" to "contentDescriptor")) {
            val response = callViewHierarchy()
            val current = generation

            val document = documentBuilderFactory
                .newDocumentBuilder()
                .parse(response.hierarchy.byteInputStream())

            val baseTree = mapHierarchy(document)

            val treeNode = if (chromeDevToolsEnabled) addWebViewContent(baseTree) else baseTree
            // The base tree is from before the outage
            if (generation != current) return@measured contentDescriptor(excludeKeyboardElements)

            if (excludeKeyboardElements) {
                treeNode.excludeKeyboardElements() ?: treeNode
            } else {
                treeNode
            }
        }
    }

    /** A lost device is recovered, any other failure is thrown as it is. */
    private fun addWebViewContent(baseTree: TreeNode): TreeNode = runDeviceCall(readOnly = true) {
        val result = runCatching { androidWebViewHierarchyClient.augmentHierarchy(baseTree, chromeDevToolsEnabled) }
        result.onFailure { if (it is IOException && !isDriverListening()) throw it }
    }.getOrThrow()

    private fun TreeNode.excludeKeyboardElements(): TreeNode? {
        val filtered = children.mapNotNull {
            it.excludeKeyboardElements()
        }.toList()

        val resourceId = attributes["resource-id"]
        if (resourceId != null && resourceId.startsWith("com.google.android.inputmethod.latin:id/")) {
            return null
        }
        return TreeNode(
            attributes = attributes,
            children = filtered,
            clickable = clickable,
            enabled = enabled,
            focused = focused,
            checked = checked,
            selected = selected
        )
    }

    private fun callViewHierarchy(attempt: Int = 1): MaestroAndroid.ViewHierarchyResponse {
        return try {
            runDeviceCall(readOnly = true) { blockingStubWithTimeout.viewHierarchy(viewHierarchyRequest {}) }
        } catch (throwable: StatusRuntimeException) {
            // There is a bug in Android UiAutomator that rarely throws an NPE while dumping a view hierarchy.
            // Trying to recover once by giving it a bit of time to settle.
            LOGGER.error("Failed to get view hierarchy: ${throwable.status.description}", throwable)

            if (attempt > 0) {
                MaestroTimer.sleep(MaestroTimer.Reason.BUFFER, 1000L)
                return callViewHierarchy(attempt - 1)
            }
            throw throwable
        }
    }

    override fun scrollVertical() {
        metrics.measured("operation", mapOf("command" to "scrollVertical")) {
            swipe(SwipeDirection.UP, 400)
        }
    }

    override fun isKeyboardVisible(): Boolean {
        return metrics.measured("operation", mapOf("command" to "isKeyboardVisible")) {
            val root = contentDescriptor().let {
                val deviceInfo = deviceInfo()
                val filtered = it.filterOutOfBounds(
                    width = deviceInfo.widthGrid,
                    height = deviceInfo.heightGrid
                )
                filtered ?: it
            }
            "com.google.android.inputmethod.latin:id" in jacksonObjectMapper().writeValueAsString(root)
        }
    }

    override fun swipe(start: Point, end: Point, durationMs: Long) {
        deviceShell("input swipe ${start.x} ${start.y} ${end.x} ${end.y} $durationMs")
    }

    override fun swipe(swipeDirection: SwipeDirection, durationMs: Long) {
        metrics.measured("operation", mapOf("command" to "swipeWithDirection", "direction" to swipeDirection.name, "durationMs" to durationMs.toString())) {
            val deviceInfo = deviceInfo()
            when (swipeDirection) {
                SwipeDirection.UP -> {
                    val startX = (deviceInfo.widthGrid * 0.5f).toInt()
                    val startY = (deviceInfo.heightGrid * 0.5f).toInt()
                    val endX = (deviceInfo.widthGrid * 0.5f).toInt()
                    val endY = (deviceInfo.heightGrid * 0.1f).toInt()
                    directionalSwipe(
                        durationMs,
                        Point(startX, startY),
                        Point(endX, endY)
                    )
                }

                SwipeDirection.DOWN -> {
                    val startX = (deviceInfo.widthGrid * 0.5f).toInt()
                    val startY = (deviceInfo.heightGrid * 0.2f).toInt()
                    val endX = (deviceInfo.widthGrid * 0.5f).toInt()
                    val endY = (deviceInfo.heightGrid * 0.9f).toInt()
                    directionalSwipe(
                        durationMs,
                        Point(startX, startY),
                        Point(endX, endY)
                    )
                }

                SwipeDirection.RIGHT -> {
                    val startX = (deviceInfo.widthGrid * 0.1f).toInt()
                    val startY = (deviceInfo.heightGrid * 0.5f).toInt()
                    val endX = (deviceInfo.widthGrid * 0.9f).toInt()
                    val endY = (deviceInfo.heightGrid * 0.5f).toInt()
                    directionalSwipe(
                        durationMs,
                        Point(startX, startY),
                        Point(endX, endY)
                    )
                }

                SwipeDirection.LEFT -> {
                    val startX = (deviceInfo.widthGrid * 0.9f).toInt()
                    val startY = (deviceInfo.heightGrid * 0.5f).toInt()
                    val endX = (deviceInfo.widthGrid * 0.1f).toInt()
                    val endY = (deviceInfo.heightGrid * 0.5f).toInt()
                    directionalSwipe(
                        durationMs,
                        Point(startX, startY),
                        Point(endX, endY)
                    )
                }
            }
        }
    }

    override fun swipe(elementPoint: Point, direction: SwipeDirection, durationMs: Long) {
        metrics.measured("operation", mapOf("command" to "swipeWithElementPoint", "direction" to direction.name, "durationMs" to durationMs.toString())) {
            val deviceInfo = deviceInfo()
            when (direction) {
                SwipeDirection.UP -> {
                    val endY = (deviceInfo.heightGrid * 0.1f).toInt()
                    directionalSwipe(durationMs, elementPoint, Point(elementPoint.x, endY))
                }

                SwipeDirection.DOWN -> {
                    val endY = (deviceInfo.heightGrid * 0.9f).toInt()
                    directionalSwipe(durationMs, elementPoint, Point(elementPoint.x, endY))
                }

                SwipeDirection.RIGHT -> {
                    val endX = (deviceInfo.widthGrid * 0.9f).toInt()
                    directionalSwipe(durationMs, elementPoint, Point(endX, elementPoint.y))
                }

                SwipeDirection.LEFT -> {
                    val endX = (deviceInfo.widthGrid * 0.1f).toInt()
                    directionalSwipe(durationMs, elementPoint, Point(endX, elementPoint.y))
                }
            }
        }
    }

    private fun directionalSwipe(durationMs: Long, start: Point, end: Point) {
        metrics.measured("operation", mapOf("command" to "directionalSwipe", "durationMs" to durationMs.toString())) {
            deviceShell("input swipe ${start.x} ${start.y} ${end.x} ${end.y} $durationMs")
        }
    }

    override fun backPress() {
        metrics.measured("operation", mapOf("command" to "backPress")) {
            deviceShell("input keyevent 4")
            Thread.sleep(300)
        }
    }

    override fun hideKeyboard() {
        metrics.measured("operation", mapOf("command" to "hideKeyboard")) {
            deviceShell("input keyevent 4") // 'Back', which dismisses the keyboard before handing over to navigation
            Thread.sleep(300)
            waitForAppToSettle(null, null)
        }
    }

    override fun takeScreenshot(out: Sink, compressed: Boolean) {
        metrics.measured("operation", mapOf("command" to "takeScreenshot", "compressed" to compressed.toString())) {
            val response = runDeviceCall(readOnly = true) { blockingStubWithTimeout.screenshot(screenshotRequest {}) }
            out.buffer().use {
                it.write(response.bytes.toByteArray())
            }
        }
    }

    override fun startScreenRecording(out: Sink): ScreenRecording {
        return metrics.measured("operation", mapOf("command" to "startScreenRecording")) {

            val deviceScreenRecordingPath = "/sdcard/maestro-screenrecording.mp4"

            val future = CompletableFuture.runAsync({
                val timeLimit = if (getDeviceApiLevel() >= 34) "--time-limit 0" else ""
                try {
                    shell("screenrecord $timeLimit --bit-rate '100000' $deviceScreenRecordingPath", recover = false)
                } catch (e: IOException) {
                    throw IOException(
                        "Failed to capture screen recording on the device. Note that some Android emulators do not support screen recording. " +
                            "Try using a different Android emulator (eg. Pixel 5 / API 30)",
                        e,
                    )
                }
            }, Executors.newSingleThreadExecutor())

            object : ScreenRecording {
                override fun close() {
                    link.shell("killall -INT screenrecord", link.timeouts.watchMs) // Ignore exit code
                    future.get(link.timeouts.callMs, TimeUnit.MILLISECONDS)
                    Thread.sleep(3000)
                    link.bounded(link.timeouts.watchMs, keepWaiting = link::isAnswering) {
                        dadb.pull(out, deviceScreenRecordingPath)
                    }
                }
            }
        }
    }

    override fun inputText(text: String) {
        metrics.measured("operation", mapOf("command" to "inputText")) {
            runDeviceCall {
                blockingStubWithTimeout.inputText(inputTextRequest {
                    this.text = text
                }) ?: throw IllegalStateException("Input Response can't be null")
            }
        }
    }

    override fun openLink(link: String, appId: String?, autoVerify: Boolean, browser: Boolean) {
        metrics.measured("operation", mapOf("command" to "openLink", "appId" to appId, "autoVerify" to autoVerify.toString(), "browser" to browser.toString())) {
            if (browser) {
                openBrowser(link)
            } else {
                deviceShell("am start -a android.intent.action.VIEW -d \"$link\"")
            }

            if (autoVerify) {
                autoVerifyApp(appId)
            }
        }
    }

    private fun autoVerifyApp(appId: String?) {
        if (appId != null) {
            autoVerifyWithAppName(appId)
        }
        autoVerifyChromeAgreement()
    }

    private fun autoVerifyWithAppName(appId: String) {
        val apkFile = pullApk(appId) ?: return
        val appNameResult = runCatching { ApkFile(apkFile).apkMeta.name }
        apkFile.delete()
        if (appNameResult.isSuccess) {
            val appName = appNameResult.getOrThrow()
            waitUntilScreenIsStatic(3000)
            val appNameElement = filterByText(appName)
            if (appNameElement != null) {
                tap(appNameElement.bounds.center())
                filterById("android:id/button_once")?.let {
                    tap(it.bounds.center())
                }
            } else {
                val openWithAppElement = filterByText(".*$appName.*")
                if (openWithAppElement != null) {
                    filterById("android:id/button_once")?.let {
                        tap(it.bounds.center())
                    }
                }
            }
        }
    }

    private fun autoVerifyChromeAgreement() {
        filterById("com.android.chrome:id/terms_accept")?.let { tap(it.bounds.center()) }
        waitForAppToSettle(null, null)
        filterById("com.android.chrome:id/negative_button")?.let { tap(it.bounds.center()) }
    }

    private fun filterByText(textRegex: String): UiElement? {
        val textMatcher = Filters.textMatches(textRegex.toRegexSafe(REGEX_OPTIONS))
        val filterFunc = Filters.deepestMatchingElement(textMatcher)
        return filterFunc(contentDescriptor().aggregate()).firstOrNull()?.toUiElementOrNull()
    }

    private fun filterById(idRegex: String): UiElement? {
        val idMatcher = Filters.idMatches(idRegex.toRegexSafe(REGEX_OPTIONS))
        val filterFunc = Filters.deepestMatchingElement(idMatcher)
        return filterFunc(contentDescriptor().aggregate()).firstOrNull()?.toUiElementOrNull()
    }

    private fun openBrowser(link: String) {
        val installedPackages = installedPackages()
        when {
            installedPackages.contains("com.android.chrome") -> {
                deviceShell("am start -a android.intent.action.VIEW -d \"$link\" com.android.chrome")
            }

            installedPackages.contains("org.mozilla.firefox") -> {
                deviceShell("am start -a android.intent.action.VIEW -d \"$link\" org.mozilla.firefox")
            }

            else -> {
                deviceShell("am start -a android.intent.action.VIEW -d \"$link\"")
            }
        }
    }

    private fun installedPackages() = shell("pm list packages", readOnly = true).split("\n")
        .map { line: String -> line.split(":".toRegex()).toTypedArray() }
        .filter { parts: Array<String> -> parts.size == 2 }
        .map { parts: Array<String> -> parts[1] }

    override fun setLocation(latitude: Double, longitude: Double) {
        metrics.measured("operation", mapOf("command" to "setLocation")) {
            val refusal = runDeviceCall {
                // On every attempt, because a rebuild may have reinstalled the driver app
                val failure = if (isLocationMocked) null else setUpLocationMocking()
                if (failure == null) {
                    blockingStubWithTimeout.setLocation(
                        setLocationRequest {
                            this.latitude = latitude
                            this.longitude = longitude
                        }
                    ) ?: error("Set Location Response can't be null")
                }
                failure
            }
            if (refusal != null) throw refusal
        }
    }

    /** Returns the error of a command that the device refused. A lost device throws. */
    private fun setUpLocationMocking(): IOException? {
        LOGGER.info("[Start] Setting up for mocking location")
        try {
            shell("pm grant dev.mobile.maestro android.permission.ACCESS_FINE_LOCATION", recover = false)
            shell("pm grant dev.mobile.maestro android.permission.ACCESS_COARSE_LOCATION", recover = false)
            shell("appops set dev.mobile.maestro android:mock_location allow", recover = false)
        } catch (e: IOException) {
            if (e.cause != null) throw e // shell() sets a cause only when the connection failed
            return e
        }
        blockingStubWithTimeout.enableMockLocationProviders(emptyRequest {  })
        isLocationMocked = true
        LOGGER.info("[Done] Setting up for mocking location")
        return null
    }

    override fun setOrientation(orientation: DeviceOrientation) {
        // Disable accelerometer based rotation before overriding orientation
        deviceShell("settings put system accelerometer_rotation 0")

        when(orientation) {
            DeviceOrientation.PORTRAIT -> deviceShell("settings put system user_rotation 0")
            DeviceOrientation.LANDSCAPE_LEFT -> deviceShell("settings put system user_rotation 1")
            DeviceOrientation.UPSIDE_DOWN -> deviceShell("settings put system user_rotation 2")
            DeviceOrientation.LANDSCAPE_RIGHT -> deviceShell("settings put system user_rotation 3")
        }
    }

    override fun eraseText(charactersToErase: Int) {
        metrics.measured("operation", mapOf("command" to "eraseText", "charactersToErase" to charactersToErase.toString())) {
            runDeviceCall {
                blockingStubWithTimeout.eraseAllText(
                    eraseAllTextRequest {
                        this.charactersToErase = charactersToErase
                    }
                ) ?: throw IllegalStateException("Erase Response can't be null")
            }
        }
    }

    override fun setProxy(host: String, port: Int) {
        metrics.measured("operation", mapOf("command" to "setProxy")) {
            shell("""settings put global http_proxy "${host}:${port}"""")
            proxySet = true
        }
    }

    override fun resetProxy() {
        metrics.measured("operation", mapOf("command" to "resetProxy")) {
            shell("settings put global http_proxy :0")
        }
    }

    override fun isShutdown(): Boolean {
        return metrics.measured("operation", mapOf("command" to "isShutdown")) {
            channel.isShutdown
        }
    }

    override fun isUnicodeInputSupported(): Boolean {
        return false
    }

    override fun waitForAppToSettle(initialHierarchy: ViewHierarchy?, appId: String?, timeoutMs: Int?): ViewHierarchy? {
        return metrics.measured("operation", mapOf("command" to "waitForAppToSettle", "appId" to appId, "timeoutMs" to timeoutMs.toString())) {
            if (appId != null) {
                waitForWindowToSettle(appId, initialHierarchy, timeoutMs)
            } else {
                ScreenshotUtils.waitForAppToSettle(initialHierarchy, this, timeoutMs)
            }
        }
    }

    private fun waitForWindowToSettle(
        appId: String,
        initialHierarchy: ViewHierarchy?,
        timeoutMs: Int? = null
    ): ViewHierarchy {
        val endTime = System.currentTimeMillis() + WINDOW_UPDATE_TIMEOUT_MS
        var hierarchy: ViewHierarchy? = null
        do {
            val windowUpdating = runDeviceCall(readOnly = true) {
                blockingStubWithTimeout.isWindowUpdating(checkWindowUpdatingRequest {
                    this.appId = appId
                }).isWindowUpdating
            }

            if (windowUpdating) {
                hierarchy = ScreenshotUtils.waitForAppToSettle(initialHierarchy, this, timeoutMs)
            }
        } while (System.currentTimeMillis() < endTime)

        return hierarchy ?: ScreenshotUtils.waitForAppToSettle(initialHierarchy, this)
    }

    override fun waitUntilScreenIsStatic(timeoutMs: Long): Boolean {
        return metrics.measured("operation", mapOf("command" to "waitUntilScreenIsStatic", "timeoutMs" to timeoutMs.toString())) {
            ScreenshotUtils.waitUntilScreenIsStatic(timeoutMs, SCREENSHOT_DIFF_THRESHOLD, this)
        }
    }

    override fun capabilities(): List<Capability> {
        return metrics.measured("operation", mapOf("command" to "capabilities")) {
            listOf(
                Capability.FAST_HIERARCHY
            )
        }
    }

    override fun setPermissions(appId: String, permissions: Map<String, String>) {
        metrics.measured("operation", mapOf("command" to "setPermissions", "appId" to appId)) {
            val mutable = permissions.toMutableMap()
            mutable.remove("all")?.let { value ->
                setAllPermissions(appId, value)
            }

            mutable.forEach { permission ->
                val permissionValue = translatePermissionValue(permission.value)
                translatePermissionName(permission.key).forEach { permissionName ->
                    setPermissionInternal(appId, permissionName, permissionValue)
                }
            }
        }
    }

    override fun addMedia(mediaFiles: List<File>) {
        metrics.measured("operation", mapOf("command" to "addMedia", "mediaFilesCount" to mediaFiles.size.toString())) {
            LOGGER.info("[Start] Adding media files")
            mediaFiles.forEach { addMediaToDevice(it) }
            LOGGER.info("[Done] Adding media files")
        }
    }

    override fun isAirplaneModeEnabled(): Boolean {
        return metrics.measured("operation", mapOf("command" to "isAirplaneModeEnabled")) {
            when (val result = shell("cmd connectivity airplane-mode", readOnly = true).trim()) {
                "No shell command implementation.", "" -> {
                    LOGGER.debug("Falling back to old airplane mode read method")
                    when (val fallbackResult = shell("settings get global airplane_mode_on", readOnly = true).trim()) {
                        "0" -> false
                        "1" -> true
                        else -> throw IllegalStateException("Received invalid response from while trying to read airplane mode state: $fallbackResult")
                    }
                }

                "disabled" -> false
                "enabled" -> true
                else -> throw IllegalStateException("Received invalid response while trying to read airplane mode state: $result")
            }
        }
    }

    override fun setAirplaneMode(enabled: Boolean) {
        metrics.measured("operation", mapOf("command" to "setAirplaneMode", "enabled" to enabled.toString())) {
            // fallback to old way on API < 28
            if (getDeviceApiLevel() < 28) {
                val num = if (enabled) 1 else 0
                shell("settings put global airplane_mode_on $num")
                // We need to broadcast the change to really apply it
                broadcastAirplaneMode(enabled)
                return@measured
            }
            val value = if (enabled) "enable" else "disable"
            shell("cmd connectivity airplane-mode $value")
        }
    }

    private fun broadcastAirplaneMode(enabled: Boolean) {
        val command = "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $enabled"
        try {
            shell(command)
        } catch (e: IOException) {
            if (e.message?.contains("Security exception: Permission Denial:") == true) {
                try {
                    shell("su root $command")
                } catch (e: IOException) {
                    throw MaestroException.NoRootAccess("Failed to broadcast airplane mode change. Make sure to run an emulator with root access for API < 28")
                }
            }
        }
    }

    override fun setAndroidChromeDevToolsEnabled(enabled: Boolean) {
        this.chromeDevToolsEnabled = enabled
    }

    fun setDeviceLocale(country: String, language: String): Int = locked {
        metrics.measured("operation", mapOf("command" to "setDeviceLocale", "country" to country, "language" to language)) {
            deviceShell("pm grant dev.mobile.maestro android.permission.CHANGE_CONFIGURATION")
            val response =
                deviceShell("am broadcast -a dev.mobile.maestro.locale -n dev.mobile.maestro/.receivers.LocaleSettingReceiver --es lang $language --es country $country")
            extractSetLocaleResult(response.output)
        }
    }

    private fun extractSetLocaleResult(result: String): Int {
        val regex = Regex("result=(-?\\d+)")
        val match = regex.find(result)
        return match?.groups?.get(1)?.value?.toIntOrNull() ?: -1
    }

    private fun addMediaToDevice(mediaFile: File) {
        // Checked first: a missing local file must not look like a lost device
        mediaFile.source().close()
        val ext =
            MediaExt.values().firstOrNull { it.extName == mediaFile.extension } ?: throw IllegalArgumentException(
                "Extension .${mediaFile.extension} is not yet supported for add media"
            )

        runDeviceCall {
            // Opened on every attempt, because a repeated call has to send the file from the start
            mediaFile.source().use { source ->
                val responseObserver = BlockingStreamObserver<MaestroAndroid.AddMediaResponse>()
                val requestStream = asyncStub.addMedia(responseObserver)
                val buffer = Buffer()
                while (source.read(buffer, CHUNK_SIZE) != -1L) {
                    requestStream.onNext(
                        addMediaRequest {
                            this.payload = payload {
                                data = ByteString.copyFrom(buffer.readByteArray())
                            }
                            this.mediaName = mediaFile.name
                            this.mediaExt = ext.extName
                        }
                    )
                    buffer.clear()
                }
                requestStream.onCompleted()
                responseObserver.awaitResult()
            }
        }
    }

    /** Null when a healthy device cannot deliver the apk. A lost device is recovered instead. */
    private fun pullApk(appId: String): File? = runDeviceCall(readOnly = true) {
        try {
            AndroidAppFiles.getApkFile(dadb, appId)
        } catch (e: Exception) {
            if (e is IOException && !isDriverListening()) throw e
            LOGGER.warn("Could not pull the apk of $appId", e)
            null
        }
    }

    private fun setAllPermissions(appId: String, permissionValue: String) {
        val apkFile = pullApk(appId) ?: return
        val permissionsResult = runCatching { ApkFile(apkFile).apkMeta.usesPermissions }
        apkFile.delete()
        if (permissionsResult.isSuccess) {
            permissionsResult.getOrNull()?.let {
                it.forEach { permission ->
                    setPermissionInternal(appId, permission, translatePermissionValue(permissionValue))
                }
            }
        }
    }

    private fun setPermissionInternal(appId: String, permission: String, permissionValue: String) {
        try {
            deviceShell("pm $permissionValue $appId $permission")
        } catch (exception: IOException) {
            /* no-op */
        }
    }

    private fun translatePermissionName(name: String): List<String> {
        return when (name) {
            "location" -> listOf(
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION",
            )

            "camera" -> listOf("android.permission.CAMERA")
            "contacts" -> listOf(
                "android.permission.READ_CONTACTS",
                "android.permission.WRITE_CONTACTS"
            )

            "phone" -> listOf(
                "android.permission.CALL_PHONE",
                "android.permission.ANSWER_PHONE_CALLS",
            )

            "microphone" -> listOf(
                "android.permission.RECORD_AUDIO"
            )

            "bluetooth" -> listOf(
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.BLUETOOTH_SCAN",
            )

            "storage" -> listOf(
                "android.permission.WRITE_EXTERNAL_STORAGE",
                "android.permission.READ_EXTERNAL_STORAGE"
            )

            "notifications" -> listOf(
                "android.permission.POST_NOTIFICATIONS"
            )

            "medialibrary" -> listOf(
                "android.permission.WRITE_EXTERNAL_STORAGE",
                "android.permission.READ_EXTERNAL_STORAGE",
                "android.permission.READ_MEDIA_AUDIO",
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO"
            )

            "calendar" -> listOf(
                "android.permission.WRITE_CALENDAR",
                "android.permission.READ_CALENDAR"
            )

            "sms" -> listOf(
                "android.permission.READ_SMS",
                "android.permission.RECEIVE_SMS",
                "android.permission.SEND_SMS"
            )

            else -> listOf(name.replace("[^A-Za-z0-9._]+".toRegex(), ""))
        }
    }

    private fun translatePermissionValue(value: String): String {
        return when (value) {
            "allow" -> "grant"
            "deny" -> "revoke"
            "unset" -> "revoke"
            else -> "revoke"
        }
    }

    private fun mapHierarchy(node: Node): TreeNode {
        val attributes = if (node is Element) {
            val attributesBuilder = mutableMapOf<String, String>()

            if (node.hasAttribute("text")) {
                val text = node.getAttribute("text")
                attributesBuilder["text"] = text
            }

            if (node.hasAttribute("content-desc")) {
                attributesBuilder["accessibilityText"] = node.getAttribute("content-desc")
            }

            if (node.hasAttribute("hintText")) {
                attributesBuilder["hintText"] = node.getAttribute("hintText")
            }

            if (node.hasAttribute("class") && node.getAttribute("class") == TOAST_CLASS_NAME) {
                attributesBuilder["ignoreBoundsFiltering"] = true.toString()
            } else {
                attributesBuilder["ignoreBoundsFiltering"] = false.toString()
            }

            if (node.hasAttribute("resource-id")) {
                attributesBuilder["resource-id"] = node.getAttribute("resource-id")
            }

            if (node.hasAttribute("clickable")) {
                attributesBuilder["clickable"] = node.getAttribute("clickable")
            }

            if (node.hasAttribute("bounds")) {
                attributesBuilder["bounds"] = node.getAttribute("bounds")
            }

            if (node.hasAttribute("enabled")) {
                attributesBuilder["enabled"] = node.getAttribute("enabled")
            }

            if (node.hasAttribute("focused")) {
                attributesBuilder["focused"] = node.getAttribute("focused")
            }

            if (node.hasAttribute("checked")) {
                attributesBuilder["checked"] = node.getAttribute("checked")
            }

            if (node.hasAttribute("scrollable")) {
                attributesBuilder["scrollable"] = node.getAttribute("scrollable")
            }

            if (node.hasAttribute("selected")) {
                attributesBuilder["selected"] = node.getAttribute("selected")
            }

            if (node.hasAttribute("class")) {
                attributesBuilder["class"] = node.getAttribute("class")
            }

            attributesBuilder
        } else {
            emptyMap()
        }

        val children = mutableListOf<TreeNode>()
        val childNodes = node.childNodes
        (0 until childNodes.length).forEach { i ->
            children += mapHierarchy(childNodes.item(i))
        }

        return TreeNode(
            attributes = attributes.toMutableMap(),
            children = children,
            clickable = node.getBoolean("clickable"),
            enabled = node.getBoolean("enabled"),
            focused = node.getBoolean("focused"),
            checked = node.getBoolean("checked"),
            selected = node.getBoolean("selected"),
        )
    }

    private fun Node.getBoolean(name: String): Boolean? {
        return (this as? Element)
            ?.getAttribute(name)
            ?.let { it == "true" }
    }

    fun installMaestroDriverApp() = locked {
        metrics.measured("operation", mapOf("command" to "installMaestroDriverApp")) {
            uninstallMaestroDriverApp()

            val maestroAppApk = File.createTempFile("maestro-app", ".apk")

            Maestro::class.java.getResourceAsStream("/maestro-app.apk")?.let {
                val bufferedSink = maestroAppApk.sink().buffer()
                bufferedSink.writeAll(it.source())
                bufferedSink.flush()
            }

            install(maestroAppApk)
            if (!isPackageInstalled("dev.mobile.maestro")) {
                throw IllegalStateException("dev.mobile.maestro was not installed")
            }
            maestroAppApk.delete()
        }
    }

    private fun installMaestroServerApp() {
        uninstallMaestroServerApp()

        val maestroServerApk = File.createTempFile("maestro-server", ".apk")

        Maestro::class.java.getResourceAsStream("/maestro-server.apk")?.let {
            val bufferedSink = maestroServerApk.sink().buffer()
            bufferedSink.writeAll(it.source())
            bufferedSink.flush()
        }

        install(maestroServerApk)
        if (!isPackageInstalled("dev.mobile.maestro.test")) {
            throw IllegalStateException("dev.mobile.maestro.test was not installed")
        }
        maestroServerApk.delete()
    }

    private fun installMaestroApks() {
        installMaestroDriverApp()
        installMaestroServerApp()
    }

    fun uninstallMaestroDriverApp() = locked {
        metrics.measured("operation", mapOf("command" to "uninstallMaestroDriverApp")) {
            try {
                if (isPackageInstalled("dev.mobile.maestro")) {
                    uninstall("dev.mobile.maestro")
                }
            } catch (e: IOException) {
                logger.warn("Failed to check or uninstall maestro driver app: ${e.message}")
                // Continue with cleanup even if we can't check package status
                try {
                    uninstall("dev.mobile.maestro")
                } catch (e2: IOException) {
                    logger.warn("Failed to uninstall maestro driver app: ${e2.message}")
                    // Just log and continue, don't throw
                }
            }
        }
    }

    private fun uninstallMaestroServerApp() {
        try {
            if (isPackageInstalled("dev.mobile.maestro.test")) {
                uninstall("dev.mobile.maestro.test")
            }
        } catch (e: IOException) {
            logger.warn("Failed to check or uninstall maestro server app: ${e.message}")
            // Continue with cleanup even if we can't check package status
            try {
                uninstall("dev.mobile.maestro.test")
            } catch (e2: IOException) {
                logger.warn("Failed to uninstall maestro server app: ${e2.message}")
                // Just log and continue, don't throw
            }
        }
    }

    private fun uninstallMaestroApks() {
        uninstallMaestroDriverApp()
        uninstallMaestroServerApp()
    }

    private fun install(apkFile: File) {
        try {
            step { dadb.install(apkFile) }
        } catch (installError: IOException) {
            throw IOException("Failed to install apk " + apkFile + ": " + installError.message, installError)
        }
    }

    private fun uninstall(packageName: String) {
        try {
            step { dadb.uninstall(packageName) }
        } catch (error: IOException) {
            throw IOException("Failed to uninstall package " + packageName + ": " + error.message, error)
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        try {
            val output: String = shell("pm list packages --user 0 $packageName", readOnly = true)
            return output.split("\n".toRegex())
                .map { line -> line.split(":".toRegex()) }
                .filter { parts -> parts.size == 2 }
                .map { parts -> parts[1] }
                .any { linePackageName -> linePackageName == packageName }
        } catch (e: IOException) {
            logger.warn("Failed to check if package $packageName is installed: ${e.message}")
            // If we can't check, we'll assume it's not installed
            throw e
        }
    }

    private fun shell(command: String, readOnly: Boolean = false, recover: Boolean = true): String {
        val response: AdbShellResponse = try {
            if (recover) deviceShell(command, readOnly) else link.shell(command, link.timeouts.watchMs, link::isAnswering)
        } catch (e: IOException) {
            throw IOException(command, e)
        }

        if (response.exitCode != 0) {
            throw IOException("$command: ${response.allOutput}")
        }
        return response.output
    }

    private fun getStartupTimeout(): Long {
        val timeout = runCatching {
            System.getenv(MAESTRO_DRIVER_STARTUP_TIMEOUT).toLong()
        }.getOrDefault(SERVER_LAUNCH_TIMEOUT_MS)
        return if (driverLock.isHeldByCurrentThread) minOf(timeout, link.remainingMs()) else timeout
    }

    private fun AdbShellStream?.successfullyStarted(): Boolean {
        val output = this?.read()
        return when {
            output is AdbShellPacket.StdError -> false
            output.toString().contains("FAILED", true) -> false
            output.toString().contains("UNABLE", true) -> false
            else -> true
        }
    }

    /** Runs a shell command, recovering like [runDeviceCall]. */
    private fun deviceShell(command: String, readOnly: Boolean = false): AdbShellResponse {
        // While the driver is set up, rebuilt or closed there is nothing to recover
        if (closing || driverLock.isHeldByCurrentThread) return step { dadb.shell(command) }
        return withRecovery(readOnly) {
            link.shell(command, link.timeouts.watchMs, keepWaiting = ::isDriverListening)
        }
    }

    /** Runs a gRPC [call]. The watch notices a dead device long before the gRPC deadline does. */
    private fun <T> runDeviceCall(readOnly: Boolean = false, call: () -> T): T = withRecovery(readOnly) {
        link.bounded(link.timeouts.watchMs, keepWaiting = ::isDriverListening, block = call)
    }

    /**
     * Runs [call], rebuilding the driver connection when the device goes away. Only a [readOnly] call
     * is repeated. Any other one may already have run, so it fails after the reconnect instead.
     */
    private fun <T> withRecovery(readOnly: Boolean, call: () -> T): T {
        ensureConnected()
        var reconnects = 0
        while (true) {
            val current = generation
            val failure = try {
                return call().also { noteContact() }
            } catch (e: StatusRuntimeException) {
                LOGGER.error("Device call failed on android with ${e.status}", e)
                if (e.status.code != Status.Code.UNAVAILABLE && e.status.code != Status.Code.DEADLINE_EXCEEDED) throw e
                e
            } catch (e: IOException) {
                LOGGER.error("Lost the android device during a call", e)
                e
            }
            if (closing) throw failure
            if (reconnects++ == MAX_RECONNECTS_PER_CALL) {
                throw MaestroException.DriverTimeout("Android driver unreachable", cause = failure)
            }

            reconnect(current)
            if (!readOnly && !link.neverSent(failure)) {
                noteContact()
                throw MaestroException.DeviceConnectionLost(
                    "The device connection was lost during this action, which may or may not have run",
                    failure
                )
            }
        }
    }

    /** Probes a link that failed, was idle or has no live channel, and reconnects before anything is sent. */
    private fun ensureConnected() {
        if (closing) return
        if (!link.isSuspect && channel.getState(false) == ConnectivityState.READY) return
        val current = generation
        if (!link.isExhausted && isDriverListening()) return
        reconnect(current)
    }

    /** Ends the outage, unless another thread is still working on it. */
    private fun noteContact() {
        if (!driverLock.tryLock()) return
        try {
            link.onContact()
        } finally {
            driverLock.unlock()
        }
    }

    /** For every wait under [driverLock], because close() needs that lock. */
    private fun ensureNotClosing(cause: Throwable? = null) {
        if (closing) throw MaestroException.DriverTimeout("Android driver is closing", cause = cause)
    }

    private fun <T> locked(block: () -> T): T {
        try {
            driverLock.lockInterruptibly()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
        try {
            return block()
        } finally {
            driverLock.unlock()
        }
    }

    /**
     * Asks the device itself. Connecting to localhost:[hostPort] proves nothing, because dadb's
     * forwarder keeps accepting sockets after the device is gone.
     */
    private fun isDriverListening(): Boolean = try {
        link.bounded(link.timeouts.probeMs) { dadb.open("tcp:$hostPort").close() }
        true
    } catch (e: IOException) {
        false
    }

    /**
     * Waits for the device and rebuilds the driver connection within the budget of the outage, unless
     * another thread has rebuilt it since [seenGeneration].
     *
     * The time spent here counts against the caller's own timeout, so a flow should use
     * `extendedWaitUntil` with a generous timeout after an external reboot.
     */
    private fun reconnect(seenGeneration: Int) = locked {
        if (generation != seenGeneration) return@locked
        link.joinOutage()
        reconnectWithinOutage()
    }

    /** Call with [driverLock] held. */
    private fun reconnectWithinOutage() {
        LOGGER.info("Device connection lost, reconnecting to the Android driver")
        // Stops gRPC from dialing the dead forwarder while we wait
        replaceChannel()
        var lastFailure: Exception? = null
        while (!link.isExhausted) {
            ensureNotClosing(lastFailure)
            try {
                if (link.isReady()) {
                    rebuildDriver()
                    generation++
                    LOGGER.info("Reconnected to the Android driver on port $hostPort")
                    return
                }
                link.revive()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                LOGGER.warn("Could not rebuild the Android driver yet", e)
                lastFailure = e
            }
            link.sleep(link.timeouts.pollMs.coerceIn(0, maxOf(0, link.remainingMs())))
        }
        throw link.outageError(lastFailure)
    }

    /** The same steps as [open]. The apks normally survive a reboot, but not a re-flash. */
    private fun rebuildDriver() {
        isLocationMocked = false // The new driver has no mock provider
        if (attachToOwner(waitMs = 0)) return

        if (!isPackageInstalled("dev.mobile.maestro") || !isPackageInstalled("dev.mobile.maestro.test")) {
            ensureNotClosing()
            LOGGER.info("Maestro driver apks missing on device, installing them again")
            installMaestroApks()
        }

        instrumentationSession?.let { session -> runCatching { session.close() } }
        instrumentationSession = null
        allocateForwarder()
        ensureNotClosing()
        startInstrumentationSession(hostPort)
        awaitLaunch()
        awaitDriverServing()
    }

    /** The port accepts connections before the gRPC server answers, so ask it something. */
    private fun awaitDriverServing() {
        val deadline = System.currentTimeMillis() + minOf(link.timeouts.servingMs, link.remainingMs())
        while (true) {
            try {
                deviceInfo(link.timeouts.servingProbeMs)
                return
            } catch (e: StatusRuntimeException) {
                if (closing || System.currentTimeMillis() >= deadline) throw e
            }
            replaceChannel()
            link.sleep(link.timeouts.pollMs)
        }
    }

    /** Bounds one dadb operation while the driver is set up, rebuilt or closed. */
    private fun <T> step(block: () -> T): T {
        val limit = if (closing) link.timeouts.closeMs else minOf(link.timeouts.callMs, maxOf(0, link.remainingMs()))
        return link.bounded(limit, block = block)
    }

    companion object {

        private const val SERVER_LAUNCH_TIMEOUT_MS = 15000L
        private const val MAESTRO_DRIVER_STARTUP_TIMEOUT = "MAESTRO_DRIVER_STARTUP_TIMEOUT"
        private const val WINDOW_UPDATE_TIMEOUT_MS = 750

        private const val MAX_RECONNECTS_PER_CALL = 2
        private const val FORWARDER_CLOSE_MS = 1_000L
        private val BOOT_ID = Regex("[0-9a-f-]{36}")

        private val REGEX_OPTIONS = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL, RegexOption.MULTILINE)

        private val LOGGER = LoggerFactory.getLogger(AndroidDriver::class.java)

        private const val TOAST_CLASS_NAME = "android.widget.Toast"
        // Process-wide: the uncaught-exception handler only needs installing once.
        private val FORWARDER_NOISE_SILENCED = java.util.concurrent.atomic.AtomicBoolean(false)

        private val PORT_TO_FORWARDER = mutableMapOf<Int, AutoCloseable>()
        private val PORT_TO_ALLOCATION_POINT = mutableMapOf<Int, String>()
        private const val SCREENSHOT_DIFF_THRESHOLD = 0.005
        private const val CHUNK_SIZE = 1024L * 1024L * 3L
    }
}
