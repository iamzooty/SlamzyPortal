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
    fun allowlistValidatesSafeOperationsAndBuildsCommandSpecs() {
        val sizeSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.SetDisplaySize(1920, 1080)
        ).getOrThrow()
        assertEquals(listOf("wm", "size", "1920x1080"), sizeSpec.argv)
        assertEquals(null, sizeSpec.stdinInput)

        val densitySpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.SetDisplayDensity(420)
        ).getOrThrow()
        assertEquals(listOf("wm", "density", "420"), densitySpec.argv)

        val queryDensitySpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.QueryDisplayDensity
        ).getOrThrow()
        assertEquals(listOf("wm", "density"), queryDensitySpec.argv)
        assertEquals(null, queryDensitySpec.stdinInput)

        val sysfsSpec = RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.WriteSysfsControl(
                kind = DeviceInterfaceKind.BACKLIGHT,
                path = "/sys/class/leds/lcd-backlight/brightness",
                value = "0"
            )
        ).getOrThrow()
        assertEquals(listOf("tee", "/sys/class/leds/lcd-backlight/brightness"), sysfsSpec.argv)
        assertEquals("0", sysfsSpec.stdinInput)
    }

    @Test
    fun allowlistRejectsOutOfRangeValuesAndTraversalAndShellInjection() {
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetDisplaySize(100, 1080)).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetDisplaySize(8192, 1080)).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetDisplayDensity(80)).isFailure
        )
        assertTrue(
            RootCommandAllowlist.validate(ValidatedRootOperation.SetScreenBrightness(300)).isFailure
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
            opName = "set_display_size",
            params = mapOf("width" to "1280", "height" to "720"),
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
            opName = "set_display_size",
            params = mapOf("width" to "1280;id", "height" to "720"),
            authenticated = true
        )
        assertTrue(injection.isFailure)

        val valid = RootCommandAllowlist.parseAndValidateNamedOperation(
            opName = "set_display_size",
            params = mapOf("width" to "1280", "height" to "720"),
            authenticated = true
        )
        assertTrue(valid.isSuccess)
        assertEquals(ValidatedRootOperation.SetDisplaySize(1280, 720), valid.getOrThrow())
    }
}
