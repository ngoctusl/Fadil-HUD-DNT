package com.fadil.obdhud.data

import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Khách hàng HTTP dùng chung toàn ứng dụng dựa trên OkHttp3:
 * - Tái sử dụng Connection Pool (giữ kết nối TLS/HTTP2 ấm 5 phút) giúp giảm 300–800ms độ trễ
 *   mỗi khi gọi Groq, Gemini hoặc tra cứu thời tiết/địa điểm trên mạng 4G vùng núi Sơn La.
 * - Tự động xử lý chuyển hướng (301/302/307/308) và tự thử lại khi rớt gói ngắn.
 */
object SharedHttpClient {

    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(5_500L, TimeUnit.MILLISECONDS)
            .readTimeout(10_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(10_000L, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    val downloadClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .connectTimeout(20_000L, TimeUnit.MILLISECONDS)
            .readTimeout(60_000L, TimeUnit.MILLISECONDS)
            .writeTimeout(20_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    fun withTimeouts(connectMs: Long, readMs: Long): OkHttpClient {
        return baseClient.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .build()
    }
}
