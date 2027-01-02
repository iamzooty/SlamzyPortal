package com.slamzy.portal.node.root

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.InputCoordinateNormalizer
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.PointerLifecycleTracker
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.session.SessionRestoreModel
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface UinputSink {
    fun open(): Boolean
    fun writeBytes(bytes: ByteArray): Boolean
    fun close()
}

interface InputEventFallback {
    fun isAvailable(): Boolean
    fun injectTouch(packet: TouchInputPacket, targetWidth: Int, targetHeight: Int, displayId: Int = 0)
    fun injectKey(packet: KeyInputPacket, displayId: Int = 0)
}

class ProcessUinputSink(
    private val helperPath: String,
    private val rootManager: RootManager,
    private val runningAsRoot: Boolean = false
) : UinputSink {

    private var process: Process? = null
    private var stdin: OutputStream? = null

    override fun open(): Boolean {
        if (!isSafeHelperPath(helperPath)) return false
        return try {
            val proc = if (runningAsRoot) {
                ProcessBuilder(helperPath).start()
            } else {
                val suBinary = rootManager.findSuBinary() ?: "su"
                ProcessBuilder(suBinary, "-c", helperPath).start()
            }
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

/**
 * Reflection-based fallback using Android's internal `InputManagerGlobal.injectInputEvent`
 * (or `InputManager.getInstance().injectInputEvent`) inside the `uid=0` daemon if `/dev/uinput`
 * is inaccessible.
 */
class InputManagerGlobalFallback : InputEventFallback {
    private var managerInstance: Any? = null
    private var injectMethod: Method? = null
    private var downTimeMs: Long = 0L

    @Synchronized
    private fun ensureResolved(): Boolean {
        if (managerInstance != null && injectMethod != null) return true
        val candidates = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        for (className in candidates) {
            try {
                val clazz = Class.forName(className)
                val getInstance = clazz.getMethod("getInstance")
                val instance = getInstance.invoke(null) ?: continue
                val method = clazz.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                method.isAccessible = true
                managerInstance = instance
                injectMethod = method
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    override fun isAvailable(): Boolean = ensureResolved()

    @SuppressLint("Recycle")
    override fun injectTouch(packet: TouchInputPacket, targetWidth: Int, targetHeight: Int, displayId: Int) {
        if (!ensureResolved() || packet.pointers.isEmpty()) return
        val instance = managerInstance ?: return
        val method = injectMethod ?: return
        val now = SystemClock.uptimeMillis()
        if (packet.action == TouchAction.DOWN || downTimeMs == 0L) {
            downTimeMs = now
        }
        val androidAction = when (packet.action) {
            TouchAction.DOWN -> MotionEvent.ACTION_DOWN
            TouchAction.MOVE -> MotionEvent.ACTION_MOVE
            TouchAction.UP -> MotionEvent.ACTION_UP
            TouchAction.POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (packet.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            TouchAction.POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (packet.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            TouchAction.CANCEL -> MotionEvent.ACTION_CANCEL
        }
        val count = packet.pointers.size
        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = packet.pointers[i].pointerId
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            val p = packet.pointers[i]
            val (px, py) = InputCoordinateNormalizer.toDevicePixels(
                p.normalizedX,
                p.normalizedY,
                targetWidth,
                targetHeight
            )
            MotionEvent.PointerCoords().apply {
                x = px.toFloat()
                y = py.toFloat()
                pressure = InputCoordinateNormalizer.clampUnit(p.pressure).coerceAtLeast(0.1f)
                size = 1.0f
            }
        }
        val ev = MotionEvent.obtain(
            downTimeMs,
            now,
            androidAction,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        if (displayId > 0) {
            runCatching {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(ev, displayId)
            }
        }
        try {
            method.invoke(instance, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
        } catch (_: Throwable) {
        } finally {
            ev.recycle()
            if (packet.action == TouchAction.UP || packet.action == TouchAction.CANCEL) {
                downTimeMs = 0L
            }
        }
    }

    override fun injectKey(packet: KeyInputPacket, displayId: Int) {
        if (!ensureResolved()) return
        val instance = managerInstance ?: return
        val method = injectMethod ?: return
        val now = SystemClock.uptimeMillis()
        val action = if (packet.isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val ev = KeyEvent(
            now,
            now,
            action,
            packet.keyCode,
            0,
            packet.metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            packet.scanCode,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        if (displayId > 0) {
            runCatching {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
                    .invoke(ev, displayId)
            }
        }
        try {
            method.invoke(instance, ev, INJECT_INPUT_EVENT_MODE_ASYNC)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
    }
}

class InputInjector(
    private val rootManager: RootManager,
    private val restoreModel: SessionRestoreModel,
    private val runningAsRoot: Boolean = false,
    private val nativeLibDir: File? = null,
    private val appFilesDir: File? = null,
    private val sinkFactory: (String) -> UinputSink = { path ->
        ProcessUinputSink(path, rootManager, runningAsRoot = runningAsRoot)
    },
    private val fallbackInjector: InputEventFallback? = null
) {
    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val usingFallback = AtomicBoolean(false)
    private val pointerTracker = PointerLifecycleTracker()
    private val activeTouchSlots = mutableMapOf<Int, Int>()
    private var sink: UinputSink? = null
    private var targetWidth: Int = 1080
    private var targetHeight: Int = 1920
    @Volatile
    private var targetDisplayId: Int = 0

    fun setTargetDisplayId(displayId: Int) {
        targetDisplayId = displayId.coerceAtLeast(0)
    }

    fun findHelperBinary(): String? {
        val candidates = buildList {
            if (nativeLibDir != null) {
                add(File(nativeLibDir, "libslamzy_uinput.so").absolutePath)
            }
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
            targetWidth = widthPx.coerceIn(320, 4096)
            targetHeight = heightPx.coerceIn(320, 4096)
            if (active.get()) {
                return updateDimensions(targetWidth, targetHeight)
            }

            val helperPath = findHelperBinary()
            val uinputOk = helperPath != null && rootManager.checkUinputNode().isSuccess
            if (uinputOk && helperPath != null) {
                val createdSink = sinkFactory(helperPath)
                if (createdSink.open()) {
                    val ok = createdSink.writeBytes(
                        UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, targetWidth, targetHeight)
                    ) && createdSink.writeBytes(
                        UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_KEYBOARD, 0, 0)
                    ) && createdSink.writeBytes(
                        UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_GAMEPAD, 0, 0)
                    )

                    if (ok) {
                        sink = createdSink
                        usingFallback.set(false)
                        active.set(true)
                        restoreModel.markUinputActive(true)
                        return true
                    }
                    createdSink.close()
                }
            }

            val fallback = fallbackInjector
            if (fallback != null && fallback.isAvailable()) {
                sink = null
                usingFallback.set(true)
                active.set(true)
                restoreModel.markUinputActive(true)
                return true
            }
            return false
        }
    }

    fun updateDimensions(widthPx: Int, heightPx: Int): Boolean {
        synchronized(lock) {
            releaseAllInputsLocked(System.currentTimeMillis())
            targetWidth = widthPx.coerceIn(320, 4096)
            targetHeight = heightPx.coerceIn(320, 4096)
            if (!active.get()) return false
            if (usingFallback.get()) return true
            val currentSink = sink ?: return false
            return currentSink.writeBytes(
                UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, targetWidth, targetHeight)
            )
        }
    }

    fun isActive(): Boolean = active.get()

    fun isUsingFallback(): Boolean = usingFallback.get()

    fun currentTargetDimensions(): Pair<Int, Int> = synchronized(lock) { targetWidth to targetHeight }

    fun injectTouch(packet: TouchInputPacket) {
        synchronized(lock) {
            if (!active.get()) return
            val filtered = pointerTracker.processOutgoingTouch(packet) ?: return
            val dispId = targetDisplayId
            if (usingFallback.get() || (dispId > 0 && fallbackInjector?.isAvailable() == true)) {
                fallbackInjector?.injectTouch(filtered, targetWidth, targetHeight, dispId)
                return
            }
            val currentSink = sink ?: return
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
            if (!active.get()) return
            pointerTracker.recordKeyState(packet.keyCode, packet.isDown)
            // Route Android system navigation keys (Home=3, Back=4, AppSwitch=187) or secondary
            // virtual display keys through InputManagerGlobal so OEM keymaps & display targeting always work.
            val dispId = targetDisplayId
            val isSystemNavKey = packet.keyCode == KeyEvent.KEYCODE_HOME ||
                packet.keyCode == KeyEvent.KEYCODE_BACK ||
                packet.keyCode == KeyEvent.KEYCODE_APP_SWITCH
            val fb = fallbackInjector
            if (usingFallback.get() || ((isSystemNavKey || dispId > 0) && fb != null && fb.isAvailable())) {
                fb?.injectKey(packet, dispId)
                return
            }
            val currentSink = sink ?: return
            writeEvents(currentSink, UinputProtocol.translateKeyPacket(packet))
        }
    }

    fun injectGamepad(packet: GamepadInputPacket) {
        synchronized(lock) {
            if (!active.get() || usingFallback.get()) return
            val currentSink = sink ?: return
            pointerTracker.recordGamepadButtons(packet.deviceId, packet.buttonsMask)
            writeEvents(currentSink, UinputProtocol.translateGamepadPacket(packet))
        }
    }

    fun releaseAllInputs(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            releaseAllInputsLocked(nowMs)
        }
    }

    private fun releaseAllInputsLocked(nowMs: Long) {
        val currentSink = sink
        val bundle = pointerTracker.drainAllReleases(nowMs)
        if (!active.get()) {
            activeTouchSlots.clear()
            return
        }
        if (usingFallback.get() || targetDisplayId > 0) {
            val fb = fallbackInjector
            if (fb != null) {
                for (touch in bundle.touchReleases) {
                    fb.injectTouch(touch, targetWidth, targetHeight, targetDisplayId)
                }
                for (key in bundle.keyReleases) {
                    fb.injectKey(key, targetDisplayId)
                }
            }
            activeTouchSlots.clear()
            return
        }
        if (currentSink != null) {
            currentSink.writeBytes(UinputProtocol.encodeReleaseAll())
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

    fun destroyVirtualDevices() {
        synchronized(lock) {
            val currentSink = sink
            if (currentSink != null) {
                currentSink.writeBytes(UinputProtocol.encodeReleaseAll())
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_TOUCH))
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_KEYBOARD))
                currentSink.writeBytes(UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_GAMEPAD))
                currentSink.writeBytes(UinputProtocol.encodeShutdown())
                currentSink.close()
            }
            sink = null
            usingFallback.set(false)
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
