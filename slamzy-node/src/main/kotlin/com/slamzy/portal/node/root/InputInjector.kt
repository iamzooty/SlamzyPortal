package com.slamzy.portal.node.root

import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.PointerLifecycleTracker
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.session.SessionRestoreModel
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface UinputSink {
    fun open(): Boolean
    fun writeBytes(bytes: ByteArray): Boolean
    fun close()
}

class SuProcessUinputSink(
    private val helperPath: String,
    private val rootManager: RootManager
) : UinputSink {

    private var process: Process? = null
    private var stdin: OutputStream? = null

    override fun open(): Boolean {
        if (!isSafeHelperPath(helperPath)) return false
        val suBinary = rootManager.findSuBinary() ?: "su"
        return try {
            val proc = ProcessBuilder(suBinary, "-c", helperPath).start()
            process = proc
            stdin = proc.outputStream
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    @Synchronized
    override fun writeBytes(bytes: ByteArray): Boolean {
        val out = stdin ?: return false
        return try {
            out.write(bytes)
            out.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun close() {
        try {
            stdin?.let {
                it.write(UinputProtocol.encodeShutdown())
                it.flush()
                it.close()
            }
        } catch (_: Exception) {
        } finally {
            stdin = null
        }

        val proc = process
        process = null
        if (proc != null) {
            try {
                if (!proc.waitFor(1000L, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {
                proc.destroyForcibly()
            }
        }
    }

    companion object {
        private val SAFE_PATH_REGEX = Regex("^/[a-zA-Z0-9_./-]+$")

        fun isSafeHelperPath(path: String): Boolean {
            return SAFE_PATH_REGEX.matches(path) && !path.contains("..")
        }
    }
}

class InputInjector(
    private val rootManager: RootManager,
    private val restoreModel: SessionRestoreModel,
    private val sinkFactory: (String) -> UinputSink = { path -> SuProcessUinputSink(path, rootManager) },
    private val appFilesDir: File? = null
) {
    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val pointerTracker = PointerLifecycleTracker()
    private val activeTouchSlots = mutableMapOf<Int, Int>()
    private var sink: UinputSink? = null
    private var targetWidth: Int = 1080
    private var targetHeight: Int = 1920

    fun findHelperBinary(): String? {
        val candidates = buildList {
            if (appFilesDir != null) {
                add(File(appFilesDir, "slamzy_uinput").absolutePath)
            }
            add("/data/local/tmp/slamzy_uinput")
            add("/system/bin/slamzy_uinput")
            add("/vendor/bin/slamzy_uinput")
        }
        return candidates.firstOrNull { path ->
            val f = File(path)
            f.exists() && f.isFile
        }
    }

    fun start(widthPx: Int, heightPx: Int): Boolean {
        synchronized(lock) {
            if (active.get()) return true
            val helperPath = findHelperBinary() ?: return false
            val uinputCheck = rootManager.checkUinputNode()
            if (uinputCheck.isFailure) return false

            val createdSink = sinkFactory(helperPath)
            if (!createdSink.open()) return false

            targetWidth = widthPx.coerceIn(320, 4096)
            targetHeight = heightPx.coerceIn(320, 4096)

            val ok = createdSink.writeBytes(
                UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, targetWidth, targetHeight)
            ) && createdSink.writeBytes(
                UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_KEYBOARD, 0, 0)
            ) && createdSink.writeBytes(
                UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_GAMEPAD, 0, 0)
            )

            if (!ok) {
                createdSink.close()
                return false
            }

            sink = createdSink
            active.set(true)
            restoreModel.markUinputActive(true)
            return true
        }
    }

    fun isActive(): Boolean = active.get()

    fun injectTouch(packet: TouchInputPacket) {
        synchronized(lock) {
            val currentSink = sink ?: return
            if (!active.get()) return
            val filtered = pointerTracker.processOutgoingTouch(packet) ?: return
            val events = UinputProtocol.translateTouchPacket(
                filtered,
                targetWidth,
                targetHeight,
                activeTouchSlots
            )
            writeEvents(currentSink, events)
        }
    }

    fun injectKey(packet: KeyInputPacket) {
        synchronized(lock) {
            val currentSink = sink ?: return
            if (!active.get()) return
            pointerTracker.recordKeyState(packet.keyCode, packet.isDown)
            writeEvents(currentSink, UinputProtocol.translateKeyPacket(packet))
        }
    }

    fun injectGamepad(packet: GamepadInputPacket) {
        synchronized(lock) {
            val currentSink = sink ?: return
            if (!active.get()) return
            pointerTracker.recordGamepadButtons(packet.deviceId, packet.buttonsMask)
            writeEvents(currentSink, UinputProtocol.translateGamepadPacket(packet))
        }
    }

    fun releaseAllInputs(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val currentSink = sink
            val bundle = pointerTracker.drainAllReleases(nowMs)
            if (currentSink != null && active.get()) {
                for (touch in bundle.touchReleases) {
                    writeEvents(
                        currentSink,
                        UinputProtocol.translateTouchPacket(touch, targetWidth, targetHeight, activeTouchSlots)
                    )
                }
                for (key in bundle.keyReleases) {
                    writeEvents(currentSink, UinputProtocol.translateKeyPacket(key))
                }
                for (gamepad in bundle.gamepadReleases) {
                    writeEvents(currentSink, UinputProtocol.translateGamepadPacket(gamepad))
                }
            }
            activeTouchSlots.clear()
        }
    }

    fun destroyVirtualDevices() {
        synchronized(lock) {
            val currentSink = sink
            if (currentSink != null) {
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_TOUCH))
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_KEYBOARD))
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_GAMEPAD))
                currentSink.writeBytes(UinputProtocol.encodeShutdown())
                currentSink.close()
            }
            sink = null
            active.set(false)
            activeTouchSlots.clear()
            restoreModel.markUinputActive(false)
        }
    }

    private fun writeEvents(target: UinputSink, events: List<UinputProtocol.LinuxInputEvent>) {
        for (event in events) {
            target.writeBytes(UinputProtocol.encodeInputEvent(event))
        }
    }
}
