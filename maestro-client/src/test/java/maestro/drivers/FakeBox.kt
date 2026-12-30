package maestro.drivers

import com.google.protobuf.ByteString
import dadb.AdbShellPacket
import dadb.AdbStream
import dadb.Dadb
import io.grpc.Server
import io.grpc.ServerBuilder
import io.grpc.stub.StreamObserver
import maestro_android.MaestroAndroid
import maestro_android.MaestroDriverGrpc
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.Sink
import okio.Source
import okio.Timeout
import okio.blackholeSink
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * An Android box behind a fake [Dadb]. The driver talks to it through dadb's real TcpForwarder and a
 * real gRPC server, so a dead forward behaves like the real thing.
 */
class FakeBox(private val name: String = "fake") : Dadb, AutoCloseable {

    @Volatile var online = true
    /** The device accepts streams and never answers, like a box that lost power. */
    @Volatile var silent = false
    @Volatile var driverUp = false
    @Volatile var bootId = "00000000-0000-0000-0000-000000000001"
    @Volatile var windowChecks = AtomicInteger(0)
    @Volatile var resumedActivity = "topResumedActivity=ActivityRecord{1 u0 com.app/.Main t1}"
    @Volatile var onReboot: () -> Response = { goOffline(); Response(dropped = true) }

    @Volatile var onInstall: () -> Unit = {}
    @Volatile var onPull: () -> Unit = {}
    @Volatile var onUnixSockets: () -> Response = { Response() }
    /** Host port of the server behind the devtools sockets. */
    @Volatile var devToolsPort = 0
    @Volatile var instrumentationWorks = true

    /** Commands whose stream breaks after they reached the device. */
    val breaking = CopyOnWriteArrayList<String>()
    /** Commands that exit with an error. */
    val refused = CopyOnWriteArrayList<String>()
    val commands = CopyOnWriteArrayList<String>()
    val streamsOpened = AtomicInteger()
    val streamsClosed = AtomicInteger()
    val hostPort: Int = freeLocalhostPort()
    val service = Service()

    private val server: Server = ServerBuilder.forPort(freeLocalhostPort()).addService(service).build().start()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val released = CountDownLatch(1)

    val instrumentationStarts get() = count("am instrument")

    fun count(prefix: String) = commands.count { it.startsWith(prefix) }

    fun goOffline() {
        online = false
        killDriver()
    }

    fun killDriver() {
        driverUp = false
        dropConnections()
    }

    fun dropConnections() = sockets.forEach { it.close() }

    fun boot(id: Int = 2) {
        bootId = "00000000-0000-0000-0000-00000000000$id"
        online = true
    }

    fun shutdown() {
        released.countDown()
        killDriver()
        server.shutdownNow()
    }

    override fun close() = Unit
    override fun toString() = name
    override fun supportsFeature(feature: String) = true
    override fun install(file: File, vararg options: String) {
        commands += "install"
        onInstall()
    }

    override fun pull(dst: File, remotePath: String) = pull(dst.sink(), remotePath)

    override fun pull(sink: Sink, remotePath: String) {
        if (!online) throw IOException("Command failed (host:transport:$name): device '$name' not found")
        commands += "pull $remotePath"
        if (silent) SilentSource().read(Buffer(), 1)
        onPull()
    }

    override fun open(destination: String): AdbStream {
        if (!online) throw IOException("Command failed (host:transport:$name): device '$name' not found")
        streamsOpened.incrementAndGet()
        if (destination.startsWith("tcp:")) return openTcp(destination)
        if (destination.startsWith("localabstract:")) return connect(devToolsPort)

        val command = destination.substringAfter(":")
        commands += command
        val packets = Buffer()
        val response = if (silent) Response() else respond(command)
        val source: Source = if (silent) SilentSource() else {
            packets.packet(1, response.output.toByteArray())
            packets.packet(2, response.error.toByteArray())
            if (!response.dropped && command !in breaking) packets.packet(3, byteArrayOf(response.exitCode.toByte()))
            packets
        }
        return stream(source.buffer(), blackholeSink().buffer()) {}
    }

    private fun openTcp(destination: String): AdbStream {
        if (silent) SilentSource().read(Buffer(), 1)
        if (!driverUp) throw IOException("Command failed ($destination): closed")
        return connect(server.port)
    }

    private fun connect(port: Int): AdbStream {
        val socket = Socket("localhost", port).also { sockets += it }
        return stream(EofWhenClosed(socket.source()).buffer(), socket.sink().buffer()) { socket.close() }
    }

    private fun respond(command: String): Response = when {
        command in refused -> Response(error = "refused", exitCode = 1)
        command == "reboot" -> onReboot()
        command.startsWith("am instrument") -> Response("INSTRUMENTATION_STATUS: ok").also { driverUp = instrumentationWorks }
        command.startsWith("getprop ro.build.version.sdk") -> Response("30")
        command.startsWith("getprop sys.boot_completed") -> Response("1")
        command.startsWith("pm path android") -> Response("package:/system/framework/framework-res.apk")
        command.startsWith("pm list packages --user 0") -> Response("package:" + command.substringAfterLast(" "))
        command.startsWith("service check window") ->
            Response(if (windowChecks.getAndDecrement() > 0) "Service window: not found" else "Service window: found")
        command.startsWith("cat /proc/sys/kernel/random/boot_id") -> Response(bootId)
        command == "cat /proc/net/unix" -> onUnixSockets()
        command.startsWith("dumpsys activity activities") -> Response(resumedActivity)
        else -> Response("")
    }

