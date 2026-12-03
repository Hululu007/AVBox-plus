package com.github.avbox.osc.net

import android.net.Uri
import android.util.Xml

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.source

import org.xmlpull.v1.XmlPullParser

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/** WebDAV 远端条目。[name] 为已解码的文件名。 */
data class WebDavEntry(
    val name: String,
    val size: Long,
    val modified: Long,
    val isDir: Boolean,
)

/** WebDAV 操作失败，[kind] 交给界面层映射成本地化文案。 */
class WebDavException(val kind: Kind, message: String? = null) : Exception(message) {
    enum class Kind { CONFIG, NETWORK, AUTH, NOT_FOUND, PERMISSION, REMOTE }
}

/**
 * 最小可用的 WebDAV 客户端，只覆盖备份场景需要的几个方法。
 *
 * 刻意不复用 [HttpClients]：那里挂了代理选择器与 DoH，会把内网 WebDAV 请求一起转发出去。
 */
class WebDavClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
    remoteDir: String,
) {

    private val rootUrl: HttpUrl = normalizeBase(baseUrl)

    private val dirSegments: List<String> = remoteDir
        .split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    /** 探测服务器可用性：对根地址发一次 Depth:0 的 PROPFIND。 */
    fun test() {
        val request = requestBuilder(rootUrl)
            .header("Depth", "0")
            .method(METHOD_PROPFIND, propfindBody())
            .build()
        execute(request) { }
    }

    /** 逐级创建远程目录，已存在时静默忽略。 */
    fun ensureDir() {
        val builder = rootUrl.newBuilder()
        for (segment in dirSegments) {
            builder.addPathSegment(segment)
            mkcol(builder.build())
        }
    }

    /** 列出远程目录下的一级子项，按修改时间倒序。 */
    fun list(): List<WebDavEntry> {
        ensureDir()
        val dirUrl = dirUrl()
        val request = requestBuilder(dirUrl)
            .header("Depth", "1")
            .method(METHOD_PROPFIND, propfindBody())
            .build()
        val entries = ArrayList<WebDavEntry>()
        execute(request) { body ->
            parseMultiStatus(body, dirUrl.encodedPath, entries)
        }
        return entries.sortedByDescending { it.modified }
    }

    fun upload(file: File, name: String, onProgress: (Int) -> Unit) {
        ensureDir()
        val size = file.length()
        var lastPercent = -1
        val body = object : RequestBody() {
            override fun contentType() = MIME_ZIP
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                file.source().use { source ->
                    val buffer = Buffer()
                    while (true) {
                        val read = source.read(buffer, SEGMENT_BYTES.toLong())
                        if (read == -1L) break
                        sink.write(buffer, read)
                        written += read
                        if (size > 0) {
                            val percent = ((written * 100) / size).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        }
        val request = requestBuilder(fileUrl(name)).put(body).build()
        execute(request) { }
        onProgress(100)
    }

    fun download(name: String, target: File, onProgress: (Int) -> Unit) {
        val request = requestBuilder(fileUrl(name)).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw failureOf(response.code)
            val body = response.body
            val total = body.contentLength()
            target.parentFile?.mkdirs()
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(SEGMENT_BYTES)
                    var written = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0) {
                            val percent = ((written * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        }
        onProgress(100)
    }

    fun delete(name: String) {
        val request = requestBuilder(fileUrl(name)).delete().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) throw failureOf(response.code)
        }
    }

    private fun mkcol(url: HttpUrl) {
        val request = requestBuilder(url)
            .method(METHOD_MKCOL, EMPTY_BODY)
            .build()
        client.newCall(request).execute().use { response ->
            when (response.code) {
                201, 200, 204, 301, 302, 405 -> return
                else -> throw failureOf(response.code)
            }
        }
    }

    private fun execute(request: Request, onSuccess: (ResponseBody) -> Unit) {
        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            throw WebDavException(WebDavException.Kind.NETWORK, e.message)
        }
        response.use {
            if (!it.isSuccessful) throw failureOf(it.code)
            onSuccess(it.body)
        }
    }

    private fun failureOf(code: Int): WebDavException {
        val kind = when (code) {
            401 -> WebDavException.Kind.AUTH
            403 -> WebDavException.Kind.PERMISSION
            404 -> WebDavException.Kind.NOT_FOUND
            else -> WebDavException.Kind.REMOTE
        }
        return WebDavException(kind, "HTTP " + code) // i18n: keep(异常消息)
    }

    private fun requestBuilder(url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url)
        if (username.isNotEmpty() || password.isNotEmpty()) {
            builder.header("Authorization", Credentials.basic(username, password))
        }
        return builder
    }

    private fun dirUrl(): HttpUrl = buildUrl(null)

    private fun fileUrl(name: String): HttpUrl = buildUrl(name)

    private fun buildUrl(name: String?): HttpUrl {
        val builder = rootUrl.newBuilder()
        for (segment in dirSegments) builder.addPathSegment(segment)
        if (name != null) builder.addPathSegment(name)
        return builder.build()
    }

    private fun propfindBody(): RequestBody = PROPFIND_XML.toRequestBody(MIME_XML)

    private fun parseMultiStatus(body: ResponseBody, selfPath: String, out: MutableList<WebDavEntry>) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(body.byteStream(), null)

        var href: String? = null
        var size = -1L
        var modified = 0L
        var isDir = false
        var insideResourceType = false
        val text = StringBuilder()
        var field: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> {
                        href = null
                        size = -1L
                        modified = 0L
                        isDir = false
                    }
                    "resourcetype" -> insideResourceType = true
                    "collection" -> if (insideResourceType) isDir = true
                    "href", "getcontentlength", "getlastmodified" -> {
                        field = parser.name
                        text.setLength(0)
                    }
                }
                XmlPullParser.TEXT -> if (field != null) text.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name) {
                    "resourcetype" -> insideResourceType = false
                    "href" -> {
                        if (field == "href") href = text.toString().trim()
                        field = null
                    }
                    "getcontentlength" -> {
                        if (field == "getcontentlength") size = text.toString().trim().toLongOrNull() ?: -1L
                        field = null
                    }
                    "getlastmodified" -> {
                        if (field == "getlastmodified") modified = parseHttpDate(text.toString().trim())
                        field = null
                    }
                    "response" -> {
                        val entry = href?.let { toEntry(it, size, modified, isDir, selfPath) }
                        if (entry != null) out.add(entry)
                        href = null
                    }
                }
            }
            event = parser.next()
        }
    }

    private fun toEntry(
        href: String,
        size: Long,
        modified: Long,
        isDir: Boolean,
        selfPath: String,
    ): WebDavEntry? {
        val path = runCatching { href.toHttpUrl().encodedPath }.getOrElse { href }
        val trimmed = path.trimEnd('/')
        if (trimmed == selfPath.trimEnd('/')) return null
        val rawName = trimmed.substringAfterLast('/')
        if (rawName.isEmpty()) return null
        val name = Uri.decode(rawName)
        return WebDavEntry(name = name, size = size, modified = modified, isDir = isDir)
    }

    private fun parseHttpDate(value: String): Long {
        if (value.isEmpty()) return 0L
        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd HH:mm:ss",
        )
        for (pattern in patterns) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.isLenient = true
                val parsed = format.parse(value)
                if (parsed != null) return parsed.time
            } catch (e: Exception) {
                // 换下一种格式继续尝试
            }
        }
        return 0L
    }

    companion object {
        const val METHOD_PROPFIND = "PROPFIND"
        const val METHOD_MKCOL = "MKCOL"

        private const val SEGMENT_BYTES = 64 * 1024

        private val MIME_ZIP = "application/zip".toMediaType()
        private val MIME_XML = "application/xml; charset=utf-8".toMediaType()

        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

        private const val PROPFIND_XML = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
            "<d:displayname/><d:resourcetype/><d:getcontentlength/><d:getlastmodified/>" +
            "</d:prop></d:propfind>"

        /** 独立的 OkHttpClient：不走应用代理、不走 DoH，超时按备份文件大小放宽。 */
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private fun normalizeBase(baseUrl: String): HttpUrl {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) throw WebDavException(WebDavException.Kind.CONFIG)
            val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://" + trimmed
            }
            val normalized = withScheme.trimEnd('/')
            return try {
                normalized.toHttpUrl()
            } catch (e: IllegalArgumentException) {
                throw WebDavException(WebDavException.Kind.CONFIG, e.message)
            }
        }
    }
}
