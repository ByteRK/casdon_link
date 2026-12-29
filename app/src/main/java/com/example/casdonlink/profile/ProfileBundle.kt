package com.example.casdonlink.profile

import android.content.Context
import com.example.casdonlink.connection.Diagnostics
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** 签名包结构、密钥、哈希、签名、版本或载荷任意一项不合法时抛出。 */
class ProfileVerificationException(message: String) : Exception(message)

/** 内置的机型规则验签公钥；keyId 为 SPKI DER 的 SHA-256 前 4 字节（8 位小写十六进制）。 */
data class ProfileSigningKey(val keyId: String, val publicKey: PublicKey)

/** 通过全部校验的云端规则包。 */
data class VerifiedProfileBundle(
    val configVersion: Int,
    val keyId: String,
    val payloadSha256: String,
    val payloadText: String,
    val payloadBytes: ByteArray,
    val profiles: List<DeviceProfile>
)

/**
 * 严格 Base64 解码：与 Android SDK 版本无关，JVM 单元测试可直接使用。
 * 只接受标准字母表、合法长度与位于末尾的 `=` 填充，非法字符/填充返回 null。
 */
object ProfileBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val VALUES = IntArray(128) { -1 }.also { table ->
        ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
    }

    fun decode(text: String): ByteArray? {
        val compact = StringBuilder(text.length)
        for (char in text) if (!char.isWhitespace()) compact.append(char)
        val length = compact.length
        if (length == 0 || length % 4 != 0) return null
        val output = ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        var padding = 0
        for (index in 0 until length) {
            val char = compact[index]
            if (char == '=') {
                padding++
                continue
            }
            if (padding > 0 || char.code >= VALUES.size) return null
            val value = VALUES[char.code]
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output.write((buffer shr bits) and 0xFF)
            }
        }
        if (padding > 2) return null
        val expectedBits = when (padding) {
            0 -> 0
            1 -> 2
            else -> 4
        }
        if (bits != expectedBits) return null
        if (bits > 0 && (buffer and ((1 shl bits) - 1)) != 0) return null
        return output.toByteArray()
    }
}

/** 内置机型规则签名公钥：与修复包共用 `package-signing-public.pem`，只维护一套密钥。 */
object ProfileSigningKeys {
    /** 机型规则与修复包统一使用同一把 RSA 公钥（当前 keyId b4f58297）。 */
    private val ASSETS = listOf("package-signing-public.pem")

