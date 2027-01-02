package com.slamzy.portal.host.ui

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.core.transport.WiFiNoticeEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object WifiNoticeDialogHelper {

    fun showNoticeDialog(
        activity: Activity,
        event: WiFiNoticeEvent?,
        onSwitchToUsb: () -> Unit,
        onProceedWifi: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onSwitchToUsb()
            return
        }

        val detailSuffix = if (event != null) {
            "\n\nNotice #${event.triggerCount} (${event.reason.name})"
        } else {
            ""
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(event?.title ?: WiFiGamingNotice.TITLE)
            .setMessage((event?.message ?: WiFiGamingNotice.MESSAGE) + detailSuffix)
            .setCancelable(false)
            .setPositiveButton(WiFiGamingNotice.ACTION_SWITCH_USB) { dialog, _ ->
                dialog.dismiss()
                onSwitchToUsb()
            }
            .setNegativeButton(WiFiGamingNotice.ACTION_PROCEED_WIFI) { dialog, _ ->
                dialog.dismiss()
                onProceedWifi()
            }
            .show()
    }

    suspend fun confirmWifiUsage(
        activity: Activity,
        event: WiFiNoticeEvent,
        onSwitchToUsb: () -> Unit
    ): Boolean = withContext(Dispatchers.Main) {
        val result = CompletableDeferred<Boolean>()
        showNoticeDialog(
            activity = activity,
            event = event,
            onSwitchToUsb = {
                onSwitchToUsb()
                if (!result.isCompleted) result.complete(false)
            },
            onProceedWifi = {
                if (!result.isCompleted) result.complete(true)
            }
        )
        result.await()
    }
}
