package com.example.casdonlink.profile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.Base64

class ProfileBundleVerifierTest {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA")
        .apply { initialize(2048) }
        .generateKeyPair()
    private val keyId = keyIdOf(keyPair.public)
    private val signingKey = ProfileSigningKey(keyId, keyPair.public)
    private val keys = listOf(signingKey)

    private fun keyIdOf(publicKey: PublicKey): String =
        MessageDigest.getInstance("SHA-256")
            .digest(publicKey.encoded)
            .take(4)
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun pem(publicKey: PublicKey): ByteArray {
        val base64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$base64\n-----END PUBLIC KEY-----\n"
            .toByteArray(Charsets.US_ASCII)
    }

    private fun payload(version: Int, name: String = "测试机型"): String {
        val profile = JSONObject()
            .put("id", "demo")
            .put("name", name)
            .put("priority", 10)
            .put(
                "match",
                JSONObject().put(
                    "all",
                    JSONArray().put(
                        JSONObject().put("path", "/userdata/app/demo").put("op", "EXECUTABLE")
                    )
                ).put("none", JSONArray())
            )
        return JSONObject()
            .put("formatVersion", 1)
            .put("configVersion", version)
            .put("profiles", JSONArray().put(profile))
            .toString(2)
    }

    private fun bundle(
        payloadText: String,
        envelopeVersion: Int = payloadVersion(payloadText),
        signer: KeyPair = keyPair,
        keyIdOverride: String? = null,
        format: String = ProfileBundleVerifier.BUNDLE_FORMAT,
        envelopeVersionValue: Int = 1
    ): String {
        val payloadBytes = payloadText.toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(signer.private)
            update(payloadBytes)
            sign()
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(payloadBytes)
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return JSONObject()
            .put("format", format)
            .put("envelopeVersion", envelopeVersionValue)
            .put("configVersion", envelopeVersion)
            .put("keyId", keyIdOverride ?: keyIdOf(signer.public))
            .put("payloadSha256", sha)
            .put("payload", Base64.getEncoder().encodeToString(payloadBytes))
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .toString()
    }

    private fun payloadVersion(payloadText: String): Int =
        JSONObject(payloadText).getInt("configVersion")

    private fun expectRejected(bundle: String, currentVersion: Int = 0, messagePart: String? = null) {
        try {
            ProfileBundleVerifier.verify(bundle, keys, currentVersion)
            fail("签名包应被拒绝")
        } catch (error: ProfileVerificationException) {
            if (messagePart != null) assertTrue(error.message.orEmpty(), error.message.orEmpty().contains(messagePart))
        }
    }

    @Test
    fun `valid bundle is verified and parsed`() {
        val verified = ProfileBundleVerifier.verify(bundle(payload(6)), keys, currentVersion = 5)

        assertEquals(6, verified.configVersion)
        assertEquals(keyId, verified.keyId)
        assertEquals(1, verified.profiles.size)
        assertEquals("demo", verified.profiles.single().id)
    }

    @Test
    fun `pem key parser derives the same keyId`() {
        val parsed = ProfileSigningKeys.parsePem(pem(keyPair.public))

        assertEquals(keyId, parsed.keyId)
        val verified = ProfileBundleVerifier.verify(bundle(payload(1)), listOf(parsed), currentVersion = 0)
        assertEquals(1, verified.configVersion)
    }

    @Test
    fun `tampered payload fails hash check`() {
        val original = JSONObject(bundle(payload(2)))
        val tampered = payload(2, name = "被篡改机型")
        original.put("payload", Base64.getEncoder().encodeToString(tampered.toByteArray(Charsets.UTF_8)))

        expectRejected(original.toString(), messagePart = "哈希")
    }

    @Test
    fun `tampered payload with recomputed hash fails signature check`() {
        val original = JSONObject(bundle(payload(2)))
        val tampered = payload(2, name = "被篡改机型").toByteArray(Charsets.UTF_8)
        val sha = MessageDigest.getInstance("SHA-256").digest(tampered)
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        original.put("payload", Base64.getEncoder().encodeToString(tampered))
        original.put("payloadSha256", sha)

        expectRejected(original.toString(), messagePart = "签名")
    }

    @Test
    fun `unknown keyId is rejected`() {
        val other = ProfileSigningKey("deadbeef", keyPair.public)
        val raw = bundle(payload(3), keyIdOverride = other.keyId)

        try {
            ProfileBundleVerifier.verify(raw, listOf(signingKey), 0)
            fail("未知 keyId 应被拒绝")
        } catch (error: ProfileVerificationException) {
            assertTrue(error.message.orEmpty().contains("密钥不匹配"))
        }
    }

    @Test
    fun `payload and envelope versions must match`() {
        val raw = bundle(payload(6), envelopeVersion = 7)

        expectRejected(raw, messagePart = "不一致")
    }

    @Test
    fun `same or lower version is rejected`() {
        val raw = bundle(payload(6))

        expectRejected(raw, currentVersion = 6, messagePart = "拒绝降级")
        expectRejected(bundle(payload(5)), currentVersion = 6, messagePart = "拒绝降级")
    }

    @Test
    fun `unsupported format and envelope are rejected`() {
        expectRejected(bundle(payload(1), format = "other"), messagePart = "format")
        expectRejected(bundle(payload(1), envelopeVersionValue = 2), messagePart = "版本")
        expectRejected(bundle(payload(1).replace("\"formatVersion\": 1", "\"formatVersion\": 2")), messagePart = "格式")
    }

    @Test
    fun `strict base64 decoder rejects malformed input`() {
        assertEquals("hello", String(ProfileBase64.decode("aGVsbG8=") ?: ByteArray(0)))
        assertNotNull(ProfileBase64.decode("aGVs\nbG8="))
        assertNull(ProfileBase64.decode("aGVsbG8"))
        assertNull(ProfileBase64.decode("aGVsbG8=!!"))
        assertNull(ProfileBase64.decode("aG=sbG8="))
        assertNull(ProfileBase64.decode(""))
    }
}
