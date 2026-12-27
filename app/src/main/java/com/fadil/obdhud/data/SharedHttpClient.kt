package com.fadil.obdhud.data

import android.content.Context
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Khách hàng HTTP dùng chung toàn ứng dụng dựa trên OkHttp3:
 * - Tái sử dụng Connection Pool (giữ kết nối TLS/HTTP2 ấm 5 phút) giúp giảm 300–800ms độ trễ
 *   mỗi khi gọi Groq, Gemini hoặc tra cứu thời tiết/địa điểm trên mạng 4G vùng núi Sơn La.
 * - Hỗ trợ gắn bộ nhớ đệm đĩa 10 MB an toàn cả khi initCache() được gọi trước hoặc sau lần truy cập đầu.
 * - Tự động xử lý chuyển hướng (301/302/307/308) và tự thử lại khi rớt gói ngắn.
 */
object SharedHttpClient {

    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val sharedPool = ConnectionPool(6, 5, TimeUnit.MINUTES)

    @Volatile
    private var httpCache: Cache? = null

    @Volatile
    private var cachedBaseClient: OkHttpClient? = null

    @Volatile
    private var cachedDownloadClient: OkHttpClient? = null

    fun initCache(context: Context) {
        if (httpCache != null) return
        synchronized(this) {
            if (httpCache == null) {
                runCatching {
                    val dir = File(context.applicationContext.cacheDir, "fadil_http_cache")
                    val created = Cache(dir, 10L * 1024L * 1024L)
                    httpCache = created
                    // Nếu baseClient đã khởi tạo trước đó mà chưa có cache, gắn cache ngay vào bản chia sẻ ConnectionPool
                    cachedBaseClient?.let { existing ->
                        cachedBaseClient = existing.newBuilder().cache(created).build()
                    }
                    cachedDownloadClient = null
                }
            }
        }
    }

    val baseClient: OkHttpClient
        get() {
            cachedBaseClient?.let { return it }
            return synchronized(this) {
                cachedBaseClient ?: OkHttpClient.Builder()
                    .connectionPool(sharedPool)
                    .apply { httpCache?.let { cache(it) } }
                    .connectTimeout(5_500L, TimeUnit.MILLISECONDS)
                    .readTimeout(10_000L, TimeUnit.MILLISECONDS)
                    .writeTimeout(10_000L, TimeUnit.MILLISECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .build()
                    .also { cachedBaseClient = it }
            }
        }

    val downloadClient: OkHttpClient
        get() {
            cachedDownloadClient?.let { return it }
            return synchronized(this) {
                cachedDownloadClient ?: baseClient.newBuilder()
                    .connectTimeout(20_000L, TimeUnit.MILLISECONDS)
                    .readTimeout(60_000L, TimeUnit.MILLISECONDS)
                    .writeTimeout(20_000L, TimeUnit.MILLISECONDS)
                    .build()
                    .also { cachedDownloadClient = it }
            }
        }

    fun withTimeouts(connectMs: Long, readMs: Long): OkHttpClient {
        return baseClient.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()
    }
}
