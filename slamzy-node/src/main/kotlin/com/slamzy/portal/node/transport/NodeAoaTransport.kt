package com.slamzy.portal.node.transport

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Headless USB-C AOA 2.0 / ConfigFS gadget server transport on the Compute Node (`slamzy-node`).
 *
 * Opening priority:
 * 1. Direct `/dev/usb_accessory` opened **once** with `O_RDWR` (sharing that single FD for both
 *    read & write so Linux `f_accessory` never hits `EBUSY` on a second open).
 * 2. FunctionFS gadget endpoints (`/dev/usb-ffs/slamzy/ep1` + `ep2`).
 * 3. Pre-granted `UsbManager.openAccessory` fallback (only when permission is already granted;
 *    never shows an interactive permission prompt).
 */
class NodeAoaTransport(
    private val context: Context? = null,
    private val onStatus: (String) -> Unit = {}
) : NodeTransportServer {

    override val name: String = "USB-C AOA 2.0"

    private val running = AtomicBoolean(false)
    @Volatile
    private var lastLoggedWaitingMs: Long = 0L
    private var acceptThread: Thread? = null
    @Volatile
    private var activePfd: ParcelFileDescriptor? = null
    @Volatile
    private var activeRawFd: FileDescriptor? = null

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        lastLoggedWaitingMs = 0L

        val thread = Thread({
            try {
                onStatus("AOA: Listening on /dev/usb_accessory & FunctionFS...")
                while (running.get()) {
                    val channel = tryOpenDirectDevUsbAccessory()
                        ?: tryOpenFunctionFsChannel()
                        ?: tryOpenPreGrantedUsbManagerAccessory()

                    if (channel != null) {
                        onClientConnected(channel)
                        while (running.get() && channel.isConnected) {
                            Thread.sleep(250L)
                        }
                        onStatus("AOA: Channel closed, waiting for Host reconnect...")
                        Thread.sleep(400L)
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastLoggedWaitingMs > 10_000L) {
                            lastLoggedWaitingMs = now
                            onStatus("AOA: Waiting for USB Accessory mode attachment")
                        }
                        Thread.sleep(350L)
                    }
                }
            } catch (_: InterruptedException) {
                // clean shutdown
            } catch (t: Throwable) {
                if (running.get()) {
                    onError(t)
                }
            }
        }, "slamzy-node-aoa-server")
        acceptThread = thread
        thread.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { activePfd?.close() }
        activePfd = null
        val raw = activeRawFd
        activeRawFd = null
        if (raw != null) {
            runCatching { Os.close(raw) }
        }
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun isAccessoryGadgetActive(): Boolean {
        val state = readSysUsbState()
        if (state.contains("accessory")) return true
        val usbManager = context?.getSystemService(Context.USB_SERVICE) as? UsbManager
        val list = runCatching { usbManager?.accessoryList }.getOrNull()
        return list != null && list.isNotEmpty()
    }

    @SuppressLint("PrivateApi")
    private fun readSysUsbState(): String {
        val prop = runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            getMethod.invoke(null, "sys.usb.state", "") as? String
        }.getOrNull()
        if (!prop.isNullOrBlank()) return prop.lowercase()
        val sysfs = runCatching {
            File("/sys/class/android_usb/android0/functions").takeIf { it.exists() }?.readText()
        }.getOrNull()
        return sysfs?.lowercase().orEmpty()
    }

    private fun tryOpenDirectDevUsbAccessory(): TransportChannel? {
        val devFile = File(DEV_USB_ACCESSORY)
        if (!devFile.exists()) return null
        if (!isAccessoryGadgetActive()) return null

        val pfd = runCatching {
            ParcelFileDescriptor.open(devFile, ParcelFileDescriptor.MODE_READ_WRITE)
        }.getOrNull()

        if (pfd != null) {
            activePfd = pfd
            val fd = pfd.fileDescriptor
            val input = FileInputStream(fd)
            val output = FileOutputStream(fd)
            onStatus("AOA: Opened $DEV_USB_ACCESSORY (single O_RDWR FD)")
            return StreamTransportChannel(TransportMode.USB_AOA, input, output) {
                runCatching { input.close() }
                runCatching { output.close() }
                runCatching { pfd.close() }
                if (activePfd === pfd) {
                    activePfd = null
                }
            }
        }

        val rawFd = runCatching {
            Os.open(DEV_USB_ACCESSORY, OsConstants.O_RDWR, 0)
        }.getOrNull() ?: return null

        activeRawFd = rawFd
        val input = FileInputStream(rawFd)
        val output = FileOutputStream(rawFd)
        onStatus("AOA: Opened $DEV_USB_ACCESSORY via Os.open(O_RDWR)")
        return StreamTransportChannel(TransportMode.USB_AOA, input, output) {
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { Os.close(rawFd) }
            if (activeRawFd === rawFd) {
                activeRawFd = null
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
            onStatus("AOA: Opened FunctionFS gadget endpoints")
            StreamTransportChannel(TransportMode.USB_AOA, input, output) {
                runCatching { input.close() }
                runCatching { output.close() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun tryOpenPreGrantedUsbManagerAccessory(): TransportChannel? {
        val usbManager = context?.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val accessories: Array<out UsbAccessory> = runCatching { usbManager.accessoryList }.getOrNull()
            ?: return null
        if (accessories.isEmpty()) return null

        val match = accessories.firstOrNull { acc ->
            acc.manufacturer == ConnectionConstants.AOA_MANUFACTURER ||
                acc.model == ConnectionConstants.AOA_MODEL
        } ?: accessories.firstOrNull() ?: return null

        if (!usbManager.hasPermission(match)) {
            return null
        }

        val pfd = runCatching { usbManager.openAccessory(match) }.getOrNull() ?: return null
        activePfd = pfd
        val fd = pfd.fileDescriptor
        val input = FileInputStream(fd)
        val output = FileOutputStream(fd)
        onStatus("AOA: Opened UsbManager accessory (${match.manufacturer}/${match.model})")
        return StreamTransportChannel(TransportMode.USB_AOA, input, output) {
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { pfd.close() }
            if (activePfd === pfd) {
                activePfd = null
            }
        }
    }

    companion object {
        const val DEV_USB_ACCESSORY = "/dev/usb_accessory"
    }
}
