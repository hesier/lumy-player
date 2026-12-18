package com.hesier.lumy.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import kotlin.coroutines.resumeWithException

/** 发布工作流随 APK 一起上传的 update.json */
@Serializable
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    /** Release 里 APK 附件的文件名 */
    val apk: String,
    val size: Long,
    val sha256: String,
    /** 更新说明，键是 en / zh */
    val notes: Map<String, String> = emptyMap(),
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(raw: String): UpdateInfo = json.decodeFromString(serializer(), raw)
    }
}

/** 下载的文件大小或校验和对不上（镜像返回了错误页面、文件被截断或篡改） */
class UpdateChecksumException(message: String) : IOException(message)

/** Mirror address cannot form a valid HTTP(S) URL. */
class InvalidUpdateUrlException(message: String) : IOException(message)

/** Response body is not a valid update.json manifest (e.g. an HTML error page from a mirror). */
class InvalidUpdateManifestException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * 从 GitHub Release 检查和下载新版本。
 * 版本信息不走 api.github.com，而是和 APK 一样从 Release 附件取：这样两者都能通过同一个镜像下载，也没有 API 的频率限制。
 * 镜像是加在原地址前面的代理前缀。按配置顺序尝试镜像，最后直连 GitHub。
 */
class UpdateClient(
    private val http: OkHttpClient,
    private val repo: String,
    private val github: String = "https://github.com",
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun infoUrl(mirror: String?) = withMirror("$github/$repo/releases/latest/download/update.json", mirror)

    fun apkUrl(info: UpdateInfo, mirror: String?) =
        withMirror("$github/$repo/releases/download/v${info.versionName}/${info.apk}", mirror)

    suspend fun latest(mirrorAddresses: String?): UpdateInfo = withMirrorFallback(mirrorAddresses, ::latestFrom)

    suspend fun testMirrors(addresses: String): List<Pair<String, Result<UpdateInfo>>> = coroutineScope {
        parseMirrors(addresses).map { mirror ->
            async {
                val result = try {
                    val info = withTimeoutOrNull(MIRROR_TEST_TIMEOUT_MS) { latestFrom(mirror) }
                    if (info == null) Result.failure(SocketTimeoutException()) else Result.success(info)
                } catch (error: IOException) {
                    Result.failure(error)
                }
                mirror to result
            }
        }.awaitAll()
    }

    private suspend fun latestFrom(mirror: String?): UpdateInfo = withContext(Dispatchers.IO) {
        // 镜像和 CDN 可能缓存旧的 update.json
        val request = requestFor(infoUrl(mirror)).cacheControl(CacheControl.FORCE_NETWORK).build()
        http.newCall(request).readBody { response ->
            val body = response.checkedBody().string()
            try {
                json.decodeFromString(UpdateInfo.serializer(), body)
            } catch (error: SerializationException) {
                throw InvalidUpdateManifestException("Invalid update manifest from ${request.url.host}", error)
            }
        }
    }

    suspend fun download(info: UpdateInfo, mirrorAddresses: String?, target: File, onProgress: (Long, Long) -> Unit): File =
        withMirrorFallback(mirrorAddresses) { mirror -> downloadFrom(info, mirror, target, onProgress) }

    /** 下载到 [target]，边下边算校验和；先写临时文件，校验通过才改名，失败时不留下半个文件 */
    private suspend fun downloadFrom(info: UpdateInfo, mirror: String?, target: File, onProgress: (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            val call = http.newCall(requestFor(apkUrl(info, mirror)).build())
            val directory = target.absoluteFile.parentFile!!.apply { mkdirs() }
            val partial = File.createTempFile("${target.name}.download-", ".part", directory)
            val context = currentCoroutineContext()
            try {
                // Open before awaiting the response so cancellation cannot race with file creation.
                partial.outputStream().use { output ->
                    call.readBody { response ->
                        val body = response.checkedBody()
                        val digest = MessageDigest.getInstance("SHA-256")
                        var downloaded = 0L
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                context.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                downloaded += n
                                onProgress(downloaded, info.size)
                            }
                        }
                        if (downloaded != info.size) throw UpdateChecksumException("Expected ${info.size} bytes, got $downloaded")
                        val sha = digest.digest().joinToString("") { "%02x".format(it) }
                        if (!sha.equals(info.sha256, ignoreCase = true)) throw UpdateChecksumException("SHA-256 mismatch")
                    }
                }
                ensureActive()
                if (!partial.renameTo(target)) throw IOException("Cannot move ${partial.name}")
                target
            } finally {
                partial.delete()
            }
        }

    private fun requestFor(url: String): Request.Builder =
        Request.Builder().url(url.toHttpUrlOrNull() ?: throw InvalidUpdateUrlException("Invalid update URL: $url"))

    private suspend fun <T> withMirrorFallback(addresses: String?, request: suspend (String?) -> T): T {
        for (mirror in parseMirrors(addresses.orEmpty())) {
            currentCoroutineContext().ensureActive()
            try {
                return request(mirror)
            } catch (_: IOException) {
                // Continue to the next route, including GitHub direct after the last mirror.
            }
        }
        currentCoroutineContext().ensureActive()
        return request(null)
    }

    /** Keep cancellation attached until body processing finishes, including a blocked read. */
    private suspend fun <T> Call.readBody(block: (Response) -> T): T = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                cont.resumeWith(runCatching {
                    response.use {
                        cont.context.ensureActive()
                        block(it)
                    }
                })
            }
        })
    }

    private fun Response.checkedBody() = if (isSuccessful) body!! else throw IOException("HTTP $code ${request.url}")

    companion object {
        private const val MIRROR_TEST_TIMEOUT_MS = 8_000L

        fun parseMirrors(addresses: String): List<String> =
            addresses.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        /** 镜像前缀没写协议时补 https://，末尾统一一个斜杠 */
        fun withMirror(url: String, mirror: String?): String {
            val prefix = mirror?.trim()?.takeIf { it.isNotEmpty() } ?: return url
            val normalized = if (prefix.contains("://")) prefix else "https://$prefix"
            return normalized.trimEnd('/') + "/" + url
        }
    }
}
