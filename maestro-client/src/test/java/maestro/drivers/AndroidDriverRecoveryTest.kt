package maestro.drivers

import com.google.common.truth.Truth.assertThat
import io.grpc.Status
import maestro.KeyCode
import maestro.MaestroException
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.system.measureTimeMillis

class AndroidDriverRecoveryTest {

    private var box = FakeBox()

    private var owner: AutoCloseable? = null

    @AfterEach
    fun tearDown() {
        box.shutdown()
        owner?.close()
    }

    @Test
    fun `gives up on a device that never comes back, then fails fast`() = within(20) {
        val driver = openDriver()
        box.goOffline()

        assertThrows<MaestroException.DriverTimeout> { driver.deviceInfo() }
        val followUp = measureTimeMillis {
            assertThrows<MaestroException.DriverTimeout> { driver.takeScreenshot(Buffer(), false) }
        }

        assertThat(followUp).isLessThan(OUTAGE_MS / 2)
    }

    @Test
    fun `gives up on a device that accepts commands but never answers`() = within(20) {
        val before = linkThreads()
        val driver = openDriver()
        box.killDriver()
        box.silent = true

        assertThrows<MaestroException.DriverTimeout> { driver.deviceInfo() }

        assertThat(linkThreads() - before).isAtMost(8)
    }

    @Test
    fun `recovers when the device returns after the budget ran out`() = within(20) {
        val driver = openDriver()
        box.goOffline()
        assertThrows<MaestroException.DriverTimeout> { driver.deviceInfo() }

        box.boot()

        assertThat(driver.deviceInfo().widthPixels).isEqualTo(1920)
    }

    @Test
    fun `a box in standby counts as ready`() = within(20) {
        val driver = openDriver()
        box.resumedActivity = ""
        box.goOffline()
        box.boot()

        assertThat(driver.deviceInfo().widthPixels).isEqualTo(1920)
    }

    @Test
    fun `a window service that is not found is not ready`() = within(20) {
        val driver = openDriver()
        box.windowChecks.set(3)
        box.goOffline()
        box.boot()

        driver.deviceInfo()

        assertThat(box.count("service check window")).isEqualTo(4)
    }

    @Test
    fun `an interrupt stops the wait and stays visible`() = within(20) {
        val driver = openDriver()
        box.goOffline()
        var failure: Throwable? = null
        var interrupted = false
        val flow = thread(isDaemon = true) {
            failure = runCatching { driver.deviceInfo() }.exceptionOrNull()
            interrupted = Thread.currentThread().isInterrupted
        }
        Thread.sleep(500)

        flow.interrupt()
        flow.join(1_000)

        assertThat(flow.isAlive).isFalse()
        assertThat(failure).isInstanceOf(InterruptedException::class.java)
        assertThat(interrupted).isTrue()
    }

    @Test
    fun `recovers quickly when only the driver died`() = within(20) {
        val driver = openDriver()
        driver.deviceInfo()

        box.killDriver()

        val elapsed = measureTimeMillis { driver.contentDescriptor(false) }

        assertThat(elapsed).isLessThan(3_000)
    }

