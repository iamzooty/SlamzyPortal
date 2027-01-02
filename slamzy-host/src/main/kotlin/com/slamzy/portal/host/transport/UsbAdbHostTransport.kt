package com.slamzy.portal.host.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Base64
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.ArrayDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as lockWith

internal object AdbUsbProtocol {
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257

    const val AUTH_TYPE_TOKEN = 1
    const val AUTH_TYPE_SIGNATURE = 2
    const val AUTH_TYPE_RSAPUBLICKEY = 3

    const val ADB_VERSION = 0x01000000
    const val ADB_MAXDATA = 256 * 1024
    const val HEADER_BYTES = 24
    const val RSA_KEY_WORDS = 64

    private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    )

    data class Packet(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    fun payloadChecksum(payload: ByteArray): Int {
        var sum = 0
        for (b in payload) {
            sum += (b.toInt() and 0xFF)
        }
        return sum
    }

    fun encodeHeader(command: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(payload.size)
        buf.putInt(payloadChecksum(payload))
        buf.putInt(command xor -1)
        return buf.array()
    }

    fun decodeHeader(headerBytes: ByteArray): Header {
        require(headerBytes.size == HEADER_BYTES) { "Expected $HEADER_BYTES-byte ADB header" }
        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val dataLen = buf.int
        val dataCheck = buf.int
        val magic = buf.int
        require(magic == (cmd xor -1)) {
            "Invalid ADB packet magic: cmd=0x${cmd.toString(16)} magic=0x${magic.toString(16)}"
        }
        require(dataLen in 0..(1024 * 1024)) { "Invalid ADB data length: $dataLen" }
        return Header(cmd, arg0, arg1, dataLen, dataCheck)
    }

    data class Header(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val dataLength: Int,
        val dataChecksum: Int
    )

    fun encodeAndroidAdbPublicKeyStruct(publicKey: RSAPublicKey): ByteArray {
        val n = publicKey.modulus
        val e = publicKey.publicExponent.toInt()
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0 = n.mod(r32)
        val n0Inv = r32.subtract(n0.modInverse(r32)).mod(r32).toInt()
        val rr = BigInteger.ONE.shiftLeft(RSA_KEY_WORDS * 32 * 2).mod(n)

        val out = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(RSA_KEY_WORDS)
        out.putInt(n0Inv)

        var remN = n
        for (i in 0 until RSA_KEY_WORDS) {
            out.putInt(remN.mod(r32).toInt())
            remN = remN.shiftRight(32)
        }

        var remRr = rr
        for (i in 0 until RSA_KEY_WORDS) {
            out.putInt(remRr.mod(r32).toInt())
            remRr = remRr.shiftRight(32)
        }

        out.putInt(e)
        return out.array()
    }

    fun signToken(keyPair: KeyPair, token: ByteArray): ByteArray {
        val sig = Signature.getInstance("NONEwithRSA")
        sig.initSign(keyPair.private)
        sig.update(SHA1_DIGEST_INFO_PREFIX)
        sig.update(token)
        return sig.sign()
    }
}

/**
 * Non-blocking-enqueue bounded byte queue replacing PipedInputStream/PipedOutputStream.
 * Ensures the USB reader thread is NEVER blocked by slow frame consumers, so ADB A_OKAY
 * flow-control packets are always processed immediately without deadlocking.
 */