    fun fromAssets(context: Context): List<ProfileSigningKey> =
        ASSETS.mapNotNull { name ->
            runCatching {
                context.assets.open(name).use { parsePem(it.readBytes()) }
            }.onFailure {
                Diagnostics.log("加载机型规则公钥 $name 失败：${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
        }

    /** 解析 PEM 公钥并计算 keyId；单元测试与 assets 读取共用。 */
    fun parsePem(pem: ByteArray): ProfileSigningKey {
        val base64 = String(pem, Charsets.US_ASCII)
            .lineSequence()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
        val der = ProfileBase64.decode(base64)
            ?: throw ProfileVerificationException("内置规则签名公钥格式无效")
        val publicKey = try {
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
        } catch (error: Exception) {
            throw ProfileVerificationException("内置规则签名公钥无法解析")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(der)
        val keyId = digest.take(4).joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
        return ProfileSigningKey(keyId, publicKey)
    }
}

/**
 * 云端机型规则签名包校验（`casdonlink.profiles` envelope v1）。
 *
 * 校验顺序：包结构 → keyId 匹配内置公钥 → payload base64 → SHA-256 → RSA-SHA256
 * → payload JSON 的 formatVersion/configVersion → 版本单调递增 → 规则解析。
 * 任意一步失败都抛 [ProfileVerificationException]，调用方不得使用未通过校验的规则。
 */
object ProfileBundleVerifier {
    const val BUNDLE_FORMAT = "casdonlink.profiles"
    const val ENVELOPE_VERSION = 1
    const val PAYLOAD_FORMAT_VERSION = 1

    fun verify(
        rawBundle: String,
        keys: List<ProfileSigningKey>,
        currentVersion: Int
    ): VerifiedProfileBundle {
        val root = try {
            JSONObject(rawBundle)
        } catch (error: Exception) {
            throw ProfileVerificationException("签名包不是有效 JSON")
        }
        if (root.opt("format") != BUNDLE_FORMAT) {
            throw ProfileVerificationException("签名包 format 不正确")
        }
        val envelopeVersion = root.integer("envelopeVersion")
        if (envelopeVersion != ENVELOPE_VERSION) {
            throw ProfileVerificationException("不支持的签名包版本：$envelopeVersion")
        }
        val configVersion = root.integer("configVersion")
        if (configVersion == null || configVersion < 1) {
            throw ProfileVerificationException("签名包 configVersion 必须是正整数")
        }
        val keyId = root.opt("keyId") as? String
        if (keyId.isNullOrBlank()) throw ProfileVerificationException("签名包缺少 keyId")
        val signingKey = keys.firstOrNull { it.keyId == keyId }
            ?: throw ProfileVerificationException("签名密钥不匹配（keyId=$keyId）")

        val payloadText = root.opt("payload") as? String
        val payloadBytes = payloadText?.let(ProfileBase64::decode)
        if (payloadBytes == null || payloadBytes.isEmpty()) {
            throw ProfileVerificationException("payload 不是有效的 base64")
        }
        val signatureText = root.opt("signature") as? String
        val signature = signatureText?.let(ProfileBase64::decode)
        if (signature == null || signature.isEmpty()) {
            throw ProfileVerificationException("signature 不是有效的 base64")
        }
        val declaredSha = (root.opt("payloadSha256") as? String)?.lowercase()
        if (declaredSha == null || !declaredSha.matches(Regex("[0-9a-f]{64}"))) {
            throw ProfileVerificationException("payloadSha256 格式不正确")
        }
        val actualSha = sha256Hex(payloadBytes)
        if (actualSha != declaredSha) {
            throw ProfileVerificationException("payload 哈希校验失败")
        }
        val signatureValid = runCatching {
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(signingKey.publicKey)
            verifier.update(payloadBytes)
            verifier.verify(signature)
        }.getOrDefault(false)
        if (!signatureValid) {
            throw ProfileVerificationException("签名校验失败")
        }

        val payload = try {
            JSONObject(String(payloadBytes, Charsets.UTF_8))
        } catch (error: Exception) {
            throw ProfileVerificationException("payload 不是有效 JSON")
        }
        if (payload.opt("formatVersion") != PAYLOAD_FORMAT_VERSION) {
            throw ProfileVerificationException("不支持的规则格式版本")
        }
        val payloadVersion = payload.integer("configVersion")
        if (payloadVersion != configVersion) {
            throw ProfileVerificationException("payload configVersion 与签名包不一致")
        }
        if (configVersion <= currentVersion) {
            throw ProfileVerificationException("拒绝降级：云端版本 $configVersion 不高于本地版本 $currentVersion")
        }
        val profiles = try {
            DeviceProfileParser.parse(String(payloadBytes, Charsets.UTF_8))
        } catch (error: Exception) {
            throw ProfileVerificationException(error.message ?: "规则解析失败")
        }
        return VerifiedProfileBundle(
            configVersion = configVersion,
            keyId = keyId,
            payloadSha256 = actualSha,
            payloadText = String(payloadBytes, Charsets.UTF_8),
            payloadBytes = payloadBytes,
            profiles = profiles
        )
    }

    private fun JSONObject.integer(name: String): Int? {
        val value = opt(name) as? Number ?: return null
        val asDouble = value.toDouble()
        if (asDouble != Math.floor(asDouble) || asDouble > Int.MAX_VALUE || asDouble < Int.MIN_VALUE) return null
        return value.toInt()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
}
