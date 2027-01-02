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
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

class UsbAoaHostTransport(
    private val context: Context,
    private val onLog: (String) -> Unit = {}
) : HostTransportClient {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.slamzy.portal.host.USB_AOA_PERMISSION"
        private const val GOOGLE_VENDOR_ID = 0x18D1
        private val AOA_PRODUCT_IDS = setOf(0x2D00, 0x2D01, 0x2D02, 0x2D03, 0x2D04, 0x2D05)
        private const val AOA_GET_PROTOCOL = 51
        private const val AOA_SEND_STRING = 52
        private const val AOA_START_ACCESSORY = 53
        private const val USB_TIMEOUT_MS = 1500
        private const val MAX_BULK_WRITE_CHUNK_BYTES = 16_000
    }

    override val mode: TransportMode = TransportMode.USB_AOA

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        val manager = usbManager ?: return@withContext false
        manager.deviceList.values.isNotEmpty()
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        val manager = usbManager ?: throw IOException("UsbManager unavailable")
        val initialDevice = selectCandidateDevice(manager)
            ?: throw IOException("No USB-C device attached for AOA 2.0")

        onLog(
            "USB: Found device ${initialDevice.deviceName} " +
                "(vid=0x${initialDevice.vendorId.toString(16)}, pid=0x${initialDevice.productId.toString(16)})"
        )
        ensurePermission(manager, initialDevice)

        val accessoryDevice = if (isAoaAccessoryDevice(initialDevice)) {
            onLog("USB: Device already in AOA accessory mode")
            initialDevice
        } else {
            onLog("USB: Initiating AOA 2.0 control handshake (51/52/53)...")
            initiateAoaHandshake(manager, initialDevice)
            onLog("USB: Waiting for AOA accessory re-enumeration...")
            awaitAccessoryReenumeration(manager)
        }

        onLog(
            "USB: AOA device ready (vid=0x${accessoryDevice.vendorId.toString(16)}, " +
                "pid=0x${accessoryDevice.productId.toString(16)}, interfaces=${accessoryDevice.interfaceCount})"
        )
        ensurePermission(manager, accessoryDevice)
        openBulkChannel(manager, accessoryDevice)
    }

    private fun selectCandidateDevice(manager: UsbManager): UsbDevice? {
        val devices = manager.deviceList.values
        return devices.firstOrNull { isAoaAccessoryDevice(it) } ?: devices.firstOrNull()
    }

    private fun isAoaAccessoryDevice(device: UsbDevice): Boolean {
        return device.vendorId == GOOGLE_VENDOR_ID && device.productId in AOA_PRODUCT_IDS
    }

    private suspend fun ensurePermission(manager: UsbManager, device: UsbDevice) {
        if (manager.hasPermission(device)) return

        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_USB_PERMISSION) return
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                deferred.complete(granted)
            }
        }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        try {
            onLog("USB: Requesting permission for ${device.deviceName}...")
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(context.packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(context, 0, permIntent, flags)
            manager.requestPermission(device, pendingIntent)

            val granted = withTimeoutOrNull(15_000L) {
                while (!deferred.isCompleted && !manager.hasPermission(device)) {
                    delay(200L)
                }
                if (deferred.isCompleted) deferred.await() else manager.hasPermission(device)
            } ?: manager.hasPermission(device)
            if (!granted && !manager.hasPermission(device)) {
                throw IOException("USB host permission denied for ${device.deviceName}")
            }
            onLog("USB: Permission granted for ${device.deviceName}")
        } finally {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
        }
    }

    private fun initiateAoaHandshake(manager: UsbManager, device: UsbDevice) {
        val conn = manager.openDevice(device)
            ?: throw IOException("Failed to open USB device ${device.deviceName}")
        try {
            val protoBuf = ByteArray(2)
            val protoLen = conn.controlTransfer(
                UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR,
                AOA_GET_PROTOCOL,
                0,
                0,
                protoBuf,
                protoBuf.size,
                USB_TIMEOUT_MS
            )
            val aoaVersion = if (protoLen >= 2) {
                (protoBuf[0].toInt() and 0xFF) or ((protoBuf[1].toInt() and 0xFF) shl 8)
            } else {
                0
            }
            if (aoaVersion < 1) {
                throw IOException("Attached USB device does not report AOA protocol support (ver=$aoaVersion)")
            }

            sendAoaString(conn, 0, ConnectionConstants.AOA_MANUFACTURER)
            sendAoaString(conn, 1, ConnectionConstants.AOA_MODEL)
            sendAoaString(conn, 2, ConnectionConstants.AOA_DESCRIPTION)
            sendAoaString(conn, 3, ConnectionConstants.AOA_VERSION)
            sendAoaString(conn, 4, ConnectionConstants.AOA_URI)
            sendAoaString(conn, 5, ConnectionConstants.AOA_SERIAL)

            val startResult = conn.controlTransfer(
                UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
                AOA_START_ACCESSORY,
                0,
                0,
                null,
                0,
                USB_TIMEOUT_MS
            )
            if (startResult < 0) {
                throw IOException("AOA controlTransfer(53) start accessory failed: $startResult")
            }
        } finally {
            conn.close()
        }
    }

    private fun sendAoaString(conn: UsbDeviceConnection, index: Int, value: String) {
        val bytes = (value + "\u0000").toByteArray(StandardCharsets.UTF_8)
        val res = conn.controlTransfer(
            UsbConstants.USB_DIR_OUT or UsbConstants.USB_TYPE_VENDOR,
            AOA_SEND_STRING,
            0,
            index,
            bytes,
            bytes.size,
            USB_TIMEOUT_MS
        )
        if (res < 0) {
            throw IOException("AOA controlTransfer(52, idx=$index) failed: $res")
        }
    }

    private suspend fun awaitAccessoryReenumeration(manager: UsbManager): UsbDevice {
        repeat(30) {
            val found = manager.deviceList.values.firstOrNull { isAoaAccessoryDevice(it) }
            if (found != null) return found
            delay(150L)
        }
        throw IOException("Timed out waiting for USB AOA 2.0 device re-enumeration")
    }

    private fun openBulkChannel(manager: UsbManager, device: UsbDevice): TransportChannel {
        val conn = manager.openDevice(device)
            ?: throw IOException("Unable to open AOA USB device")

        var selectedInterface: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        var selectedPriority = -1

        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var candidateIn: UsbEndpoint? = null
            var candidateOut: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && candidateIn == null) {
                        candidateIn = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_OUT && candidateOut == null) {
                        candidateOut = ep
                    }
                }
            }
            if (candidateIn != null && candidateOut != null) {
                val isAdbInterface =
                    intf.interfaceClass == 255 && intf.interfaceSubclass == 66 && intf.interfaceProtocol == 1
                val isExactAoaInterface =
                    intf.interfaceClass == 255 && intf.interfaceSubclass == 255 && intf.interfaceProtocol == 0
                val priority = when {
                    isExactAoaInterface -> 3
                    !isAdbInterface -> 2
                    else -> 1
                }
                onLog(
                    "USB: Inspecting intf#${intf.id} " +
                        "(class=${intf.interfaceClass}/${intf.interfaceSubclass}/${intf.interfaceProtocol}, prio=$priority)"
                )
                if (priority > selectedPriority) {
                    selectedPriority = priority
                    selectedInterface = intf
                    inEp = candidateIn
                    outEp = candidateOut
                }
            }
        }

        val intf = selectedInterface ?: run {
            conn.close()
            throw IOException("No bulk IN/OUT interface found on AOA device")
        }

        if (!conn.claimInterface(intf, true)) {
            conn.close()
            throw IOException("Failed to claim AOA bulk USB interface #${intf.id}")
        }

        onLog(
            "USB: Claimed AOA intf#${intf.id} " +
                "(IN=0x${inEp!!.address.toString(16)} OUT=0x${outEp!!.address.toString(16)})"
        )

        return UsbAoaBulkChannel(
            context = context,
            device = device,
            connection = conn,
            usbInterface = intf,
            inEndpoint = inEp,
            outEndpoint = outEp,
            onLog = onLog
        )
    }

    private class UsbAoaBulkChannel(
        private val context: Context,
        private val device: UsbDevice,
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        private val inEndpoint: UsbEndpoint,
        private val outEndpoint: UsbEndpoint,
        private val onLog: (String) -> Unit
    ) : TransportChannel {

        override val mode: TransportMode = TransportMode.USB_AOA

        private val sendMutex = Mutex()
        private val recvMutex = Mutex()
        private val outLock = Any()
        private val firstInboundReceived = java.util.concurrent.atomic.AtomicBoolean(false)
        private var readySyncThread: Thread? = null

        @Volatile
        private var closed = false

        private val detachReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                val detached: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (detached == null || detached.deviceId == device.deviceId) {
                    closeSync()
                }
            }
        }

        private val bulkInputStream = object : InputStream() {
            private val transferBuf = ByteArray(16384)
            private var pos = 0
            private var limit = 0

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (closed || Thread.currentThread().isInterrupted) return -1
                if (pos >= limit) {
                    var n = -1
                    var timeoutMisses = 0
                    while (!closed && !Thread.currentThread().isInterrupted) {
                        n = connection.bulkTransfer(inEndpoint, transferBuf, transferBuf.size, 1000)
                        if (n > 0) {
                            if (firstInboundReceived.compareAndSet(false, true)) {
                                val preview = (0 until minOf(n, 4)).joinToString(" ") {
                                    String.format("%02x", transferBuf[it])
                                }
                                onLog("USB: AOA first IN packet received ($n bytes: $preview)")
                            }
                            pos = 0
                            limit = n
                            break
                        } else {
                            timeoutMisses++
                            if (timeoutMisses == 1 || timeoutMisses == 5) {
                                onLog("USB: AOA IN bulkTransfer returned $n (attempt #$timeoutMisses)")
                            }
                        }
                    }
                    if (closed || Thread.currentThread().isInterrupted || n <= 0) return -1
                }
                val available = limit - pos
                val toCopy = minOf(available, len)
                System.arraycopy(transferBuf, pos, b, off, toCopy)
                pos += toCopy
                return toCopy
            }
        }

        init {
            ContextCompat.registerReceiver(
                context,
                detachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                ContextCompat.RECEIVER_EXPORTED
            )
            // Periodically emit 4-byte Host-first ready magic ("SLMZ") until Node replies with
            // its first inbound bytes (AUTH_CHALLENGE), preventing any timing deadlock regardless
            // of how long Node takes to open /dev/usb_accessory after ACCESSORY=START.
            val sync = Thread({
                val readyMagic = byteArrayOf(0x53, 0x4C, 0x4D, 0x5A)
                var sentCount = 0
                val deadline = System.currentTimeMillis() + 14_000L
                while (!closed && !firstInboundReceived.get() && System.currentTimeMillis() < deadline) {
                    val written = runCatching {
                        synchronized(outLock) {
                            if (firstInboundReceived.get() || closed) -1
                            else connection.bulkTransfer(outEndpoint, readyMagic, readyMagic.size, 500)
                        }
                    }.getOrDefault(-1)
                    if (written == readyMagic.size) {
                        sentCount++
                        if (sentCount == 1) {
                            onLog("USB: AOA ready magic ('SLMZ') sent; awaiting Node AUTH_CHALLENGE...")
                        }
                    }
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "slamzy-aoa-ready-sync").apply { isDaemon = true }
            readySyncThread = sync
            sync.start()
        }

        override val isConnected: Boolean
            get() = !closed

        override suspend fun sendFrame(frame: PortalFrame): Boolean = withContext(Dispatchers.IO) {
            if (closed) return@withContext false
            firstInboundReceived.set(true)
            sendMutex.withLock {
                try {
                    val data = frame.encode()
                    var offset = 0
                    while (offset < data.size && !closed) {
                        val chunkLen = minOf(MAX_BULK_WRITE_CHUNK_BYTES, data.size - offset)
                        val chunk = if (offset == 0 && chunkLen == data.size) {
                            data
                        } else {
                            data.copyOfRange(offset, offset + chunkLen)
                        }
                        val written = synchronized(outLock) {
                            connection.bulkTransfer(outEndpoint, chunk, chunk.size, 2000)
                        }
                        if (written <= 0) {
                            onLog("USB: AOA OUT bulkTransfer failed ($written)")
                            closeSync()
                            return@withLock false
                        }
                        offset += written
                    }
                    true
                } catch (_: Throwable) {
                    closeSync()
                    false
                }
            }
        }

        override suspend fun receiveFrame(): PortalFrame? = recvMutex.withLock {
            if (closed) return@withLock null
            runInterruptible(Dispatchers.IO) {
                try {
                    PortalFrame.readFromStream(bulkInputStream)
                } catch (_: Throwable) {
                    closeSync()
                    null
                }
            }
        }

        override suspend fun close() {
            withContext(Dispatchers.IO) {
                closeSync()
            }
        }

        private fun closeSync() {
            if (closed) return
            closed = true
            firstInboundReceived.set(true)
            readySyncThread?.interrupt()
            readySyncThread = null
            try {
                context.unregisterReceiver(detachReceiver)
            } catch (_: Throwable) {
            }
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: Throwable) {
            }
            try {
                connection.close()
            } catch (_: Throwable) {
            }
        }
    }
}
