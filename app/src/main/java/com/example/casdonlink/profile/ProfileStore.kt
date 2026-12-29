package com.example.casdonlink.profile

import android.content.Context
import com.example.casdonlink.connection.Diagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

enum class ProfileSource { BUILTIN, CACHE }

/** 当前生效的规则来源与版本，供设置页展示。 */
data class ProfileSnapshot(
    val profiles: List<DeviceProfile>,
    val source: ProfileSource,
    val configVersion: Int,
    val keyId: String = "",
    val updatedAt: Long = 0L
)

/** 一次云端检查的结果；任何失败都不破坏上一份有效缓存。 */
sealed interface ProfileRefreshResult {
    data class Updated(val configVersion: Int, val profileCount: Int) : ProfileRefreshResult
    data class UpToDate(val configVersion: Int, val profileCount: Int) : ProfileRefreshResult
    data class NoRelease(val message: String) : ProfileRefreshResult
    data class Failed(val message: String) : ProfileRefreshResult
}

/**
 * 机型规则来源：验签通过的云端缓存优先，否则回退到 APK 内置 `assets/profiles.json`。
 *
 * 云端拉取顺序：拉取签名包 → 验签/校验版本 → 原子写入本地缓存 → 下次加载使用。
 * 网络失败、404、验签失败、降级或格式不支持都保留上一份有效缓存。
 */
class ProfileStore(context: Context) {
    private val appContext = context.applicationContext
    private val client = ProfileClient()
    private val keys by lazy { ProfileSigningKeys.fromAssets(appContext) }
    private val cacheFile = File(appContext.filesDir, CACHE_DIR).resolve(CACHE_NAME)

    fun load(): List<DeviceProfile> = snapshot().profiles

    fun find(id: String): DeviceProfile? = load().firstOrNull { it.id == id }

    /** 同步读取当前可用规则：有效缓存优先，没有或损坏时回退内置规则，不访问网络。 */
    fun snapshot(): ProfileSnapshot = readCached()?.let {
        ProfileSnapshot(
            profiles = it.profiles,
            source = ProfileSource.CACHE,
            configVersion = it.configVersion,
            keyId = it.keyId,
            updatedAt = cacheFile.lastModified()
        )
    } ?: builtinSnapshot()

    /**
     * 从云端拉取最新签名包并更新缓存。应在 IO 线程调用（内部已切到 IO）。
     * 缓存的 `payloadSha256` 作为 `If-None-Match` 发出，304 时直接保留现有缓存。
     */
    suspend fun refresh(): ProfileRefreshResult = refreshMutex.withLock {
        withContext(Dispatchers.IO) { refreshLocked() }
    }

    private suspend fun refreshLocked(): ProfileRefreshResult {
        val cached = readCached()
        val etag = cached?.let { "\"${it.payloadSha256}\"" }
        val result = try {
            when (val fetched = client.fetchLatest(etag)) {
                is ProfileFetchResult.NotModified -> {
                    if (cached == null) {
                        ProfileRefreshResult.Failed("云端返回 304，但本地没有可用缓存")
                    } else {
                        ProfileRefreshResult.UpToDate(cached.configVersion, cached.profiles.size)
                    }
                }
                is ProfileFetchResult.NoRelease -> ProfileRefreshResult.NoRelease(fetched.message)
                is ProfileFetchResult.Bundle -> {
                    val verified = ProfileBundleVerifier.verify(
                        rawBundle = fetched.raw,
                        keys = keys,
                        currentVersion = cached?.configVersion ?: 0
                    )
                    writeCache(fetched.raw)
                    ProfileRefreshResult.Updated(verified.configVersion, verified.profiles.size)
                }
            }
        } catch (error: Exception) {
            val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            Diagnostics.log("拉取云端机型规则失败：$message")
            ProfileRefreshResult.Failed(message)
        }
        when (result) {
            is ProfileRefreshResult.Updated ->
                Diagnostics.log("云端机型规则已更新到 v${result.configVersion}（${result.profileCount} 个机型）")
            is ProfileRefreshResult.UpToDate ->
                Diagnostics.log("云端机型规则已是最新（v${result.configVersion}）")
            is ProfileRefreshResult.NoRelease ->
                Diagnostics.log("云端暂无机型规则发布：${result.message}")
            is ProfileRefreshResult.Failed -> Unit
        }
        return result
    }

    private fun readCached(): VerifiedProfileBundle? {
        if (!cacheFile.isFile) return null
        return runCatching {
            val raw = cacheFile.readText(Charsets.UTF_8)
            ProfileBundleVerifier.verify(raw, keys, currentVersion = 0)
        }.onFailure {
            Diagnostics.log("机型规则缓存不可用，改用内置规则：${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    private fun builtinSnapshot(): ProfileSnapshot {
        val profiles = runCatching {
            val raw = appContext.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            DeviceProfileParser.parse(raw)
        }.onFailure {
            Diagnostics.log("加载内置机型规则失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(emptyList())
        return ProfileSnapshot(profiles, ProfileSource.BUILTIN, configVersion = 0)
    }

    /** 先写同目录临时文件并 fsync，再原子重命名；失败时保留原缓存。 */
    private fun writeCache(raw: String) {
        val directory = cacheFile.parentFile ?: throw IllegalStateException("规则缓存目录无效")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IllegalStateException("无法创建规则缓存目录")
        }
        val temp = File.createTempFile(CACHE_NAME, ".tmp", directory)
        try {
            FileOutputStream(temp).use { output ->
                output.write(raw.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!temp.renameTo(cacheFile)) {
                throw IllegalStateException("无法写入规则缓存")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private companion object {
        const val ASSET_NAME = "profiles.json"
        const val CACHE_DIR = "profiles"
        const val CACHE_NAME = "latest.json"
        /** 多个页面可能同时触发刷新，串行化拉取与缓存写入。 */
        val refreshMutex = Mutex()
    }
}
