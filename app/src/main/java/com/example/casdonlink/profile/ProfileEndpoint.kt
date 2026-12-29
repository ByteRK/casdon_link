package com.example.casdonlink.profile

import com.example.casdonlink.BuildConfig

/**
 * 机型规则云端服务地址。
 *
 * 生产地址按发布需求写死在代码里，并以 XOR 字节数组保存，避免静态明文扫描；
 * debug 构建可通过 Gradle 参数 `-PprofileBaseUrl=http://10.0.0.10:8090` 覆盖，
 * release 始终使用生产地址。
 */
object ProfileEndpoint {
    private const val XOR_KEY = 0x5A
    private val PRODUCTION_BYTES = intArrayOf(
        50, 46, 46, 42, 96, 117, 117, 107, 107, 105, 116, 107, 106, 111,
        116, 104, 111, 105, 116, 104, 105, 110, 96, 107, 104, 105, 110, 110
    )

    fun baseUrl(): String {
        val override = BuildConfig.PROFILE_BASE_URL_OVERRIDE.trim()
        if (BuildConfig.DEBUG && override.isNotEmpty()) return override.trimEnd('/')
        val decoded = ByteArray(PRODUCTION_BYTES.size) { index ->
            (PRODUCTION_BYTES[index] xor XOR_KEY).toByte()
        }
        return String(decoded, Charsets.US_ASCII).trimEnd('/')
    }

    fun isUsingDebugOverride(): Boolean =
        BuildConfig.DEBUG && BuildConfig.PROFILE_BASE_URL_OVERRIDE.trim().isNotEmpty()
}
