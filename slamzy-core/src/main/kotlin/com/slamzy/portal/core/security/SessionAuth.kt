package com.slamzy.portal.core.security

import com.slamzy.portal.core.protocol.AuthChallengePayload
import com.slamzy.portal.core.protocol.AuthResponsePayload
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportMode
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SessionAuth(
    private val sharedSecret: String,
    private val random: SecureRandom = SecureRandom()
) {
    init {
        require(sharedSecret.isNotEmpty()) { "sharedSecret must not be empty" }
    }

    private val consumedNonces = LinkedHashSet<String>()
    private val secretBytes = sharedSecret.toByteArray(StandardCharsets.UTF_8)

    @Synchronized
    fun createChallenge(deviceId: String, transportMode: TransportMode): AuthChallengePayload {
        val nonce = ByteArray(NONCE_SIZE_BYTES)
        random.nextBytes(nonce)
        return AuthChallengePayload(
            nonce = nonce,
            deviceId = deviceId,
            protocolVersion = ConnectionConstants.PROTOCOL_VERSION,
            transportMode = transportMode
        )
    }

    fun respondToChallenge(
        challenge: AuthChallengePayload,
        deviceName: String
    ): AuthResponsePayload {
        require(challenge.nonce.size >= MIN_NONCE_BYTES) {
            "Challenge nonce too short: ${challenge.nonce.size}"
        }
        val clientNonce = ByteArray(NONCE_SIZE_BYTES)
        random.nextBytes(clientNonce)
        val input = buildAuthMessage(challenge, clientNonce)
        val hmac = computeAuthDigest(secretBytes, input)
        return AuthResponsePayload(
            hmac = hmac,
            clientNonce = clientNonce,
            deviceName = deviceName
        )
    }

    @Synchronized
    fun verifyResponse(
        challenge: AuthChallengePayload,
        response: AuthResponsePayload
    ): Boolean {
        if (challenge.nonce.size < MIN_NONCE_BYTES || response.clientNonce.size < MIN_NONCE_BYTES) {
            return false
        }
        if (challenge.protocolVersion != ConnectionConstants.PROTOCOL_VERSION) {
            return false
        }
        val nonceKey = toHex(challenge.nonce)
        if (nonceKey in consumedNonces) {
            return false
        }

        val expected = computeAuthDigest(
            secretBytes,
            buildAuthMessage(challenge, response.clientNonce)
        )
        val matches = MessageDigest.isEqual(expected, response.hmac)
        if (matches) {
            if (consumedNonces.size >= MAX_TRACKED_NONCES) {
                val iterator = consumedNonces.iterator()
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
            consumedNonces.add(nonceKey)
        }
        return matches
    }

    fun computeAuthDigest(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        return mac.doFinal(data)
    }

    private fun buildAuthMessage(
        challenge: AuthChallengePayload,
        clientNonce: ByteArray
    ): ByteArray {
        val deviceBytes = challenge.deviceId.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(
            challenge.nonce.size + clientNonce.size + deviceBytes.size + 1
        )
        out.write(challenge.nonce)
        out.write(clientNonce)
        out.write(deviceBytes)
        out.write(challenge.transportMode.wireId.toInt())
        return out.toByteArray()
    }

    private fun toHex(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    companion object {
        const val DEFAULT_USB_PAIRING_TOKEN = "slamzy-portal-v01-local-pair"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val NONCE_SIZE_BYTES = 32
        private const val MIN_NONCE_BYTES = 16
        private const val MAX_TRACKED_NONCES = 1024
    }
}
