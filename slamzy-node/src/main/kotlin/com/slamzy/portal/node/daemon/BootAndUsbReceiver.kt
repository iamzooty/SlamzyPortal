package com.slamzy.portal.node.daemon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat

/**
 * Direct-boot-aware receiver that automatically starts [NodeDaemonService] on boot,
 * locked boot, package upgrade, or USB accessory attachment without touching
 * credential-encrypted storage before unlock.
 */
class BootAndUsbReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val action = intent.action ?: return
        if (action in HANDLED_ACTIONS) {
            val serviceIntent = Intent(context, NodeDaemonService::class.java).apply {
                this.action = NodeDaemonService.ACTION_ENSURE_RUNNING
                putExtra(NodeDaemonService.EXTRA_TRIGGER_ACTION, action)
            }
            runCatching {
                ContextCompat.startForegroundService(context, serviceIntent)
            }
        }
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            UsbManager.ACTION_USB_ACCESSORY_ATTACHED
        )
    }
}
