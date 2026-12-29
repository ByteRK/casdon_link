package com.example.casdonlink.profile

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class ProfileFetchException(message: String, val httpStatus: Int = 0) : Exception(message)

/** 设备端规则接口的一次拉取结果。 */
sealed interface ProfileFetchResult {
    data class Bundle(val raw: String, val etag: String?) : ProfileFetchResult
    data class NotModified(val etag: String?) : ProfileFetchResult
    data class NoRelease(val message: String) : ProfileFetchResult
}

/**
 * 云端 `GET /api/device/casdon_link/profiles/v1/latest` 客户端。
 * 返回体是纯签名包 JSON；404 表示尚无规则发布，304 表示本地缓存仍是最新。
 */
class ProfileClient(private val baseUrl: String = ProfileEndpoint.baseUrl()) {
    private val base = baseUrl.trimEnd('/')

    fun fetchLatest(ifNoneMatch: String?): ProfileFetchResult {
        val connection = openConnection("$base/api/device/casdon_link/profiles/v1/latest", "GET")
        try {
            connection.setRequestProperty("Accept", "application/json")
            if (!ifNoneMatch.isNullOrBlank()) {
                connection.setRequestProperty("If-None-Match", ifNoneMatch)
            }
            val status = connection.responseCode
            val etag = connection.getHeaderField("ETag")
            return when (status) {
                HttpURLConnection.HTTP_OK -> {
                    val raw = readBody(connection.inputStream)
                    if (raw.isBlank()) throw ProfileFetchException("云端返回空规则包", status)
                    ProfileFetchResult.Bundle(raw, etag)
                }
                HttpURLConnection.HTTP_NOT_MODIFIED -> ProfileFetchResult.NotModified(etag)
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    val message = runCatching {
                        JSONObject(readBody(connection.errorStream)).optString("message")
                    }.getOrNull().orEmpty().ifBlank { "云端暂无机型规则发布" }
                    ProfileFetchResult.NoRelease(message)
                }
                else -> {
                    val message = runCatching {
                        JSONObject(readBody(connection.errorStream)).optString("message")
                    }.getOrNull().orEmpty().ifBlank { "云端规则服务返回 HTTP $status" }
                    throw ProfileFetchException(message, status)
                }
            }
        } catch (error: ProfileFetchException) {
            throw error
        } catch (error: Exception) {
            throw ProfileFetchException("无法连接云端规则服务：${error.message ?: error.javaClass.simpleName}")
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 15_000
            useCaches = false
            instanceFollowRedirects = false
        }

    private fun readBody(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > MAX_RESPONSE_BYTES) {
                    throw ProfileFetchException("云端规则包过大")
                }
            }
            String(output.toByteArray(), StandardCharsets.UTF_8)
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    }
}
