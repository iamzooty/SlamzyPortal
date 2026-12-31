package com.slamzy.portal.node.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Primary USB-C AOA 2.0 / ConfigFS gadget server transport on the Compute device (`slamzy-node`).
 *
 * Supports:
 * 1. Android USB Accessory endpoint (`UsbManager.openAccessory` when device is in accessory mode), OR
 * 2. ConfigFS / FunctionFS gadget endpoints (`/dev/usb-ffs/slamzy/ep1` + `ep2`) when configured on rooted Node.
 */
class UsbAoaGadgetTransport(
    private val context: Context,
    private val onStatus: (String) -> Unit = {}
) : NodeTransportServer {

    override val mode: TransportMode = TransportMode.USB_AOA

    private val running = AtomicBoolean(false)
    private val permissionRequested = AtomicBoolean(false)
    @Volatile
    private var lastPermissionRequestMs: Long = 0L
    @Volatile
    private var lastLoggedWaitingMs: Long = 0L
    private var acceptThread: Thread? = null
    private var accessoryPfd: ParcelFileDescriptor? = null
    private var activeChannel: TransportChannel? = null
    private var receiverRegistered = false
    private var onDetachCallback: (() -> Unit)? = null
    private var onErrorCallback: ((Throwable) -> Unit)? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    permissionRequested.set(false)
                    onStatus("AOA: USB Accessory detached")
                    onDetachCallback?.invoke()
                }
                ACTION_USB_ACCESSORY_PERMISSION -> {
                    permissionRequested.set(false)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        onStatus("AOA: USB Accessory permission granted")
                    } else {
                        onStatus("AOA: USB Accessory permission denied by user")
                        onErrorCallback?.invoke(
                            SecurityException("USB Accessory permission denied by user")
                        )
                    }
                }
            }
        }
    }

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        onErrorCallback = onError
        permissionRequested.set(false)
        lastPermissionRequestMs = 0L
        lastLoggedWaitingMs = 0L

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(ACTION_USB_ACCESSORY_PERMISSION)
        }
        ContextCompat.registerReceiver(
            context,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true

        val thread = Thread({
            try {
                onStatus("AOA: Listening for USB Accessory or FunctionFS...")
                while (running.get()) {
                    val channel = tryOpenAccessoryChannel() ?: tryOpenFunctionFsChannel()
                    if (channel != null) {
                        activeChannel = channel
                        onDetachCallback = {
                            runCatching { accessoryPfd?.close() }
                        }
                        onClientConnected(channel)
                        // Wait until channel closes before polling for re-attach
                        while (running.get() && channel.isConnected) {
                            Thread.sleep(250L)
                        }
                        activeChannel = null
                        onStatus("AOA: Channel closed, waiting for Host reconnect...")
                    } else {
                        Thread.sleep(300L)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onError(t)
                }
            }
        }, "slamzy-usb-aoa-server")
        acceptThread = thread
        thread.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        permissionRequested.set(false)
        onErrorCallback = null
        runCatching { accessoryPfd?.close() }
        accessoryPfd = null
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun tryOpenAccessoryChannel(): TransportChannel? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val accessories: Array<out UsbAccessory>? = usbManager.accessoryList
        if (accessories == null || accessories.isEmpty()) {
            val now = System.currentTimeMillis()
            if (now - lastLoggedWaitingMs > 5000L) {
                lastLoggedWaitingMs = now
                onStatus("AOA: No USB Accessory attached yet (waiting for Host AOA start)")
            }
            return null
        }
        val match = accessories.firstOrNull { acc ->
            acc.manufacturer == ConnectionConstants.AOA_MANUFACTURER ||
                acc.model == ConnectionConstants.AOA_MODEL
        } ?: accessories.firstOrNull() ?: return null

        if (!usbManager.hasPermission(match)) {
            val now = System.currentTimeMillis()
            if (permissionRequested.get() && now - lastPermissionRequestMs > 5000L) {
                permissionRequested.set(false)
            }
            if (permissionRequested.compareAndSet(false, true)) {
                lastPermissionRequestMs = now
                onStatus("AOA: Found accessory (${match.manufacturer}/${match.model}) — requesting permission...")
                val permIntent = Intent(ACTION_USB_ACCESSORY_PERMISSION).apply {
                    setPackage(context.packageName)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_MUTABLE
                    } else {
                        0
                    }
                val pendingIntent = PendingIntent.getBroadcast(context, 0, permIntent, flags)
                usbManager.requestPermission(match, pendingIntent)
            }
            return null
        }
        permissionRequested.set(false)
        val pfd = try {
            usbManager.openAccessory(match)
        } catch (t: Throwable) {
            onStatus("AOA: openAccessory threw ${t.message}")
            null
        } ?: run {
            val now = System.currentTimeMillis()
            if (now - lastLoggedWaitingMs > 3000L) {
                lastLoggedWaitingMs = now
                onStatus("AOA: openAccessory returned null (permission granted, retrying...)")
            }
            return null
        }
        accessoryPfd = pfd
        onStatus("AOA: Opened USB Accessory (${match.manufacturer}/${match.model})!")
        val fd = pfd.fileDescriptor
        val input = FileInputStream(fd)
        val output = FileOutputStream(fd)
        return StreamTransportChannel(mode, input, output) {
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { pfd.close() }
            if (accessoryPfd === pfd) {
                accessoryPfd = null
            }
        }
    }

    private fun tryOpenFunctionFsChannel(): TransportChannel? {
        val epIn = File("/dev/usb-ffs/slamzy/ep1")
        val epOut = File("/dev/usb-ffs/slamzy/ep2")
        if (!epIn.exists() || !epOut.exists()) return null
        return try {
            val input = FileInputStream(epIn)
            val output = FileOutputStream(epOut)
            StreamTransportChannel(mode, input, output) {
                runCatching { input.close() }
                runCatching { output.close() }
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val ACTION_USB_ACCESSORY_PERMISSION = "com.slamzy.portal.node.USB_ACCESSORY_PERMISSION"
    }
}
