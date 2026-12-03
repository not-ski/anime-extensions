package eu.kanade.tachiyomi.animeextension.en.sextb

import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.Collections

internal class StreamWishStreamInterceptor : StreamInterceptor {
    private val playlists = boundedUrls()
    private val segments = boundedUrls()

    fun prepare(video: Video): Video {
        val url = video.videoUrl.toHttpUrlOrNull() ?: return video
        if (!url.encodedPath.startsWith("/stream/") || !url.encodedPath.endsWith(".m3u8")) return video
        playlists[url.toString()] = true
        val existingOptions = video.mpvArgs.firstOrNull { it.first == "demuxer-lavf-o" }?.second
        return video.copy(
            mpvArgs = video.mpvArgs.filterNot { it.first == "demuxer-lavf-o" } +
                ("demuxer-lavf-o" to listOfNotNull(existingOptions, "allowed_extensions=ALL,extension_picky=0").joinToString(",")),
            ffmpegStreamArgs = video.ffmpegStreamArgs.filterNot { it.first == "allowed_extensions" || it.first == "extension_picky" } +
                listOf("allowed_extensions" to "ALL", "extension_picky" to "0"),
        )
    }

    override fun handles(url: HttpUrl): Boolean = playlists.containsKey(url.toString()) || segments.containsKey(url.toString())

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val isPlaylist = playlists.containsKey(request.url.toString())
        val response = chain.proceed(request.newBuilder().removeHeader("Range").build())
        if (!response.isSuccessful || request.method != "GET") return response

        return try {
            if (response.code != 200) throw IOException("StreamWish stream was not returned in full")
            if (isPlaylist) {
                val type = response.body.contentType()
                val content = response.body.string()
                if (!content.trimStart().startsWith("#EXTM3U")) throw IOException("Invalid StreamWish playlist")
                content.lineSequence()
                    .map(String::trim)
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .mapNotNull(response.request.url::resolve)
                    .filter(::isDisguisedSegment)
                    .forEach { segments[it.toString()] = true }
                response.newBuilder()
                    .removeHeader("Content-Length")
                    .removeHeader("Content-Encoding")
                    .removeHeader("Content-Range")
                    .body(content.toResponseBody(type))
                    .build()
            } else {
                val source = response.body.source()
                val peek = source.peek()
                peek.request(MAX_PREFIX + TS_PACKET_SIZE * 2 + 1L)
                val prefix = peek.buffer.readByteArray(minOf(peek.buffer.size, MAX_PREFIX + TS_PACKET_SIZE * 2 + 1L))
                val offset = pngTransportOffset(prefix)
                if (offset == 0) return response
                source.skip(offset.toLong())
                val length = response.body.contentLength().let { if (it >= 0) it - offset else -1 }
                response.newBuilder()
                    .removeHeader("Content-Length")
                    .removeHeader("Content-Encoding")
                    .removeHeader("Content-Range")
                    .removeHeader("Accept-Ranges")
                    .header("Content-Type", MPEG_TS_TYPE.toString())
                    .body(source.asResponseBody(MPEG_TS_TYPE, length))
                    .build()
            }
        } catch (error: Exception) {
            response.close()
            throw error
        }
    }

    private fun isDisguisedSegment(url: HttpUrl): Boolean = url.host.endsWith(".tiktokcdn.com") &&
        url.encodedPath.startsWith("/ad-site-i18n-") &&
        url.encodedPath.endsWith(".image")

    companion object {
        private const val MAX_URLS = 20_000
        private const val MAX_PREFIX = 8192
        private const val TS_PACKET_SIZE = 188
        private val MPEG_TS_TYPE = "video/mp2t".toMediaType()
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

        private fun boundedUrls(): MutableMap<String, Boolean> = Collections.synchronizedMap(
            object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean = size > MAX_URLS
            },
        )

        internal fun pngTransportOffset(prefix: ByteArray): Int {
            if (prefix.size < PNG_SIGNATURE.size || !prefix.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) return 0
            for (offset in PNG_SIGNATURE.size until minOf(MAX_PREFIX, prefix.size - TS_PACKET_SIZE * 2)) {
                if (prefix[offset] == 0x47.toByte() &&
                    prefix[offset + TS_PACKET_SIZE] == 0x47.toByte() &&
                    prefix[offset + TS_PACKET_SIZE * 2] == 0x47.toByte()
                ) {
                    return offset
                }
            }
            throw IOException("StreamWish PNG segment contains no MPEG-TS payload")
        }
    }
}
