package com.slamzy.portal.core

import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.core.security.RootCommandAllowlist
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.security.ValidatedRootOperation
import com.slamzy.portal.core.transport.TransportMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionAuthAndAllowlistTest {

    @Test
    fun hmacChallengeResponseSucceedsAndRejectsWrongSecretAndReplay() {
        val nodeAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN)
        val hostAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN)
        val attackerAuth = SessionAuth("wrong-secret-token")

        val challenge = nodeAuth.createChallenge("node-compute-1", TransportMode.USB_ADB)
        assertEquals(32, challenge.nonce.size)

        val badResponse = attackerAuth.respondToChallenge(challenge, "AttackerHost")
        assertFalse(nodeAuth.verifyResponse(challenge, badResponse))

        val validResponse = hostAuth.respondToChallenge(challenge, "LegitHost")
        assertTrue(nodeAuth.verifyResponse(challenge, validResponse))

        // Replay of the same challenge/response must be rejected
        assertFalse(nodeAuth.verifyResponse(challenge, validResponse))
    }

    @Test
    fun allowlistValidatesSafeOperationsIncludingMediaTekSysfsAndDaemonProcess() {
        val idSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.VerifyRootIdentity
        ).getOrThrow()
        assertEquals(listOf("id", "-u"), idSpec.argv)

        val uinputSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.CheckUinputNode
        ).getOrThrow()
        assertEquals(listOf("test", "-c", "/dev/uinput"), uinputSpec.argv)

        val grantSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.GrantAppPermission(
                packageName = "com.slamzy.portal.node",
                permission = "android.permission.RECORD_AUDIO"
            )
        ).getOrThrow()
        assertEquals(
            listOf("pm", "grant", "com.slamzy.portal.node", "android.permission.RECORD_AUDIO"),
            grantSpec.argv
        )

        val usbSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.SetUsbFunction("rndis,adb")
        ).getOrThrow()
        assertEquals(listOf("svc", "usb", "setFunctions", "rndis,adb"), usbSpec.argv)

        val daemonSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.StartDaemonAppProcess(
                apkPath = "/data/app/~~abc==/com.slamzy.portal.node-xyz/base.apk",
                nativeLibDir = "/data/app/~~abc==/com.slamzy.portal.node-xyz/lib/arm64",
                dataDir = "/data/user/0/com.slamzy.portal.node"
            )
        ).getOrThrow()
        assertEquals("/system/bin/app_process64", daemonSpec.argv[0])
        assertTrue(daemonSpec.argv.contains("com.slamzy.portal.node.daemon.SlamzyDaemonMain"))

        val killSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.KillDaemonProcess
        ).getOrThrow()
        assertEquals(listOf("pkill", "-f", "^slamzy_node_daemon"), killSpec.argv)

        val expandSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.ExpandStatusBar
        ).getOrThrow()
        assertEquals(listOf("cmd", "statusbar", "expand-notifications"), expandSpec.argv)

        val launchHomeSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.LaunchHomeOnDisplay(2)
        ).getOrThrow()
        assertEquals(
            listOf("am", "start", "--display", "2", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME"),
            launchHomeSpec.argv
        )

        val adbUsbSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.SetUsbFunction("rndis")
        ).getOrThrow()
        assertEquals(listOf("svc", "usb", "setFunctions", "rndis"), adbUsbSpec.argv)

        val mtkChargerSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.WriteSysfsControl(
                kind = DeviceInterfaceKind.CHARGING_CONTROL,
                path = "/sys/class/power_supply/mtk-master-charger/charging_enabled",
                value = "0"
            )
        ).getOrThrow()
        assertEquals(
            listOf("tee", "/sys/class/power_supply/mtk-master-charger/charging_enabled"),
            mtkChargerSpec.argv
        )
        assertEquals("0", mtkChargerSpec.stdinInput)

        val genericChargerSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.WriteSysfsControl(
                kind = DeviceInterfaceKind.CHARGING_CONTROL,
                path = "/sys/class/power_supply/charger/input_suspend",
                value = "1"
            )
        ).getOrThrow()
        assertEquals(listOf("tee", "/sys/class/power_supply/charger/input_suspend"), genericChargerSpec.argv)

        val backlightSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.WriteSysfsControl(
                kind = DeviceInterfaceKind.BACKLIGHT,
                path = "/sys/class/leds/lcd-backlight/brightness",
                value = "0"
            )
        ).getOrThrow()
        assertEquals(listOf("tee", "/sys/class/leds/lcd-backlight/brightness"), backlightSpec.argv)
        assertEquals("0", backlightSpec.stdinInput)
    }

    @Test
    fun allowlistRejectsWmDisplayMutationTraversalAndShellInjection() {
        for (forbiddenOp in listOf(
            "set_display_size",
            "reset_display_size",
            "set_display_density",
            "reset_display_density",
            "query_display_config",
            "query_display_density",
            "wm"
        )) {
            assertTrue(
                "Expected forbidden display mutation '$forbiddenOp' to be rejected",
                RootCommandAllowlist.parseAndValidateNamedOperation(
                    opName = forbiddenOp,
                    params = mapOf("width" to "1280", "height" to "720", "dpi" to "320"),
                    authenticated = true
                ).isFailure
            )
        }

        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetScreenBrightness(300)).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetUsbFunction("adb;id")).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetUsbFunction("diag")).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(
                ValidatedRootOperation.GrantAppPermission("com.evil.app", "android.permission.RECORD_AUDIO")
            ).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(
                ValidatedRootOperation.StartDaemonAppProcess(
                    apkPath = "/sdcard/evil.apk",
                    nativeLibDir = "/data/local/tmp/lib",
                    dataDir = "/data/user/0/com.slamzy.portal.node"
                )
            ).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(
                ValidatedRootOperation.WriteSysfsControl(
                    kind = DeviceInterfaceKind.BACKLIGHT,
                    path = "/sys/class/leds/lcd-backlight/../../power_supply/battery/charge_enabled",
                    value = "0"
                )
            ).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(
                ValidatedRootOperation.WriteSysfsControl(
                    kind = DeviceInterfaceKind.CHARGING_CONTROL,
                    path = "/sys/class/power_supply/battery/input_suspend",
                    value = "1; rm -rf /"
                )
            ).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(
                ValidatedRootOperation.WriteSysfsControl(
                    kind = DeviceInterfaceKind.UINPUT,
                    path = "/dev/uinput",
                    value = "1"
                )
            ).isFailure
        )
    }

    @Test
    fun namedOperationRejectsUnauthenticatedShellAndMetacharacters() {
        val unauth = RootCommandAllowlist.parseAndValidateNamedOperation(
            opName = "set_charging_enabled",
            params = mapOf("enabled" to "false"),
            authenticated = false
        )
        assertTrue(unauth.isFailure)

        for (badOp in listOf("shell", "exec", "su", "rm", "sh")) {
            val res = RootCommandAllowlist.parseAndValidateNamedOperation(
                opName = badOp,
                params = mapOf("cmd" to "id"),
                authenticated = true
            )
            assertTrue("Expected $badOp to be rejected", res.isFailure)
        }

        val injection = RootCommandAllowlist.parseAndValidateNamedOperation(
            opName = "set_screen_brightness",
            params = mapOf("level" to "120;id"),
            authenticated = true
        )
        assertTrue(injection.isFailure)

        val valid = RootCommandAllowlist.parseAndValidateNamedOperation(
            opName = "set_charging_enabled",
            params = mapOf("enabled" to "false"),
            authenticated = true
        )
        assertTrue(valid.isSuccess)
        assertEquals(ValidatedRootOperation.SetChargingEnabled(false), valid.getOrThrow())
    }
}