internal class AdbInboundByteQueue(
    private val maxBufferedBytes: Int = 4 * 1024 * 1024
) : InputStream() {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var bufferedBytes = 0
    private var closed = false
    @Volatile
    var droppedChunks: Long = 0L
        private set

    fun enqueueNonBlocking(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        lock.lockWith {
            if (closed) return false
            if (bufferedBytes + bytes.size > maxBufferedBytes) {
                droppedChunks++
                return false
            }
            chunks.addLast(bytes)
            bufferedBytes += bytes.size
            notEmpty.signalAll()
            return true
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        lock.lockWith {
            while (chunks.isEmpty() && !closed) {
                try {
                    notEmpty.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
            }
            if (chunks.isEmpty()) return -1

            var totalCopied = 0
            while (totalCopied < len && chunks.isNotEmpty()) {
                val head = chunks.first()
                val avail = head.size - headOffset
                val toCopy = minOf(avail, len - totalCopied)
                System.arraycopy(head, headOffset, b, off + totalCopied, toCopy)
                headOffset += toCopy
                bufferedBytes -= toCopy
                totalCopied += toCopy
                if (headOffset >= head.size) {
                    chunks.removeFirst()
                    headOffset = 0
                }
            }
            return totalCopied
        }
    }

    override fun available(): Int = lock.lockWith { bufferedBytes }

    override fun close() {
        lock.lockWith {
            closed = true
            notEmpty.signalAll()
        }
    }
}

internal interface AdbUsbLink {
    fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray)
    fun readPacket(timeoutMs: Int): AdbUsbProtocol.Packet?
    fun close()
}

internal class DirectUsbAdbChannel(
    private val link: AdbUsbLink,
    private val keyPair: KeyPair,
    private val targetPort: Int,
    private val onLog: (String) -> Unit = {},
    maxBufferedBytes: Int = 4 * 1024 * 1024
) : TransportChannel {

    override val mode: TransportMode = TransportMode.USB_ADB

    private val closed = AtomicBoolean(false)
    private val sendMutex = Mutex()
    private val recvMutex = Mutex()
    private val writeOkaySemaphore = Semaphore(0)
    private val inboundQueue = AdbInboundByteQueue(maxBufferedBytes = maxBufferedBytes)

    @Volatile
    private var localId = 1

    @Volatile
    private var remoteId = 0

    @Volatile
    private var maxData = 16384

    private var readerThread: Thread? = null

    override val isConnected: Boolean
        get() = !closed.get() && remoteId != 0

    fun openTunnel() {
        onLog("ADB-USB: Sending CNXN...")
        link.writePacket(
            AdbUsbProtocol.A_CNXN,
            AdbUsbProtocol.ADB_VERSION,
            AdbUsbProtocol.ADB_MAXDATA,
            "host::slamzy-host\u0000".toByteArray(StandardCharsets.UTF_8)
        )

        var cnxnReceived = false
        var sentSignature = false
        var sentPublicKey = false
        val authDeadline = System.currentTimeMillis() + 30_000L

        while (System.currentTimeMillis() < authDeadline) {
            val pkt = link.readPacket(timeoutMs = 2000) ?: continue
            when (pkt.command) {
                AdbUsbProtocol.A_CNXN -> {
                    maxData = pkt.arg1.coerceIn(4096, 65536)
                    cnxnReceived = true
                    onLog("ADB-USB: Connected to adbd (maxData=$maxData)")
                    break
                }
                AdbUsbProtocol.A_AUTH -> {
                    if (pkt.arg0 == AdbUsbProtocol.AUTH_TYPE_TOKEN) {
                        if (!sentSignature) {
                            sentSignature = true
                            onLog("ADB-USB: Signing auth token...")
                            val sig = AdbUsbProtocol.signToken(keyPair, pkt.payload)
                            link.writePacket(
                                AdbUsbProtocol.A_AUTH,
                                AdbUsbProtocol.AUTH_TYPE_SIGNATURE,
                                0,
                                sig
                            )
                        } else if (!sentPublicKey) {
                            sentPublicKey = true
                            onLog("ADB-USB: Sending RSA public key — tap 'Allow USB Debugging' on Compute phone!")
                            val pubStruct = AdbUsbProtocol.encodeAndroidAdbPublicKeyStruct(
                                keyPair.public as RSAPublicKey
                            )
                            val pubB64 = Base64.encodeToString(pubStruct, Base64.NO_WRAP)
                            val pubPayload = "$pubB64 slamzy-host@android\u0000"
                                .toByteArray(StandardCharsets.UTF_8)
                            link.writePacket(
                                AdbUsbProtocol.A_AUTH,
                                AdbUsbProtocol.AUTH_TYPE_RSAPUBLICKEY,
                                0,
                                pubPayload
                            )
                        }
                    }
                }
            }
        }

        if (!cnxnReceived) {
            throw IOException("ADB-USB CNXN handshake timed out (approve 'Allow USB debugging' on Compute phone)")
        }

        onLog("ADB-USB: Opening tcp:$targetPort on Compute node...")
        link.writePacket(
            AdbUsbProtocol.A_OPEN,
            localId,
            0,
            "tcp:$targetPort\u0000".toByteArray(StandardCharsets.UTF_8)
        )

        val openDeadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < openDeadline) {
            val pkt = link.readPacket(timeoutMs = 1500) ?: continue
            if (pkt.command == AdbUsbProtocol.A_OKAY && pkt.arg1 == localId) {
                remoteId = pkt.arg0
                onLog("ADB-USB: Tunnel tcp:$targetPort opened (remoteId=$remoteId)!")
                break
            } else if (pkt.command == AdbUsbProtocol.A_CLSE && pkt.arg1 == localId) {
                throw IOException(
                    "Compute node refused tcp:$targetPort — ensure Node daemon is running."
                )
            }
        }

        if (remoteId == 0) {
            throw IOException("Timed out opening ADB tcp:$targetPort stream on Compute node")
        }

        writeOkaySemaphore.release()
        val thread = Thread(::usbReadLoop, "slamzy-adb-usb-reader")
        readerThread = thread
        thread.start()
    }

    private fun usbReadLoop() {
        try {
            while (!closed.get()) {
                val pkt = link.readPacket(timeoutMs = 500) ?: continue
                when (pkt.command) {
                    AdbUsbProtocol.A_WRTE -> {
                        if (pkt.arg1 == localId && pkt.payload.isNotEmpty()) {
                            inboundQueue.enqueueNonBlocking(pkt.payload)
                        }
                        link.writePacket(AdbUsbProtocol.A_OKAY, localId, pkt.arg0, ByteArray(0))
                    }
                    AdbUsbProtocol.A_OKAY -> {
                        if (pkt.arg1 == localId) {
                            writeOkaySemaphore.release()
                        }
                    }
                    AdbUsbProtocol.A_CLSE -> {
                        if (pkt.arg1 == localId) {
                            closeSync()
                            break
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            closeSync()
        }
    }

    override suspend fun sendFrame(frame: PortalFrame): Boolean = sendMutex.withLock {
        if (!isConnected) return@withLock false
        runInterruptible(Dispatchers.IO) {
            try {
                val data = frame.encode()
                val chunkLimit = minOf(maxData, 16000)
                var offset = 0
                while (offset < data.size && isConnected) {
                    if (!writeOkaySemaphore.tryAcquire(5, TimeUnit.SECONDS)) {
                        closeSync()
                        return@runInterruptible false
                    }
                    val len = minOf(chunkLimit, data.size - offset)
                    val chunk = if (offset == 0 && len == data.size) {
                        data
                    } else {
                        data.copyOfRange(offset, offset + len)
                    }
                    link.writePacket(AdbUsbProtocol.A_WRTE, localId, remoteId, chunk)
                    offset += len
                }
                true
            } catch (_: Throwable) {
                closeSync()
                false
            }
        }
    }

    override suspend fun receiveFrame(): PortalFrame? = recvMutex.withLock {
        if (!isConnected) return@withLock null
        runInterruptible(Dispatchers.IO) {
            try {
                PortalFrame.readFromStream(inboundQueue)
            } catch (_: Throwable) {
                closeSync()
                null
            }
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) { closeSync() }
    }

    private fun closeSync() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            if (remoteId != 0) {
                link.writePacket(AdbUsbProtocol.A_CLSE, localId, remoteId, ByteArray(0))
            }
        }
        writeOkaySemaphore.release(4)
        runCatching { inboundQueue.close() }
        runCatching { link.close() }
        readerThread?.interrupt()
        readerThread = null
    }
}

class UsbAdbHostTransport(
    private val context: Context? = null,
    private val host: String = "127.0.0.1",
    private val port: Int = ConnectionConstants.ADB_FORWARD_PORT,
    private val onLog: (String) -> Unit = {}
) : HostTransportClient {

    companion object {
        private const val ACTION_USB_ADB_PERMISSION = "com.slamzy.portal.host.USB_ADB_PERMISSION"
        private const val ADB_CLASS = 255
        private const val ADB_SUBCLASS = 66
        private const val ADB_PROTOCOL = 1
    }

    override val mode: TransportMode = TransportMode.USB_ADB

    private val usbManager: UsbManager? =
        context?.getSystemService(Context.USB_SERVICE) as? UsbManager

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        if (isLocalForwardReachable()) return@withContext true
        findAdbUsbDevice() != null
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        // 1. Fast path: PC-bridged `adb forward tcp:38402 tcp:38402` if active
        if (isLocalForwardReachable()) {
            onLog("ADB: Connected via localhost forward $host:$port")
            return@withContext SocketTransportChannel.connectTcp(
                mode = TransportMode.USB_ADB,
                host = host,
                port = port,
                timeoutMs = 2000
            )
        }

        // 2. Direct phone-to-phone ADB-over-USB via Android UsbManager (no PC needed)
        val ctx = context ?: throw IOException(
            "ADB-over-USB tunnel not reachable at $host:$port (no Android Context for direct USB ADB)"
        )
        val manager = usbManager ?: throw IOException("UsbManager unavailable for direct ADB-over-USB")
        val target = findAdbUsbDevice() ?: throw IOException(
            "No USB device with ADB interface (class 255/66/1) found and localhost:$port is closed. " +
                "Enable USB Debugging on Compute phone or run 'adb forward tcp:$port tcp:$port'."
        )

        onLog(
            "ADB-USB: Found ADB device ${target.device.deviceName} " +
                "(vid=0x${target.device.vendorId.toString(16)}, pid=0x${target.device.productId.toString(16)}, intf#${target.usbInterface.id})"
        )
        ensurePermission(ctx, manager, target.device)

        val conn = manager.openDevice(target.device)
            ?: throw IOException("Failed to open USB device for direct ADB-over-USB")
        if (!conn.claimInterface(target.usbInterface, true)) {
            conn.close()
            throw IOException("Failed to claim USB ADB interface #${target.usbInterface.id}")
        }

        val keyPair = loadOrCreateAdbKeyPair(ctx)
        val usbLink = AndroidUsbAdbLink(
            connection = conn,
            usbInterface = target.usbInterface,
            inEndpoint = target.inEndpoint,
            outEndpoint = target.outEndpoint
        )
        val channel = DirectUsbAdbChannel(
            link = usbLink,
            keyPair = keyPair,
            targetPort = port,
            onLog = onLog
        )
        try {
            channel.openTunnel()
            channel
        } catch (t: Throwable) {
            channel.close()
            throw t
        }
    }

    private fun isLocalForwardReachable(): Boolean {
        return try {
            Socket().use { probe ->
                probe.connect(InetSocketAddress(host, port), 250)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private data class AdbUsbTarget(
        val device: UsbDevice,
        val usbInterface: UsbInterface,
        val inEndpoint: UsbEndpoint,
        val outEndpoint: UsbEndpoint
    )

    private fun findAdbUsbDevice(): AdbUsbTarget? {
        val manager = usbManager ?: return null
        for (device in manager.deviceList.values) {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == ADB_CLASS &&
                    intf.interfaceSubclass == ADB_SUBCLASS &&
                    intf.interfaceProtocol == ADB_PROTOCOL
                ) {
                    var inEp: UsbEndpoint? = null
                    var outEp: UsbEndpoint? = null
                    for (e in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                            if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
                        }
                    }
                    if (inEp != null && outEp != null) {
                        return AdbUsbTarget(device, intf, inEp, outEp)
                    }
                }
            }
        }
        return null
    }

    private suspend fun ensurePermission(ctx: Context, manager: UsbManager, device: UsbDevice) {
        if (manager.hasPermission(device)) return
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_ADB_PERMISSION) return
                deferred.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(
            ctx,
            receiver,
            IntentFilter(ACTION_USB_ADB_PERMISSION),
            ContextCompat.RECEIVER_EXPORTED
        )
        try {
            onLog("ADB-USB: Requesting USB permission...")
            val permIntent = Intent(ACTION_USB_ADB_PERMISSION).apply {
                setPackage(ctx.packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            manager.requestPermission(device, PendingIntent.getBroadcast(ctx, 1, permIntent, flags))
            val granted = withTimeoutOrNull(15_000L) {
                while (!deferred.isCompleted && !manager.hasPermission(device)) {
                    delay(200L)
                }
                if (deferred.isCompleted) deferred.await() else manager.hasPermission(device)
            } ?: manager.hasPermission(device)
            if (!granted && !manager.hasPermission(device)) {
                throw IOException("USB permission denied for direct ADB-over-USB")
            }
        } finally {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }

    private fun loadOrCreateAdbKeyPair(ctx: Context): KeyPair {
        val privFile = File(ctx.filesDir, "slamzy_adb_rsa.priv")
        val pubFile = File(ctx.filesDir, "slamzy_adb_rsa.pub")
        if (privFile.exists() && pubFile.exists()) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                return KeyPair(pub, priv)
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val generated = kpg.generateKeyPair()
        runCatching {
            privFile.writeBytes(generated.private.encoded)
            pubFile.writeBytes(generated.public.encoded)
        }
        return generated
    }

    private class AndroidUsbAdbLink(
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        private val inEndpoint: UsbEndpoint,
        private val outEndpoint: UsbEndpoint
    ) : AdbUsbLink {
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        override fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            synchronized(writeLock) {
                val header = AdbUsbProtocol.encodeHeader(command, arg0, arg1, payload)
                bulkWriteExact(header)
                if (payload.isNotEmpty()) {
                    bulkWriteExact(payload)
                }
            }
        }

        private fun bulkWriteExact(data: ByteArray) {
            var offset = 0
            while (offset < data.size && !closed.get()) {
                val chunkLen = minOf(16000, data.size - offset)
                val chunk = if (offset == 0 && chunkLen == data.size) {
                    data
                } else {
                    data.copyOfRange(offset, offset + chunkLen)
                }
                val written = connection.bulkTransfer(outEndpoint, chunk, chunk.size, 3000)
                if (written <= 0) {
                    throw IOException("ADB-USB bulkTransfer OUT failed ($written)")
                }
                offset += written
            }
        }

        override fun readPacket(timeoutMs: Int): AdbUsbProtocol.Packet? {
            val headerBuf = ByteArray(AdbUsbProtocol.HEADER_BYTES)
            val headerRead = connection.bulkTransfer(inEndpoint, headerBuf, headerBuf.size, timeoutMs)
            if (headerRead <= 0) return null
            if (headerRead < AdbUsbProtocol.HEADER_BYTES) {
                var off = headerRead
                while (off < AdbUsbProtocol.HEADER_BYTES && !closed.get()) {
                    val rem = ByteArray(AdbUsbProtocol.HEADER_BYTES - off)
                    val n = connection.bulkTransfer(inEndpoint, rem, rem.size, 1500)
                    if (n <= 0) return null
                    System.arraycopy(rem, 0, headerBuf, off, n)
                    off += n
                }
            }
            val header = AdbUsbProtocol.decodeHeader(headerBuf)
            val payload = ByteArray(header.dataLength)
            var offset = 0
            while (offset < header.dataLength && !closed.get()) {
                val chunkSize = minOf(16384, header.dataLength - offset)
                val tmp = ByteArray(chunkSize)
                val n = connection.bulkTransfer(inEndpoint, tmp, chunkSize, 2000)
                if (n <= 0) {
                    throw IOException("ADB-USB truncated payload ($offset/${header.dataLength})")
                }
                System.arraycopy(tmp, 0, payload, offset, n)
                offset += n
            }
            return AdbUsbProtocol.Packet(header.command, header.arg0, header.arg1, payload)
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        }
    }
}
