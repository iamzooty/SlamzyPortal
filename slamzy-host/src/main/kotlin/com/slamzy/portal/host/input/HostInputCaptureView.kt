package com.slamzy.portal.host.input

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.FrameLayout
import com.slamzy.portal.core.display.ViewportRect
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.ReleaseAllBundle
import com.slamzy.portal.core.input.TouchInputPacket

class HostInputCaptureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    val inputMapper = HostInputMapper()

    @Volatile
    private var streamWidth: Int = 1920

    @Volatile
    private var streamHeight: Int = 1080

    var onTouchPacket: ((TouchInputPacket) -> Unit)? = null
    var onKeyPacket: ((KeyInputPacket) -> Unit)? = null
    var onGamepadPacket: ((GamepadInputPacket) -> Unit)? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    fun updateStreamDimensions(widthPx: Int, heightPx: Int) {
        streamWidth = widthPx.coerceAtLeast(1)
        streamHeight = heightPx.coerceAtLeast(1)
        if (this.width > 0 && this.height > 0) {
            inputMapper.updateViewport(
                this.width.toFloat(),
                this.height.toFloat(),
                streamWidth,
                streamHeight
            )
        }
    }

    fun setStreamResolution(width: Int, height: Int) {
        updateStreamDimensions(width, height)
    }

    fun currentViewport(): ViewportRect = inputMapper.currentViewport()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            inputMapper.updateViewport(w.toFloat(), h.toFloat(), streamWidth, streamHeight)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!hasFocus()) {
            requestFocus()
        }
        val packet = inputMapper.onAndroidTouchEvent(event)
        if (packet != null) {
            onTouchPacket?.invoke(packet)
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val packet = inputMapper.onAndroidGenericMotionEvent(event)
        if (packet != null) {
            onGamepadPacket?.invoke(packet)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Allow Android Back button to be handled by Activity unless captured from a gamepad
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            (event.source and android.view.InputDevice.SOURCE_GAMEPAD) == 0
        ) {
            return super.dispatchKeyEvent(event)
        }
        when (val mapped = inputMapper.onAndroidKeyEvent(event)) {
            is MappedHostInput.Gamepad -> {
                onGamepadPacket?.invoke(mapped.packet)
                return true
            }
            is MappedHostInput.Key -> {
                onKeyPacket?.invoke(mapped.packet)
                return true
            }
            is MappedHostInput.Touch, null -> Unit
        }
        return super.dispatchKeyEvent(event)
    }

    fun releaseAllActiveInputs(): ReleaseAllBundle {
        return inputMapper.drainAllReleases(System.currentTimeMillis())
    }
}