    private fun Buffer.packet(id: Int, payload: ByteArray) {
        writeByte(id).writeIntLe(payload.size).write(payload)
    }

    private fun stream(source: BufferedSource, sink: BufferedSink, onClose: () -> Unit) = object : AdbStream {
        private var closed = false
        override val source = source
        override val sink = sink
        override fun close() {
            if (!closed) streamsClosed.incrementAndGet()
            closed = true
            onClose()
        }
    }

    /** The adb server ends the stream of a lost device with an EOF, not with an error. */
    private class EofWhenClosed(private val source: Source) : Source by source {
        override fun read(sink: Buffer, byteCount: Long): Long = try {
            source.read(sink, byteCount)
        } catch (e: IOException) {
            -1
        }
    }

    // A wildcard bind on port 0 may return a port that another program holds on 127.0.0.1 or ::1
    private fun freeLocalhostPort(): Int = generateSequence { ServerSocket(0).use { it.localPort } }.first { port ->
        InetAddress.getAllByName("localhost").all { runCatching { ServerSocket(port, 1, it).close() }.isSuccess }
    }

    private inner class SilentSource : Source {
        override fun read(sink: Buffer, byteCount: Long): Long {
            while (true) {
                try {
                    released.await()
                    throw IOException("closed")
                } catch (e: InterruptedException) {
                    // A socket read ignores interrupts
                }
            }
        }

        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    class Response(val output: String = "", val error: String = "", val exitCode: Int = 0, val dropped: Boolean = false)

    class Service : MaestroDriverGrpc.MaestroDriverImplBase() {
        val typed = CopyOnWriteArrayList<String>()
        val hierarchies = AtomicInteger()
        val mockProviders = AtomicInteger()
        @Volatile var onMockProviders: () -> Unit = {}
        /** Content and number of chunks of every completed addMedia call. */
        val media = CopyOnWriteArrayList<Pair<ByteString, Int>>()
        @Volatile var hierarchy = "<hierarchy/>"
        @Volatile var inputFailure: Throwable? = null
        @Volatile var hierarchyFailure: (Int) -> Throwable? = { null }
        @Volatile var slowDeviceInfos = AtomicInteger(0)
        @Volatile var slowMs = 0L

        override fun deviceInfo(r: MaestroAndroid.DeviceInfoRequest, o: StreamObserver<MaestroAndroid.DeviceInfo>) {
            if (slowDeviceInfos.getAndDecrement() > 0) Thread.sleep(slowMs)
            o.reply(MaestroAndroid.DeviceInfo.newBuilder().setWidthPixels(1920).setHeightPixels(1080).build())
        }

        override fun viewHierarchy(
            r: MaestroAndroid.ViewHierarchyRequest,
            o: StreamObserver<MaestroAndroid.ViewHierarchyResponse>
        ) {
            hierarchyFailure(hierarchies.incrementAndGet())?.let { return o.onError(it) }
            o.reply(MaestroAndroid.ViewHierarchyResponse.newBuilder().setHierarchy(hierarchy).build())
        }

        override fun launchApp(
            r: MaestroAndroid.LaunchAppRequest,
            o: StreamObserver<MaestroAndroid.LaunchAppResponse>
        ) = o.reply(MaestroAndroid.LaunchAppResponse.getDefaultInstance())

        override fun inputText(
            r: MaestroAndroid.InputTextRequest,
            o: StreamObserver<MaestroAndroid.InputTextResponse>
        ) {
            typed += r.text
            inputFailure?.let {
                inputFailure = null
                return o.onError(it)
            }
            o.reply(MaestroAndroid.InputTextResponse.getDefaultInstance())
        }

        override fun addMedia(o: StreamObserver<MaestroAndroid.AddMediaResponse>) =
            object : StreamObserver<MaestroAndroid.AddMediaRequest> {
                private var content = ByteString.EMPTY
                private var chunks = 0

                override fun onNext(request: MaestroAndroid.AddMediaRequest) {
                    content = content.concat(request.payload.data)
                    chunks++
                }

                override fun onError(t: Throwable) = Unit

                override fun onCompleted() {
                    media += content to chunks
                    o.reply(MaestroAndroid.AddMediaResponse.getDefaultInstance())
                }
            }

        override fun enableMockLocationProviders(
            r: MaestroAndroid.EmptyRequest,
            o: StreamObserver<MaestroAndroid.EmptyResponse>
        ) {
            mockProviders.incrementAndGet()
            onMockProviders()
            o.reply(MaestroAndroid.EmptyResponse.getDefaultInstance())
        }

        override fun setLocation(
            r: MaestroAndroid.SetLocationRequest,
            o: StreamObserver<MaestroAndroid.SetLocationResponse>
        ) = o.reply(MaestroAndroid.SetLocationResponse.getDefaultInstance())

        private fun <T> StreamObserver<T>.reply(value: T) {
            onNext(value)
            onCompleted()
        }
    }
}
