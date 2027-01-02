package com.slamzy.portal.node.daemon

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.core.content.ContextCompat

/**
 * Transparent zero-UI Activity registered for `USB_ACCESSORY_ATTACHED` with
 * `@xml/usb_accessory_filter`.
 *
 * Android's `UsbProfileGroupSettingsManager` only matches `<activity>` components (not
 * `<receiver>`s) for `USB_ACCESSORY_ATTACHED`. Having this transparent activity suppresses the
 * system "No installed apps work with this USB accessory" popup and immediately wakes
 * [NodeDaemonService] in the background before finishing.
 */
class UsbAccessoryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val serviceIntent = Intent(this, NodeDaemonService::class.java).apply {
            action = NodeDaemonService.ACTION_ENSURE_RUNNING
            putExtra(
                NodeDaemonService.EXTRA_TRIGGER_ACTION,
                intent?.action ?: UsbManager.ACTION_USB_ACCESSORY_ATTACHED
            )
        }
        runCatching {
            ContextCompat.startForegroundService(this, serviceIntent)
        }
        finish()
    }
}
