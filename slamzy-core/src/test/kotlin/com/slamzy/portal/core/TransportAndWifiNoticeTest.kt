package com.slamzy.portal.core

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.TransportPriority
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.core.transport.WiFiNoticeTriggerReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportAndWifiNoticeTest {

    @Test
    fun transportPriorityStrictlyFavorsUsbModesOverWifi() {
        assertEquals(
            listOf(
                TransportMode.USB_AOA,
                TransportMode.USB_ETHERNET,
                TransportMode.USB_ADB,
                TransportMode.WIFI_NSD
            ),
            TransportPriority.orderedModes()
        )

        assertEquals(
            TransportMode.USB_AOA,
            TransportPriority.selectPreferred(
                listOf(TransportMode.WIFI_NSD, TransportMode.USB_ADB, TransportMode.USB_AOA)
            )
        )
        assertEquals(
            TransportMode.USB_ETHERNET,
            TransportPriority.selectPreferred(
                listOf(TransportMode.WIFI_NSD, TransportMode.USB_ETHERNET, TransportMode.USB_ADB)
            )
        )
        assertEquals(
            TransportMode.USB_ADB,
            TransportPriority.selectPreferred(listOf(TransportMode.WIFI_NSD, TransportMode.USB_ADB))
        )
        assertEquals(
            TransportMode.WIFI_NSD,
            TransportPriority.selectPreferred(listOf(TransportMode.WIFI_NSD))
        )
        assertNull(TransportPriority.selectPreferred(emptyList()))
    }

    @Test
    fun usbPreemptsWifiAndHigherPriorityUsbPreemptsLowerUsb() {
        assertTrue(TransportPriority.shouldPreempt(TransportMode.WIFI_NSD, TransportMode.USB_ADB))
        assertTrue(TransportPriority.shouldPreempt(TransportMode.WIFI_NSD, TransportMode.USB_AOA))
        assertTrue(TransportPriority.shouldPreempt(TransportMode.USB_ADB, TransportMode.USB_AOA))
        assertTrue(TransportPriority.shouldPreempt(TransportMode.USB_ETHERNET, TransportMode.USB_AOA))

        assertFalse(TransportPriority.shouldPreempt(TransportMode.USB_AOA, TransportMode.WIFI_NSD))
        assertFalse(TransportPriority.shouldPreempt(TransportMode.USB_AOA, TransportMode.USB_ETHERNET))
        assertFalse(TransportPriority.shouldPreempt(TransportMode.WIFI_NSD, TransportMode.WIFI_NSD))
    }

    @Test
    fun wifiNoticeTrackerFiresEveryTimeWifiSelectedOrUsedAndNeverForUsb() {
        var fakeTime = 1_000L
        val tracker = WiFiGamingNoticeTracker(clockMs = { fakeTime })

        assertNull(tracker.onTransportSelectedOrUsed(TransportMode.USB_AOA, WiFiNoticeTriggerReason.CONNECTION_STARTED))
        assertNull(tracker.onTransportSelectedOrUsed(TransportMode.USB_ETHERNET, WiFiNoticeTriggerReason.CONNECTION_STARTED))
        assertNull(tracker.onTransportSelectedOrUsed(TransportMode.USB_ADB, WiFiNoticeTriggerReason.CONNECTION_STARTED))
        assertEquals(0, tracker.totalTriggers())

        val first = tracker.onTransportSelectedOrUsed(
            TransportMode.WIFI_NSD,
            WiFiNoticeTriggerReason.USER_SELECTED_WIFI
        )
        assertNotNull(first)
        assertEquals(1, first!!.triggerCount)
        assertEquals(WiFiGamingNotice.TITLE, first.title)
        assertEquals(WiFiGamingNotice.MESSAGE, first.message)
        assertEquals(1_000L, first.timestampMs)

        fakeTime = 2_500L
        val second = tracker.onTransportSelectedOrUsed(
            TransportMode.WIFI_NSD,
            WiFiNoticeTriggerReason.CONNECTION_STARTED
        )
        assertNotNull(second)
        assertEquals(2, second!!.triggerCount)
        assertEquals(2, tracker.totalTriggers())

        assertEquals("_slamzyportal._tcp.", ConnectionConstants.MDNS_SERVICE_TYPE)
        assertEquals("_slamzyportal._tcp", ConnectionConstants.MDNS_NSD_TYPE)
    }
}