    @Test
    fun `a call in flight when the device goes silent is dropped before its deadline`() = within(20) {
        val driver = openDriver()
        driver.contentDescriptor(false)
        box.service.hierarchyFailure = { n ->
            if (n == 2) {
                box.silent = true
                Thread.sleep(1_500)
                box.driverUp = false
                box.silent = false
                Thread.sleep(8_500)
            }
            null
        }

        val elapsed = measureTimeMillis { driver.contentDescriptor(false) }

        assertThat(elapsed).isLessThan(6_000)
        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    @Test
    fun `a call that keeps failing on a healthy box is reconnected at most twice`() = within(20) {
        val driver = openDriver()
        box.service.hierarchyFailure = { Status.UNAVAILABLE.withDescription("Keepalive failed").asException() }

        assertThrows<MaestroException.DriverTimeout> { driver.contentDescriptor(false) }

        assertThat(box.service.hierarchies.get()).isEqualTo(3)
    }

    @Test
    fun `view hierarchy reconnects on UNAVAILABLE without an io exception`() = within(20) {
        val driver = openDriver()
        box.service.hierarchyFailure = { n ->
            Status.UNAVAILABLE.withDescription("Keepalive failed").asException().takeIf { n == 1 }
        }

        driver.contentDescriptor(false)

        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    @Test
    fun `text is not typed again after a lost response`() = within(20) {
        val driver = openDriver()
        box.service.inputFailure = Status.UNAVAILABLE.withDescription("io exception").asException()

        val failure = runCatching { driver.inputText("abc") }.exceptionOrNull()

        assertThat(box.service.typed).containsExactly("abc")
        assertThat(failure).isInstanceOf(MaestroException::class.java)
        assertThat(failure).hasMessageThat().contains("may or may not have run")
        driver.inputText("def")
        assertThat(box.service.typed).containsExactly("abc", "def").inOrder()
    }

    @Test
    fun `a key press waits for a device that is away`() = within(20) {
        val driver = openDriver()
        driver.deviceInfo()
        box.goOffline()
        bootLater()

        driver.pressKey(KeyCode.HOME)

        assertThat(box.count("input keyevent 3")).isEqualTo(1)
    }

    @Test
    fun `a key press that broke midway is not repeated`() = within(20) {
        val driver = openDriver()
        box.breaking += "input keyevent 3"

        val failure = runCatching { driver.pressKey(KeyCode.HOME) }.exceptionOrNull()

        assertThat(box.count("input keyevent 3")).isEqualTo(1)
        assertThat(failure).isInstanceOf(MaestroException::class.java)
    }

    @Test
    fun `back to back calls are not probed and leak no stream`() = within(20) {
        val driver = openDriver()
        driver.deviceInfo()
        val opened = box.streamsOpened.get()

        repeat(5) { driver.deviceInfo() }

        assertThat(box.streamsOpened.get()).isEqualTo(opened)
        // Still open: the instrumentation session and the forwarded gRPC connection
        assertThat(opened - box.streamsClosed.get()).isEqualTo(2)
    }

    @Test
    fun `a slow deviceInfo does not rebuild the driver`() = within(20) {
        val driver = openDriver()
        box.service.slowMs = SLOW_DEVICE_INFO_MS
        box.service.slowDeviceInfos.set(1)

        driver.deviceInfo()

        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `closing the driver stops a reconnect without installing it again`() = within(20) {
        val driver = openDriver()
        box.goOffline()
        val flow = thread(isDaemon = true) { runCatching { driver.deviceInfo() } }
        Thread.sleep(300)
        val installs = box.count("install")

        runCatching { driver.close() }
        box.boot()
        flow.join(1_000)

        assertThat(flow.isAlive).isFalse()
        assertThat(box.instrumentationStarts).isEqualTo(1)
        assertThat(box.count("install")).isEqualTo(installs)
    }

    @Test
    fun `reboot is detected by a new boot id`() = within(20) {
        val driver = openDriver()
        box.onReboot = {
            box.goOffline()
            bootLater()
            FakeBox.Response(dropped = true)
        }

        driver.reboot("com.app", 10_000)

        assertThat(box.instrumentationStarts).isEqualTo(2)
        assertThat(box.count("reboot")).isEqualTo(1)
    }

    @Test
    fun `reboot fails without rebooting when the boot id is unreadable`() = within(20) {
        val driver = openDriver()
        box.bootId = "cat: Permission denied"

        val failure = assertThrows<MaestroException> { driver.reboot("com.app", 3_000) }

        assertThat(failure).hasMessageThat().contains("boot id")
        assertThat(box.count("reboot")).isEqualTo(0)
    }

    @Test
    fun `a refused reboot reports the reason at once`() = within(20) {
        val driver = openDriver()
        box.onReboot = { FakeBox.Response(error = "reboot: Operation not permitted", exitCode = 1) }

        val failure = assertThrows<MaestroException> { driver.reboot("com.app", 5_000) }

        assertThat(failure).hasMessageThat().contains("Operation not permitted")
    }

    @Test
    fun `reboot does not take com_app2 for com_app`() = within(20) {
        val driver = openDriver()
        box.onReboot = {
            box.resumedActivity = "ResumedActivity: ActivityRecord{1 u0 com.app2/.Main t1}"
            box.killDriver()
            box.boot()
            FakeBox.Response(dropped = true)
        }

        val failure = assertThrows<MaestroException.DriverTimeout> { driver.reboot("com.app", 5_000) }

        assertThat(failure).hasMessageThat().contains("never resumed")
    }

    @Test
    fun `reboot gives up within its own timeout`() = within(20) {
        val driver = openDriver()

        val elapsed = measureTimeMillis {
            assertThrows<MaestroException.DriverTimeout> { driver.reboot("com.app", 1_000) }
        }

        assertThat(elapsed).isLessThan(3_000)
    }

    @Test
    fun `mock location providers are enabled again on the new driver`() = within(20) {
        val driver = openDriver()
        driver.setLocation(1.0, 2.0)
        box.killDriver()
        Thread.sleep(200) // Let the channel notice, so that nothing is sent on it

        driver.setLocation(3.0, 4.0)

        assertThat(box.service.mockProviders.get()).isEqualTo(2)
    }

    @Test
    fun `an unreachable network device is dialed again through adb`() = within(20) {
        box.shutdown()
        box = FakeBox(name = "192.168.1.10:5555")
        val driver = openDriver()
        val dialed = mutableListOf<String>()
        driver.link.adbConnect = { dialed += it; box.boot() }
        box.goOffline()

        driver.deviceInfo()

        assertThat(dialed).containsExactly("192.168.1.10:5555")
    }

    @Test
    fun `reboot is a MaestroException on other platforms`() {
        assertThrows<MaestroException> { WebDriver(isStudio = false).reboot("com.app", 1) }
    }

    @Test
    fun `a second session attaches to the driver of the owner`() = within(20) {
        ownerServes()

        val driver = openDriver()

        assertThat(driver.deviceInfo().widthPixels).isEqualTo(1920)
        assertThat(box.count("install")).isEqualTo(0)
        assertThat(box.instrumentationStarts).isEqualTo(0)
    }

    @Test
    fun `a second session waits for an owner that is still starting`() = within(20) {
        ownerServes()
        box.driverUp = false
        later { box.driverUp = true }

        openDriver().deviceInfo()

        assertThat(box.instrumentationStarts).isEqualTo(0)
    }

    @Test
    fun `launchApp in an attached session uses the driver of the owner`() = within(20) {
        ownerServes()

        newDriver().launchApp("com.app", emptyMap())

        assertThat(box.instrumentationStarts).isEqualTo(0)
    }

    @Test
    fun `an attached session waits for the owner to restore the driver`() = within(20) {
        ownerServes()
        val driver = newDriver()
        driver.deviceInfo()
        box.killDriver()
        later { box.driverUp = true }

        driver.deviceInfo()

        assertThat(box.instrumentationStarts).isEqualTo(0)
    }

    @Test
    fun `an attached session takes over when the owner is gone`() = within(20) {
        val owner = ownerServes()
        val driver = newDriver()
        driver.deviceInfo()
        box.killDriver()
        owner.close()

        driver.deviceInfo()

        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `a forwarder of this process is replaced and not taken for an owner`() = within(20) {
        openDriver()

        openDriver().deviceInfo()

        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    @Test
    fun `an attached session recovers shell commands`() = within(20) {
        val driver = newDriver()
        box.goOffline()
        bootLater()

        driver.pressKey(KeyCode.HOME)

        assertThat(box.count("input keyevent 3")).isEqualTo(1)
    }

    @Test
    fun `setting the locale does not start the driver`() = within(20) {
        val driver = newDriver()

        driver.installMaestroDriverApp()
        driver.setDeviceLocale("PT", "pt")
        driver.uninstallMaestroDriverApp()

        assertThat(box.instrumentationStarts).isEqualTo(0)
    }

    @Test
    fun `two threads that lose the device rebuild the driver once`() = within(20) {
        val driver = openDriver()
        driver.deviceInfo()
        box.goOffline()
        bootLater()
        val failures = CopyOnWriteArrayList<Throwable>()

        List(2) {
            thread(isDaemon = true) { runCatching { driver.contentDescriptor(false) }.onFailure { failures += it } }
        }.forEach { it.join() }

        assertThat(failures).isEmpty()
        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    @Test
    fun `calls of another thread do not extend the budget of a rebuild`() = within(20) {
        val driver = openDriver()
        box.service.hierarchyFailure = { Status.UNAVAILABLE.asException() }
        box.windowChecks.set(Int.MAX_VALUE)
        val done = AtomicBoolean()
        val other = thread(isDaemon = true) {
            while (!done.get()) runCatching { driver.stopApp("com.app") }
        }

        val elapsed = try {
            measureTimeMillis {
                assertThrows<MaestroException.DriverTimeout> { driver.contentDescriptor(false) }
            }
        } finally {
            done.set(true)
            other.interrupt()
        }

        other.join(5_000)
        assertThat(other.isAlive).isFalse()
        assertThat(elapsed).isLessThan(OUTAGE_MS * 2)
    }

    @Test
    fun `closing on a silent device is quick and does not uninstall`() = within(20) {
        val driver = openDriver()
        driver.setProxy("localhost", 8080)
        val before = box.commands.size
        box.silent = true

        val elapsed = measureTimeMillis { driver.close() }

        assertThat(elapsed).isLessThan(5_000)
        assertThat(box.commands.drop(before).filter { "uninstall" in it || "http_proxy" in it }).isEmpty()
    }

    @Test
    fun `closing does not wait for a reboot in progress`() = within(20) {
        val driver = openDriver()
        box.resumedActivity = ""
        box.onReboot = { box.goOffline(); box.boot(); FakeBox.Response(dropped = true) }

        assertClosesQuickly(driver, uninstalls = 2) { driver.reboot("com.app", 15_000) }
    }

    @Test
    fun `closing does not wait for a rebuild that waits for the instrumentation`() = within(20) {
        val driver = openDriver()
        driver.link.timeouts = driver.link.timeouts.copy(outageMs = 15_000)
        box.instrumentationWorks = false
        box.killDriver()

        assertClosesQuickly(driver, uninstalls = 2) { driver.deviceInfo() }
    }

    @Test
    fun `closing skips the uninstall when the driver setup is stuck`() = within(20) {
        val driver = newDriver()
        box.onInstall = { Thread.sleep(8_000) }

        assertClosesQuickly(driver, uninstalls = 0, flowEnds = false) { driver.open() }
    }

    private fun assertClosesQuickly(
        driver: AndroidDriver,
        uninstalls: Int,
        flowEnds: Boolean = true,
        flow: () -> Unit,
    ) {
        val running = thread(isDaemon = true) { runCatching(flow) }
        Thread.sleep(700)
        assertThat(running.isAlive).isTrue()
        val before = box.commands.size

        val elapsed = measureTimeMillis { driver.close() }

        assertThat(elapsed).isLessThan(3_000)
        assertThat(box.commands.drop(before).count { "uninstall" in it }).isEqualTo(uninstalls)
        if (flowEnds) {
            running.join(2_000)
            assertThat(running.isAlive).isFalse()
        }
    }

    @Test
    fun `closing uninstalls the driver from a device that answers`() = within(20) {
        val driver = openDriver()
        val before = box.commands.size

        driver.close()

        assertThat(box.commands.drop(before).count { "uninstall" in it }).isEqualTo(2)
    }

    @Test
    fun `the command after a reboot that timed out gets its own budget`() = within(20) {
        val driver = openDriver()
        assertThrows<MaestroException.DriverTimeout> { driver.reboot("com.app", 300) }
        bootLater()

        assertThat(driver.deviceInfo().widthPixels).isEqualTo(1920)
    }

    @Test
    fun `the command after a reboot whose rebuild failed gets its own budget`() = within(20) {
        val driver = openDriver()
        box.windowChecks.set(Int.MAX_VALUE)
        box.onReboot = { box.goOffline(); box.boot(); FakeBox.Response(dropped = true) }
        assertThrows<MaestroException.DriverTimeout> { driver.reboot("com.app", 500) }
        later { box.windowChecks.set(0) }

        assertThat(driver.deviceInfo().widthPixels).isEqualTo(1920)
    }

    @Test
    fun `a missing media file is not a lost device`() = within(20) {
        val driver = openDriver()

        assertThrows<FileNotFoundException> { driver.addMedia(listOf(File("/no/such/file.png"))) }

        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `an action after the owner exits runs once on the rebuilt driver`() = within(20) {
        val owner = ownerServes()
        val driver = openDriver()
        driver.deviceInfo()
        box.dropConnections()
        owner.close()

        driver.inputText("abc")

        assertThat(box.service.typed).containsExactly("abc")
    }

    @Test
    fun `media added after the owner exits arrives complete`() = within(20) {
        val content = Random(1).nextBytes(1_000_000)
        val file = File.createTempFile("media", ".png").apply {
            deleteOnExit()
            writeBytes(content)
        }
        val owner = ownerServes()
        val driver = openDriver()
        driver.deviceInfo()
        box.dropConnections()
        owner.close()

        driver.addMedia(listOf(file))

        val (received, chunks) = box.service.media.single()
        assertThat(received.size()).isEqualTo(content.size)
        assertThat(received.toByteArray()).isEqualTo(content)
        assertThat(chunks).isGreaterThan(1)
    }

    @Test
    fun `a location set after the owner exits enables the mock providers of the new driver`() = within(20) {
        val owner = ownerServes()
        val driver = openDriver()
        val appOpsSentBefore = CopyOnWriteArrayList<Int>()
        box.service.onMockProviders = { appOpsSentBefore += box.count("appops set dev.mobile.maestro") }
        driver.setLocation(1.0, 2.0)
        box.dropConnections()
        owner.close()

        driver.setLocation(3.0, 4.0)

        assertThat(box.service.mockProviders.get()).isEqualTo(2)
        assertThat(appOpsSentBefore).containsExactly(1, 2).inOrder()
    }

    @Test
    fun `a refused location permission is not a lost device`() = within(20) {
        val driver = openDriver()
        box.refused += "pm grant dev.mobile.maestro android.permission.ACCESS_FINE_LOCATION"

        val failure = assertThrows<IOException> { driver.setLocation(1.0, 2.0) }

        assertThat(failure).hasMessageThat().contains("refused")
        assertThat(box.instrumentationStarts).isEqualTo(1)
        assertThat(box.service.mockProviders.get()).isEqualTo(0)
    }

    @Test
    fun `an unsupported media extension is not a lost device`() = within(20) {
        val driver = openDriver()
        val file = File.createTempFile("media", ".txt").apply { deleteOnExit() }

        assertThrows<IllegalArgumentException> { driver.addMedia(listOf(file)) }

        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `reboot dials a network device again when it drops after the restart`() = within(20) {
        box.shutdown()
        box = FakeBox(name = "192.168.1.10:5555")
        val driver = openDriver()
        rebootsAndDropsLater()
        driver.link.adbConnect = {
            box.resumedActivity = "ResumedActivity: ActivityRecord{1 u0 com.app/.Main t1}"
            box.boot()
        }

        driver.reboot("com.app", 5_000)

        assertThat(box.count("reboot")).isEqualTo(1)
    }

    @Test
    fun `reboot says when the device stopped answering after the restart`() = within(20) {
        val driver = openDriver()
        rebootsAndDropsLater()

        val failure = assertThrows<MaestroException.DriverTimeout> { driver.reboot("com.app", 1_500) }

        assertThat(failure).hasMessageThat().contains("stopped answering")
    }

    @Test
    fun `granting permissions does not hang on a silent device`() = within(20) {
        val driver = openDriver()
        box.onPull = {
            box.killDriver()
            box.silent = true
            Thread.sleep(60_000)
        }

        assertThrows<MaestroException.DriverTimeout> { driver.setPermissions("com.app", mapOf("all" to "allow")) }
    }

    @Test
    fun `an apk pull that lost the device is repeated`() = within(20) {
        val driver = openDriver()
        box.onPull = {
            box.onPull = {}
            box.goOffline()
            bootLater()
            throw IOException("closed")
        }

        driver.setPermissions("com.app", mapOf("all" to "allow"))

        assertThat(box.count("pull")).isEqualTo(2)
    }

    @Test
    fun `an unreadable apk on a healthy device is ignored`() = within(20) {
        val driver = openDriver()
        box.onPull = { throw IOException("Sync failed: Permission denied") }

        driver.setPermissions("com.app", mapOf("all" to "allow"))

        assertThat(box.count("pull")).isEqualTo(1)
        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `a slow apk pull is not cut while the device is alive`() = within(20) {
        val driver = openDriver()
        box.onPull = { Thread.sleep(2_500) }

        driver.setPermissions("com.app", mapOf("all" to "allow"))

        assertThat(box.count("pull")).isEqualTo(1)
        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `closing a screen recording does not hang on a silent device`() = within(20) {
        val recording = openDriver().startScreenRecording(Buffer())
        box.silent = true

        assertThrows<IOException> { recording.close() }
    }

    @Test
    fun `a device lost while reading a web view is recovered with a fresh hierarchy`() = within(20) {
        val driver = openWebViewDriver()
        box.onUnixSockets = {
            box.onUnixSockets = { FakeBox.Response() }
            box.goOffline()
            later {
                box.service.hierarchy = webViewWithText("after")
                box.boot()
            }
            FakeBox.Response(dropped = true)
        }

        val texts = driver.contentDescriptor(false).aggregate().mapNotNull { it.attributes["text"] }

        assertThat(texts).contains("after")
        assertThat(texts).doesNotContain("before")
    }

    @Test
    fun `a device that goes silent while reading a web view is recovered`() = within(20) {
        val driver = openWebViewDriver()
        box.onUnixSockets = {
            box.onUnixSockets = { FakeBox.Response() }
            box.killDriver()
            box.silent = true
            thread(isDaemon = true) {
                Thread.sleep(2_000)
                box.silent = false
            }
            FakeBox.Response()
        }

        driver.contentDescriptor(false)

        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    @Test
    fun `a web view failure on a healthy device is thrown as before`() = within(20) {
        val driver = openWebViewDriver()

        box.onUnixSockets = { FakeBox.Response(error = "denied", exitCode = 1) }
        assertThrows<IllegalStateException> { driver.contentDescriptor(false) }
        box.onUnixSockets = { FakeBox.Response(dropped = true) }
        assertThrows<IOException> { driver.contentDescriptor(false) }

        assertThat(box.count("cat /proc/net/unix")).isEqualTo(2)
        assertThat(box.instrumentationStarts).isEqualTo(1)
    }

    @Test
    fun `a slow web page on a live device is not cut and is still read after a rebuild`() = within(20) {
        val driver = openWebViewDriver()
        box.onUnixSockets = { FakeBox.Response("0: 2 0 0 0001 01 1 @webview_devtools_remote_7") }
        val page = """{"id":1,"result":{"result":{"type":"object","value":
            {"attributes":{"text":"web text","bounds":"[0,0][100,100]"},"children":[]}}}}"""
        val description = """{\"visible\":true,\"attached\":true,\"empty\":false,""" +
            """\"screenX\":0,\"screenY\":0,\"width\":100,\"height\":100}"""
        val devTools = MockWebServer()
        devTools.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/json") {
                    return MockResponse().setBody("""[{"description":"$description","webSocketDebuggerUrl":"ws://localhost/page/1"}]""")
                }
                return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        Thread.sleep(2_500)
                        webSocket.send(page)
                    }
                })
            }
        }
        devTools.start()
        box.devToolsPort = devTools.port

        fun webTexts() = driver.contentDescriptor(false).aggregate().mapNotNull { it.attributes["text"] }

        assertThat(webTexts()).contains("web text")
        assertThat(box.instrumentationStarts).isEqualTo(1)
        box.goOffline()
        box.boot()
        assertThat(webTexts()).contains("web text")
        assertThat(box.instrumentationStarts).isEqualTo(2)
    }

    private fun openWebViewDriver(): AndroidDriver {
        box.service.hierarchy = webViewWithText("before")
        return openDriver().apply { setAndroidChromeDevToolsEnabled(true) }
    }

    private fun webViewWithText(text: String) =
        """<hierarchy><node class="android.webkit.WebView" text="$text" bounds="[0,0][1920,1080]"/></hierarchy>"""

    /** The new boot id is seen, then the link drops before the app is resumed. */
    private fun rebootsAndDropsLater() {
        box.resumedActivity = ""
        box.onReboot = {
            box.goOffline()
            box.boot()
            later { box.goOffline() }
            FakeBox.Response(dropped = true)
        }
    }

    /** Another process: its forwarder holds the port and is unknown to the drivers under test. */
    private fun ownerServes(): AutoCloseable {
        box.driverUp = true
        return box.tcpForward(box.hostPort, box.hostPort).also { owner = it }
    }

    private fun linkThreads() = Thread.getAllStackTraces().keys.count { it.name == "maestro-device-link" }

    private fun openDriver() = newDriver().apply { open() }

    private fun newDriver() = AndroidDriver(box, box.hostPort).apply {
        link.timeouts = LinkTimeouts(
            outageMs = OUTAGE_MS,
            graceMs = 5_000,
            callMs = 10_000,
            watchMs = 1_000,
            deviceInfoMs = 500,
            slowDeviceInfoMs = 5_000,
            probeMs = 300,
            pollMs = 50,
            servingProbeMs = 1_000,
            rebootPollMs = 50,
            closeMs = 500,
        )
    }

    private fun bootLater() = later { box.boot() }

    private fun later(action: () -> Unit) {
        thread(isDaemon = true) {
            Thread.sleep(500)
            action()
        }
    }

    private fun within(seconds: Long, block: () -> Unit) =
        assertTimeoutPreemptively(Duration.ofSeconds(seconds), block)

    private companion object {
        const val OUTAGE_MS = 4_000L
        const val SLOW_DEVICE_INFO_MS = 1_000L
    }
}
