package com.fadil.obdhud.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.obd.GpsElevationTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import com.fadil.obdhud.data.SharedHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URL
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bộ tra cứu trực tuyến siêu nhanh chạy ngầm trên HUD (KHÔNG cần mở trình duyệt):
 * 1. Tìm địa chỉ / quán ăn / cây xăng / gara gần vị trí GPS hiện tại qua OpenStreetMap Nominatim
 *    -> trả về tên địa điểm chính xác, tọa độ (lat, lon) và khoảng cách (km) để truyền thẳng vào Vietmap Live / Google Maps.
 * 2. Tra nhanh thông tin cơ bản (thời tiết thực tế tại vị trí xe qua Open-Meteo, kiến thức/địa danh/nhân vật qua Wikipedia tiếng Việt)
 *    để đọc ngay bằng giọng nói mà không cần bật tab, chỉ đẩy sang Gemini Pro khi cần phân tích sâu hơn.
 */
object OnlineQuickLookupEngine {

    data class PlaceResult(
        val name: String,
        val shortAddress: String,
        val lat: Double,
        val lon: Double,
        val distanceKm: Double?,
        val phone: String = "",
        val openingHours: String = "",
        val cuisine: String = "",
        val source: String = "Google",
        val mapsUri: String = ""
    )

    data class WeatherContext(
        val tempC: Int,
        val humidityPct: Int,
        val weatherCode: Int,
        val windKmh: Int,
        val rainProbPct: Int,
        val fetchedAtMs: Long
    )

    @Volatile
    private var cachedWeather: WeatherContext? = null
    @Volatile
    private var lastWeatherAttemptMs: Long = 0L
    @Volatile
    private var cachedAreaName: String? = null
    @Volatile
    private var lastSuggestedPlaces: List<PlaceResult> = emptyList()
    @Volatile
    private var lastSuggestedAtMs: Long = 0L

    private const val WEATHER_CACHE_TTL_MS = 25L * 60L * 1000L
    private const val WEATHER_RETRY_COOLDOWN_MS = 90L * 1000L

    private val REGEX_NEWS_PREFIX = Regex("""^(hãy\s+|cho\s+(anh|em|mình|tôi|ông chủ)\s+(biết|xem|hỏi|nghe)\s+|hỏi\s+|tra\s+mạng\s+|tìm\s+|đọc\s+)""")
    private val REGEX_NEWS_FILLER = Regex("""(?<![\p{L}\p{N}])(nhé|nha|ạ|đi em|đi)(?![\p{L}\p{N}])""")
    private val REGEX_PUNCT_SIMPLE = Regex("""[?!.,]+""")
    private val REGEX_WHITESPACE = Regex("""\s+""")
    private val REGEX_RSS_ITEM_TITLE = Regex("""<item>[\s\S]*?<title>(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?</title>""", RegexOption.IGNORE_CASE)
    private val REGEX_WEATHER_CITY = Regex("""(?i)(?:thời tiết|nhiệt độ|trời)\s+(?:ở|tại|khu vực)\s+([\p{L}\s]{2,32}?)(?:\s+(?:hôm nay|ngày mai|bây giờ|hiện tại|có mưa|thế nào|sao|không|nhé|nha|ạ)|[?!.]|$)""")
    private val REGEX_WIKI_PREFIX = Regex("""^(hãy\s+|cho\s+(anh|em|mình|tôi|ông chủ)\s+(hỏi|biết)\s+|hỏi\s+|tra\s+mạng\s+|tìm\s+hiểu\s+về\s+|kể\s+về\s+|giải\s+thích\s+)""")
    private val REGEX_WIKI_FILLER = Regex("""(?<![\p{L}\p{N}])(là gì|là ai|ở đâu|như thế nào|có nghĩa là gì|bao nhiêu|nhé|nha|ạ)(?![\p{L}\p{N}])""")
    private val REGEX_SENTENCE_SPLIT = Regex("""(?<=[.!?])\s+""")
    private val PLACE_QUERY_REPLACEMENTS = listOf(
        Regex("""(?i)(?<![\p{L}\p{N}])(gần đây|gần nhất|quanh đây|xung quanh|cho anh|cho em|cho mình|giúp anh|giúp mình|với|nhé|nha|ạ)(?![\p{L}\p{N}])""") to " ",
        Regex("""(?i)(?<![\p{L}\p{N}])(cây xăng|cái xăng|chỗ xăng|đổ xăng|bơm xăng|bán xăng|xăng dầu)(?![\p{L}\p{N}])""") to "trạm xăng",
        Regex("""(?i)(?<![\p{L}\p{N}])quán ăn(?![\p{L}\p{N}])""") to "nhà hàng quán ăn",
        Regex("""(?i)(?<![\p{L}\p{N}])sửa xe(?![\p{L}\p{N}])""") to "gara ô tô"
    )
    private val REGEX_HTML_ENTITY_NUM = Regex("""&#(\d+);""")

    /**
     * Tải ngầm thời tiết thực tế theo GPS xe (chạy song song trong lúc chờ lời chào, không bao giờ làm trễ tiếng).
     */
    fun prefetchWeatherContextAsync(context: Context, scope: CoroutineScope) {
        val now = System.currentTimeMillis()
        val cur = cachedWeather
        if (cur != null && now - cur.fetchedAtMs < WEATHER_CACHE_TTL_MS) return
        if (now - lastWeatherAttemptMs < WEATHER_RETRY_COOLDOWN_MS) return
        if (!isOnline(context)) return
        lastWeatherAttemptMs = now
        scope.launch(Dispatchers.IO) {
            fetchAndCacheWeatherContext(context)
        }
    }

    fun fetchAndCacheWeatherContext(context: Context): WeatherContext? {
        if (!isOnline(context)) return cachedWeather
        val coords = getBestAvailableCoords(context) ?: (21.0285 to 105.8542)
        val url = "https://api.open-meteo.com/v1/forecast?latitude=${coords.first}&longitude=${coords.second}" +
            "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=precipitation_probability_max" +
            "&timezone=Asia%2FBangkok&forecast_days=1"
        val jsonStr = httpGetText(url, timeoutMs = 2_500) ?: return cachedWeather
        return runCatching {
            val root = JSONObject(jsonStr)
            val cur = root.getJSONObject("current")
            val temp = cur.optDouble("temperature_2m", Double.NaN)
            if (temp.isNaN()) return cachedWeather
            val hum = cur.optInt("relative_humidity_2m", -1)
            val wCode = cur.optInt("weather_code", 0)
            val wind = cur.optDouble("wind_speed_10m", 0.0).toInt()
            val rainProb = root.optJSONObject("daily")
                ?.optJSONArray("precipitation_probability_max")
                ?.optInt(0, -1) ?: -1
            val ctx = WeatherContext(
                tempC = temp.toInt(),
                humidityPct = hum,
                weatherCode = wCode,
                windKmh = wind,
                rainProbPct = rainProb,
                fetchedAtMs = System.currentTimeMillis()
            )
            cachedWeather = ctx
            ctx
        }.getOrElse { cachedWeather }
    }

    /**
     * Tạo câu chúc & nhắc nhở lái xe thông minh bám sát ngữ cảnh thời tiết thực tế (mưa, sương mù, nắng nóng, rét đậm, gió to, mát mẻ).
     */
    fun getCachedWeatherContext(): WeatherContext? = cachedWeather

    fun getCachedWeatherWish(): String {
        val w = cachedWeather ?: return ""
        if (System.currentTimeMillis() - w.fetchedAtMs > 2L * 60L * 60L * 1000L) return ""
        val t = w.tempC
        return when {
            w.weatherCode in listOf(95, 96, 99, 63, 65, 81, 82) ->
                "Ngoài trời đang mưa khá to khoảng $t độ C, đường trơn và tầm nhìn hẹp — mình nhớ bật đèn chiếu gần, gạt mưa và giữ khoảng cách thật an toàn nhé!"
            w.weatherCode in listOf(51, 53, 55, 61, 80) ->
                "Ngoài trời đang có mưa nhẹ khoảng $t độ C, mặt đường hơi trơn — mình đi đều ga và bật sấy kính nếu hơi mờ nhé!"
            w.weatherCode in listOf(45, 48) ->
                "Trời đang có sương mù khoảng $t độ C, mình nhớ bật đèn sương mù và quan sát kỹ ở các khúc cua nhé!"
            t >= 35 ->
                "Ngoài trời đang nắng nóng tới $t độ C, mình bật điều hòa mát sâu và nhớ uống đủ nước cho tỉnh táo suốt hành trình nhé!"
            t <= 15 ->
                "Ngoài trời đang khá lạnh chỉ khoảng $t độ C, mình để máy nổ êm một chút cho ấm dầu rồi lăn bánh, nhớ giữ ấm người nhé!"
            w.rainProbPct >= 65 ->
                "Hiện trời khoảng $t độ C nhưng hôm nay khả năng có mưa tới ${w.rainProbPct} phần trăm, mình nhớ mang theo ô và kiểm tra gạt mưa trước khi đi xa nhé!"
            w.windKmh >= 30 ->
                "Ngoài trời $t độ C và gió khá mạnh, chạy đoạn đường thoáng mình giữ chắc tay lái nhé!"
            t in 18..29 ->
                "Ngoài trời đang mát mẻ khoảng $t độ C, thời tiết cực đẹp để lăn bánh luôn!"
            t in 30..34 ->
                "Ngoài trời khoảng $t độ C, hơi ấm — chúc một chặng đường thật mát mẻ và thuận lợi nhé!"
            else ->
                "Ngoài trời se lạnh khoảng $t độ C, lái xe rất dễ chịu — chúc chuyến đi thật ấm áp và bình an nhé!"
        }
    }

    /**
     * Trả về loại thời tiết tầm nhìn kém hiện tại ("mưa to" / "sương mù" / null) để nhắc bật đèn chiếu sáng.
     */
    fun getPoorVisibilityWeatherLabel(): String? {
        val w = cachedWeather ?: return null
        if (System.currentTimeMillis() - w.fetchedAtMs > 2L * 60L * 60L * 1000L) return null
        return when {
            w.weatherCode in listOf(45, 48) -> "sương mù"
            w.weatherCode in listOf(63, 65, 81, 82, 95, 96, 99) -> "mưa to"
            else -> null
        }
    }

    fun getCompactWeatherForAi(): String {
        val w = cachedWeather ?: return ""
        if (System.currentTimeMillis() - w.fetchedAtMs > 2L * 60L * 60L * 1000L) return ""
        val cond = when (w.weatherCode) {
            0 -> "trời quang"
            1, 2, 3 -> "có mây"
            45, 48 -> "sương mù"
            51, 53, 55, 61, 80 -> "mưa nhẹ"
            63, 65, 81, 82 -> "mưa to"
            95, 96, 99 -> "mưa giông"
            else -> "ổn định"
        }
        val rainPart = if (w.rainProbPct >= 40) ", khả năng mưa ${w.rainProbPct}%" else ""
        return "thời tiết ngoài trời ${w.tempC}°C ($cond$rainPart)"
    }

    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @SuppressLint("MissingPermission")
    fun getBestAvailableCoords(context: Context): Pair<Double, Double>? {
        GpsElevationTracker.getFreshLiveCoords()?.let { return it }
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val now = System.currentTimeMillis()
            val gpsLoc = runCatching { lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
                ?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }
            val netLoc = runCatching { lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
                ?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }
            val passiveLoc = runCatching { lm?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
                ?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }

            // Ưu tiên TUYỆT ĐỐI GPS vệ tinh (tránh NETWORK_PROVIDER của SIM 4G đầu OXPRO nhảy sai tỉnh hàng trăm km!)
            val gpsFresh = gpsLoc != null && (now - gpsLoc.time) <= 30 * 60_000L
            val bestLoc = when {
                gpsFresh -> gpsLoc
                gpsLoc != null && (netLoc == null || netLoc.accuracy > 2500f || (netLoc.time - gpsLoc.time) < 60 * 60_000L) -> gpsLoc
                netLoc != null && netLoc.accuracy <= 2500f -> netLoc
                passiveLoc != null -> passiveLoc
                else -> gpsLoc ?: netLoc
            }
            if (bestLoc != null && (bestLoc.latitude != 0.0 || bestLoc.longitude != 0.0)) {
                return bestLoc.latitude to bestLoc.longitude
            }
        }
        val prefs = PrefsManager(context)
        if (prefs.lastParkedLat != 0.0 || prefs.lastParkedLon != 0.0) {
            return prefs.lastParkedLat to prefs.lastParkedLon
        }
        return null
    }

    /**
     * Tóm tắt ngắn vị trí GPS hiện có (không chặn mạng) để bơm vào ngữ cảnh AI (Groq / Gemini),
     * đảm bảo AI luôn biết xe đã có tọa độ GPS thật và không bao giờ báo "chưa có vị trí".
     */
    fun getCompactLocationForAi(context: Context): String {
        val coords = getBestAvailableCoords(context)
        val area = cachedAreaName?.takeIf { it.isNotBlank() }
        return when {
            area != null && coords != null -> String.format(
                Locale.US,
                "khu vực %s (GPS %.5f, %.5f)",
                area, coords.first, coords.second
            )
            coords != null -> String.format(
                Locale.US,
                "GPS trực tiếp %.5f, %.5f",
                coords.first, coords.second
            )
            area != null -> "khu vực $area"
            else -> ""
        }
    }

    /**
     * Dịch ngược tọa độ (lat, lon) sang địa chỉ tiếng Việt gọn gàng (đường, xã/phường, huyện/TP, tỉnh)
     * ưu tiên OpenStreetMap Nominatim và dự phòng Android Geocoder.
     */
    fun reverseGeocodeVietnamese(context: Context, lat: Double, lon: Double): String? {
        if (isOnline(context)) {
            val url = String.format(
                Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.6f&lon=%.6f&accept-language=vi&zoom=16",
                lat,
                lon
            )
            val body = httpGetText(url, timeoutMs = 3_200)
            if (!body.isNullOrBlank()) {
                val parsed = runCatching {
                    val obj = JSONObject(body)
                    val addr = obj.optJSONObject("address")
                    if (addr != null) {
                        val road = addr.optString("road").ifBlank { addr.optString("hamlet") }
                        val ward = addr.optString("suburb")
                            .ifBlank { addr.optString("village") }
                            .ifBlank { addr.optString("quarter") }
                            .ifBlank { addr.optString("town") }
                        val district = addr.optString("county")
                            .ifBlank { addr.optString("city_district") }
                            .ifBlank { addr.optString("city") }
                        val province = addr.optString("state")
                            .ifBlank { addr.optString("province") }
                            .ifBlank { addr.optString("region") }
                        val parts = listOf(road, ward, district, province)
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                            .distinct()
                        if (parts.isNotEmpty()) parts.joinToString(", ") else obj.optString("display_name").trim()
                    } else {
                        obj.optString("display_name").trim()
                    }
                }.getOrNull()
                if (!parsed.isNullOrBlank()) {
                    cachedAreaName = parsed
                    return parsed
                }
            }
        }
        return runCatching {
            @Suppress("DEPRECATION")
            val list = android.location.Geocoder(context, Locale("vi", "VN")).getFromLocation(lat, lon, 1)
            val a = list?.firstOrNull() ?: return@runCatching null
            val parts = listOfNotNull(
                a.thoroughfare,
                a.subLocality,
                a.subAdminArea,
                a.adminArea
            ).map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (parts.isNotEmpty()) parts.joinToString(", ") else a.getAddressLine(0)
        }.getOrNull()
    }

    private val NEARBY_RADII_KM = listOf(2.0, 8.0, 20.0, 35.0)
    private const val MAX_NEARBY_RADIUS_KM = 30.0

    /**
     * Tìm địa điểm & địa chỉ chuẩn qua Google trước (Google Maps Web + Android Google Geocoder),
     * chỉ dùng OpenStreetMap Nominatim làm dự phòng khi Google không trả kết quả.
     * Với yêu cầu "gần đây" (preferNearby = true): quét mở rộng dần theo 4 nấc 1 km → 5 km → 15 km → 30 km
     * và khóa cứng trần 30 km để không bao giờ chỉ quán ở tỉnh khác.
     */
    fun findNearestPlace(context: Context, rawQuery: String, preferNearby: Boolean): PlaceResult? {
        if (!isOnline(context)) return null
        val cleaned = normalizePlaceQuery(rawQuery)
        if (cleaned.isBlank()) return null

        val coords = getBestAvailableCoords(context)

        if (preferNearby && coords != null) {
            val synonyms = expandVietnamesePoiQueries(cleaned)
            val genericLow = canonicalizeVietnamesePoiQuery(cleaned).lowercase(Locale("vi", "VN"))
            fun isGenericOnlyName(name: String): Boolean {
                val n = name.trim().lowercase(Locale("vi", "VN"))
                return n.isBlank() || n == genericLow || synonyms.any { it.equals(n, ignoreCase = true) }
            }
            fun pickBestCandidate(pool: List<PlaceResult>, maxR: Double): PlaceResult? {
                val valid = pool
                    .filter { it.distanceKm == null || it.distanceKm <= maxR }
                    .sortedBy { it.distanceKm ?: Double.MAX_VALUE }
                if (valid.isEmpty()) return null
                val nearest = valid.first()
                // Nếu điểm gần nhất không có tên riêng (vd OSM node trống chỉ ghi "Cây xăng") mà có điểm có tên thật sát bên (< 0.45 km) -> ưu tiên điểm có tên thật!
                if (isGenericOnlyName(nearest.name)) {
                    val namedNearby = valid.firstOrNull {
                        !isGenericOnlyName(it.name) &&
                            ((it.distanceKm ?: Double.MAX_VALUE) - (nearest.distanceKm ?: 0.0) <= 0.45)
                    }
                    if (namedNearby != null) return namedNearby
                }
                return nearest
            }

            // Lớp 0 (SIÊU CHÍNH XÁC CHO NÔNG THÔN/SƠN LA): Gemini + Google Search Grounding (trả kết quả Google Local y như điện thoại!)
            val geminiHits = findPlacesViaGeminiGoogleSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = MAX_NEARBY_RADIUS_KM)
            pickBestCandidate(geminiHits, MAX_NEARBY_RADIUS_KM)?.let { return it }
            val groqHits = findPlacesViaGroqWebSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = MAX_NEARBY_RADIUS_KM)
            pickBestCandidate(groqHits, MAX_NEARBY_RADIUS_KM)?.let { return it }

            for (radiusKm in NEARBY_RADII_KM) {
                val pool = mutableListOf<PlaceResult>()

                // Lớp 1: Android Google Geocoder giới hạn chặt trong bán kính hiện tại (kèm ghép tên xã/huyện/tỉnh để Google tìm ra đúng địa điểm gần xe!)
                for (syn in synonyms.take(3)) {
                    pool.addAll(
                        findPlacesViaAndroidGoogleGeocoder(
                            context = context,
                            cleanedQuery = syn,
                            coords = coords,
                            radiusKm = radiusKm,
                            allowNationwide = false,
                            requirePoi = true
                        )
                    )
                    if (pool.any { !isGenericOnlyName(it.name) && (it.distanceKm ?: Double.MAX_VALUE) <= radiusKm }) break
                }

                // Lớp 2: Google Maps Web đa điểm (trích xuất trực tiếp tên quán + tọa độ !3d...!4d... từ dữ liệu nhúng)
                val zoom = when {
                    radiusKm <= 2.5 -> 16
                    radiusKm <= 9.0 -> 14
                    radiusKm <= 22.0 -> 12
                    else -> 11
                }
                if (pool.none { !isGenericOnlyName(it.name) && (it.distanceKm ?: Double.MAX_VALUE) <= radiusKm }) {
                    for (syn in synonyms.take(2)) {
                        pool.addAll(
                            findPlacesViaGoogleMapsWeb(
                                context = context,
                                cleanedQuery = syn,
                                coords = coords,
                                preferNearby = true,
                                zoom = zoom,
                                maxRadiusKm = radiusKm
                            )
                        )
                        if (pool.any { (it.distanceKm ?: Double.MAX_VALUE) <= radiusKm }) break
                    }
                }

                // Lớp 3: Overpass API (thẻ danh mục OSM thực tế)
                pool.addAll(queryOverpassNearby(cleaned, coords, radiusKm, limit = 8))

                // Nếu đã có kết quả Google/Overpass tốt trong bán kính này -> chọn ngay không cần chờ chậm
                pickBestCandidate(pool, radiusKm)?.let { return it }

                // Lớp 4: Photon (Komoot OSM POI) với từ đồng nghĩa VN
                for (syn in synonyms.take(2)) {
                    pool.addAll(queryPhotonNearby(syn, coords, radiusKm = radiusKm, limit = 8, requirePoi = true))
                    if (pool.isNotEmpty()) break
                }
                pickBestCandidate(pool, radiusKm)?.let { return it }

                // Lớp 5: OSM Nominatim giới hạn chặt trong bán kính hiện tại
                pool.addAll(queryNominatimBounded(cleaned, coords, radiusKm, limit = 6).map { it.copy(source = "OSM") })
                pickBestCandidate(pool, radiusKm)?.let { return it }
            }
            return null
        }

        // Địa điểm có tên cụ thể (VD: "Quầy thuốc cô Tuyết", "Bệnh viện Đa khoa Sơn La", "Chợ Chiềng An"):
        // Nếu người lái KHÔNG nêu tên tỉnh/thành khác -> BẮT BUỘC tìm GẦN XE TRƯỚC (bán kính 60 km) qua Google Maps Grounding + Google Geocoder
        // để khớp đúng địa điểm địa phương (vd "Quầy thuốc Bỉm Sữa Ánh Tuyết" 350m ở Muổi Nọi thay vì "Nhà thuốc Cô Tuyết" ở tỉnh khác cách 1.000 km!).
        val areaNow = reverseGeocodeAreaName(context, coords)
        val mentionsOtherRegion = hasExplicitOtherProvinceOrCity(cleaned, areaNow)

        if (coords != null && !mentionsOtherRegion) {
            val localRadiusKm = 60.0
            // 1A. Gemini 2.5 Flash Grounding Google Maps + Google Search khóa bán kính 60 km quanh xe (hỗ trợ khớp tên gần giống như Google!)
            findPlacesViaGeminiGoogleSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = localRadiusKm)
                .firstOrNull { it.distanceKm != null && it.distanceKm <= localRadiusKm }
                ?.let { return it }

            // 1B. Android Google Geocoder giới hạn chặt 50 km quanh xe (không cho vọt toàn quốc!)
            findPlacesViaAndroidGoogleGeocoder(context, cleaned, coords, radiusKm = 50.0, allowNationwide = false, requirePoi = false)
                .firstOrNull()?.let { return it }

            // 1C. Google Maps Web quanh vị trí xe trong bán kính 50 km
            findPlacesViaGoogleMapsWeb(context, cleaned, coords, preferNearby = true, zoom = 13, maxRadiusKm = 50.0)
                .firstOrNull()?.let { return it }

            // 1D. Groq browser_search khóa bán kính 60 km quanh xe
            findPlacesViaGroqWebSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = localRadiusKm)
                .firstOrNull { it.distanceKm != null && it.distanceKm <= localRadiusKm }
                ?.let { return it }

            // 1E. Photon / Nominatim khóa trong 50 km quanh xe
            queryPhotonNearby(cleaned, coords, radiusKm = 50.0, limit = 6, requirePoi = false)
                .firstOrNull()?.let { return it }
            queryNominatimBounded(cleaned, coords, 50.0, limit = 6)
                .firstOrNull()?.let { return it.copy(source = "OSM") }
        }

        // Pha 2 (Toàn quốc — chỉ chạy khi người lái nêu rõ tỉnh/thành khác HOẶC trong 60 km quanh xe không có địa điểm nào):
        // 2A. Gemini Google Maps Grounding + Google Search
        findPlacesViaGeminiGoogleSearch(context, cleaned, coords, preferNearby = false, maxRadiusKm = null)
            .firstOrNull { it.distanceKm != null }
            ?.let { return it }

        // 2B. Android Google Geocoder toàn Việt Nam (ưu tiên kết quả gần xe nhất)
        findPlacesViaAndroidGoogleGeocoder(context, cleaned, coords, radiusKm = null, allowNationwide = true, requirePoi = false)
            .firstOrNull()?.let { return it }

        // 2C. Google Maps Web toàn quốc
        findPlacesViaGoogleMapsWeb(context, cleaned, coords, preferNearby = false, zoom = 13, maxRadiusKm = null)
            .firstOrNull()?.let { return it }

        // 2D. Photon ưu tiên gần xe
        queryPhotonNearby(cleaned, coords, radiusKm = null, limit = 6, requirePoi = false)
            .firstOrNull()?.let { return it }

        // 2E. OSM Nominatim toàn Việt Nam
        val encodedQ = Uri.encode(canonicalizeVietnamesePoiQuery(cleaned))
        val body = httpGetText(
            "https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=5&addressdetails=1&extratags=1&countrycodes=vn&accept-language=vi",
            timeoutMs = 3_500
        ) ?: return null
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        return pickBestPlace(arr, coords)?.copy(source = "OSM")
    }

    private fun expandVietnamesePoiQueries(cleanedQuery: String): List<String> {
        val low = cleanedQuery.lowercase(Locale("vi", "VN")).trim()
        return when {
            listOf("nhà thuốc", "hiệu thuốc", "quầy thuốc", "tiệm thuốc", "quán thuốc", "thuốc tây").any { low == it || low.startsWith("$it ") } ->
                listOf("quầy thuốc", "nhà thuốc", "hiệu thuốc")
            listOf("cây xăng", "trạm xăng", "đổ xăng").any { low == it || low.startsWith("$it ") } ->
                listOf("cây xăng", "petrolimex", "trạm xăng")
            listOf("gara", "garage", "sửa xe", "sửa ô tô", "vá lốp", "làm lốp").any { low == it || low.startsWith("$it ") } ->
                listOf("gara ô tô", "sửa xe ô tô", "vá lốp")
            listOf("quán ăn", "ăn cơm", "nhà hàng").any { low == it } ->
                listOf("quán ăn", "nhà hàng", "quán cơm")
            listOf("cà phê", "cafe", "coffee", "quán nước").any { low == it } ->
                listOf("quán cà phê", "cafe", "cà phê")
            listOf("rửa xe").any { low == it } ->
                listOf("rửa xe ô tô", "rửa xe")
            else -> listOf(canonicalizeVietnamesePoiQuery(cleanedQuery), cleanedQuery).distinct()
        }
    }

    private fun canonicalizeVietnamesePoiQuery(cleanedQuery: String): String {
        val low = cleanedQuery.lowercase(Locale("vi", "VN"))
        return when {
            listOf("quán thuốc", "quầy thuốc", "tiệm thuốc", "hiệu thuốc", "thuốc tây").any { low == it } ->
                "nhà thuốc"
            listOf("cây xăng", "trạm xăng").any { low == it } -> "cây xăng"
            listOf("quán nước", "quán cafe", "tiệm cà phê").any { low == it } -> "cà phê"
            listOf("quán cơm", "quán phở", "quán bún").any { low == it } -> cleanedQuery
            else -> cleanedQuery
        }
    }

    private fun hasExplicitOtherProvinceOrCity(cleanedQuery: String, currentArea: String): Boolean {
        val q = cleanedQuery.lowercase(Locale("vi", "VN"))
        val areaLow = currentArea.lowercase(Locale("vi", "VN"))
        val regions = listOf(
            "hà nội", "tp hcm", "tphcm", "hồ chí minh", "sài gòn", "đà nẵng", "hải phòng", "cần thơ",
            "thanh hóa", "nghệ an", "hà tĩnh", "quảng bình", "quảng trị", "thừa thiên huế", "huế",
            "quảng nam", "đà lạt", "lâm đồng", "nha trang", "khánh hòa", "vũng tàu", "bình dương", "đồng nai",
            "bắc ninh", "bắc giang", "quảng ninh", "hạ long", "hải dương", "hưng yên", "thái bình", "nam định",
            "ninh bình", "hà nam", "vĩnh phúc", "phú thọ", "thái nguyên", "lạng sơn", "cao bằng", "bắc kạn",
            "tuyên quang", "hà giang", "yên bái", "lào cai", "sa pa", "sapa", "lai châu", "điện biên", "hòa bình",
            "nội bài", "tân sơn nhất", "phú quốc", "bình định", "quy nhơn", "gia lai", "đắk lắk", "buôn ma thuột"
        )
        return regions.any { r -> q.contains(r) && !areaLow.contains(r) }
    }

    /**
     * Quét địa điểm theo thẻ danh mục thực tế (Overpass API) trong đúng bán kính
     * và sắp xếp chuẩn xác theo khoảng cách Haversine gần xe nhất.
     */
    private fun queryOverpassNearby(
        cleanedQuery: String,
        coords: Pair<Double, Double>,
        radiusKm: Double,
        limit: Int
    ): List<PlaceResult> {
        val low = cleanedQuery.lowercase(Locale("vi", "VN"))
        val tagFilter = when {
            listOf("cây xăng", "trạm xăng", "đổ xăng", "petrolimex", "pvoil", "xăng").any { low.contains(it) } -> """["amenity"="fuel"]"""
            listOf("trạm sạc", "sạc điện", "sạc xe").any { low.contains(it) } -> """["amenity"="charging_station"]"""
            listOf("cà phê", "cafe", "coffee", "trà sữa", "trà chanh").any { low.contains(it) } -> """["amenity"="cafe"]"""
            listOf("rửa xe", "chăm sóc xe").any { low.contains(it) } -> """["amenity"="car_wash"]"""
            listOf("gara", "garage", "sửa xe", "sửa ô tô", "vá lốp", "vá vỏ", "làm lốp", "thay lốp").any { low.contains(it) } -> """["shop"~"car_repair|tyres"]"""
            listOf("nhà thuốc", "hiệu thuốc", "tiệm thuốc", "quán thuốc", "quầy thuốc", "thuốc tây").any { low.contains(it) } -> """["amenity"="pharmacy"]"""
            listOf("bệnh viện", "phòng khám", "trạm y tế", "y tế", "cấp cứu").any { low.contains(it) } -> """["amenity"~"hospital|clinic|doctors"]"""
            listOf("atm", "rút tiền", "ngân hàng", "bank").any { low.contains(it) } -> """["amenity"~"atm|bank"]"""
            listOf("khách sạn", "nhà nghỉ", "homestay", "hotel", "resort").any { low.contains(it) } -> """["tourism"~"hotel|motel|guest_house|hostel"]"""
            listOf("siêu thị", "bách hóa", "tạp hóa", "tiện lợi", "winmart", "vinmart", "coopmart").any { low.contains(it) } -> """["shop"~"supermarket|convenience|department_store|general"]"""
            listOf("chợ").any { low == it || low.startsWith("chợ ") || low.contains(" chợ") } -> """["amenity"="marketplace"]"""
            listOf("trường học", "trường tiểu học", "trường thcs", "trường thpt", "mầm non", "đại học").any { low.contains(it) } -> """["amenity"~"school|kindergarten|college|university"]"""
            listOf("bưu điện").any { low.contains(it) } -> """["amenity"="post_office"]"""
            listOf("ubnd", "ủy ban", "công an").any { low.contains(it) } -> """["amenity"~"townhall|police"]"""
            listOf("bến xe", "nhà xe").any { low.contains(it) } -> """["amenity"="bus_station"]"""
            listOf("bãi đỗ xe", "bãi gửi xe", "chỗ đỗ xe").any { low.contains(it) } -> """["amenity"="parking"]"""
            listOf("cắt tóc", "làm tóc", "salon tóc", "barber", "spa").any { low.contains(it) } -> """["shop"~"hairdresser|beauty"]"""
            listOf("tiệm bánh", "bánh ngọt", "bánh kem", "bakery").any { low.contains(it) } -> """["shop"="bakery"]"""
            listOf("chùa", "đền", "nhà thờ").any { low.contains(it) } -> """["amenity"="place_of_worship"]"""
            listOf("rạp chiếu phim", "xem phim", "cgv", "lotte cinema").any { low.contains(it) } -> """["amenity"="cinema"]"""
            listOf("quán ăn", "nhà hàng", "phở", "bún", "cơm", "lẩu", "nướng", "nhậu", "ăn sáng", "ăn trưa", "ăn tối", "bánh mì", "hải sản", "đồ ăn").any { low.contains(it) } ->
                """["amenity"~"restaurant|fast_food|food_court|pub|bar"]"""
            else -> return emptyList()
        }
        val radiusMeters = (radiusKm * 1000.0).toInt().coerceIn(800, 35_000)
        val latStr = String.format(Locale.US, "%.6f", coords.first)
        val lonStr = String.format(Locale.US, "%.6f", coords.second)
        val ql = "[out:json][timeout:6];(node$tagFilter(around:$radiusMeters,$latStr,$lonStr);way$tagFilter(around:$radiusMeters,$latStr,$lonStr););out center 40;"
        val encodedQl = Uri.encode(ql)
        val endpoints = listOf(
            "https://overpass-api.de/api/interpreter?data=$encodedQl",
            "https://overpass.kumi.systems/api/interpreter?data=$encodedQl"
        )
        var body: String? = null
        for (ep in endpoints) {
            body = httpGetText(ep, timeoutMs = 3_800)
            if (!body.isNullOrBlank() && body.trimStart().startsWith("{")) break
        }
        if (body.isNullOrBlank()) return emptyList()
        return runCatching {
            val elements = JSONObject(body).optJSONArray("elements") ?: return@runCatching emptyList()
            val out = mutableListOf<PlaceResult>()
            val seen = HashSet<String>()
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                val center = el.optJSONObject("center")
                val la = if (el.has("lat")) el.optDouble("lat", Double.NaN) else center?.optDouble("lat", Double.NaN) ?: Double.NaN
                val lo = if (el.has("lon")) el.optDouble("lon", Double.NaN) else center?.optDouble("lon", Double.NaN) ?: Double.NaN
                if (la.isNaN() || lo.isNaN()) continue
                val distKm = haversineKm(coords.first, coords.second, la, lo)
                if (distKm > radiusKm) continue
                val tags = el.optJSONObject("tags")
                val rawName = tags?.optString("name")?.trim().orEmpty()
                val displayName = rawName.ifBlank { canonicalizeVietnamesePoiQuery(cleanedQuery).replaceFirstChar { it.uppercase() } }
                val key = "${displayName.lowercase(Locale.ROOT)}_${String.format(Locale.US, "%.3f,%.3f", la, lo)}"
                if (!seen.add(key)) continue
                val addrParts = listOfNotNull(
                    tags?.optString("addr:housenumber")?.takeIf { it.isNotBlank() },
                    tags?.optString("addr:street")?.takeIf { it.isNotBlank() },
                    tags?.optString("addr:subdistrict")?.takeIf { it.isNotBlank() },
                    tags?.optString("addr:district")?.takeIf { it.isNotBlank() },
                    tags?.optString("addr:city")?.takeIf { it.isNotBlank() }
                )
                val shortAddr = addrParts.joinToString(", ")
                val phone = tags?.optString("phone")?.ifBlank { tags.optString("contact:phone") }.orEmpty().trim()
                val hours = tags?.optString("opening_hours").orEmpty().trim()
                out.add(PlaceResult(displayName, shortAddr, la, lo, distKm, phone, hours, "", source = "OSM/Map"))
            }
            out.sortedBy { it.distanceKm ?: Double.MAX_VALUE }.take(limit)
        }.getOrDefault(emptyList())
    }

    /**
     * Tìm địa điểm thực tế qua Photon (Komoot OSM) ưu tiên sát tọa độ GPS xe.
     */
    private fun queryPhotonNearby(
        cleanedQuery: String,
        coords: Pair<Double, Double>?,
        radiusKm: Double?,
        limit: Int,
        requirePoi: Boolean
    ): List<PlaceResult> {
        val q = canonicalizeVietnamesePoiQuery(cleanedQuery)
        val encodedQ = Uri.encode(q)
        val urlStr = if (coords != null) {
            val latStr = String.format(Locale.US, "%.5f", coords.first)
            val lonStr = String.format(Locale.US, "%.5f", coords.second)
            "https://photon.komoot.io/api/?q=$encodedQ&lat=$latStr&lon=$lonStr&limit=${(limit * 2).coerceIn(6, 16)}"
        } else {
            "https://photon.komoot.io/api/?q=$encodedQ&limit=${(limit * 2).coerceIn(6, 14)}"
        }
        val body = httpGetText(urlStr, timeoutMs = 2_600) ?: return emptyList()
        return runCatching {
            val features = JSONObject(body).optJSONArray("features") ?: return@runCatching emptyList()
            val out = mutableListOf<PlaceResult>()
            val seen = HashSet<String>()
            val adminTypes = setOf("country", "state", "county", "city", "district", "locality", "suburb", "village", "town", "hamlet", "street", "highway")
            for (i in 0 until features.length()) {
                val feat = features.optJSONObject(i) ?: continue
                val geom = feat.optJSONObject("geometry") ?: continue
                val coordArr = geom.optJSONArray("coordinates") ?: continue
                if (coordArr.length() < 2) continue
                val lo = coordArr.optDouble(0, Double.NaN)
                val la = coordArr.optDouble(1, Double.NaN)
                if (la.isNaN() || lo.isNaN()) continue
                if (la !in 8.0..23.6 || lo !in 102.0..110.0) continue

                val props = feat.optJSONObject("properties") ?: continue
                val cc = props.optString("countrycode").trim().uppercase(Locale.ROOT)
                if (cc.isNotBlank() && cc != "VN") continue

                val osmType = props.optString("type").trim().lowercase(Locale.ROOT)
                val osmKey = props.optString("osm_key").trim().lowercase(Locale.ROOT)
                if (requirePoi && (osmType in adminTypes || osmKey == "boundary" || osmKey == "highway")) {
                    continue
                }

                val distKm = coords?.let { haversineKm(it.first, it.second, la, lo) }
                if (radiusKm != null && distKm != null && distKm > radiusKm) continue

                val name = props.optString("name").trim()
                if (name.isBlank()) continue
                val addrParts = listOf(
                    props.optString("housenumber"),
                    props.optString("street"),
                    props.optString("district"),
                    props.optString("city"),
                    props.optString("state")
                ).map { it.trim() }.filter { it.isNotBlank() && !it.equals(name, ignoreCase = true) }.distinct()
                val shortAddr = addrParts.take(3).joinToString(", ")
                val key = "${name.lowercase(Locale.ROOT)}_${String.format(Locale.US, "%.3f,%.3f", la, lo)}"
                if (!seen.add(key)) continue
                out.add(PlaceResult(name, shortAddr, la, lo, distKm, source = "OSM/Map"))
            }
            if (coords != null) out.sortedBy { it.distanceKm ?: Double.MAX_VALUE }.take(limit) else out.take(limit)
        }.getOrDefault(emptyList())
    }

    private fun queryNominatimBounded(
        cleanedQuery: String,
        coords: Pair<Double, Double>,
        radiusKm: Double,
        limit: Int
    ): List<PlaceResult> {
        val q = canonicalizeVietnamesePoiQuery(cleanedQuery)
        val encodedQ = Uri.encode(q)
        val (lat, lon) = coords
        val delta = (radiusKm / 111.0).coerceIn(0.009, 0.35)
        val left = lon - delta
        val right = lon + delta
        val top = lat + delta
        val bottom = lat - delta
        val urlStr = "https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=$limit&addressdetails=1&extratags=1&countrycodes=vn&accept-language=vi&viewbox=$left,$top,$right,$bottom&bounded=1"
        val body = httpGetText(urlStr, timeoutMs = 2_600) ?: return emptyList()
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val filtered = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val cls = obj.optString("class").lowercase(Locale.ROOT)
            val typ = obj.optString("type").lowercase(Locale.ROOT)
            if (cls == "boundary" || typ == "administrative") continue
            filtered.put(obj)
        }
        return parsePlaceCandidates(filtered, coords)
            .filter { it.distanceKm == null || it.distanceKm <= radiusKm }
    }

    /**
     * Quét đa điểm từ Google Maps Web: đọc tất cả pin thật (!3dLAT!4dLON) và trích xuất tên địa điểm thật
     * ngay trong dữ liệu nhúng (không còn bị rớt vì og:title == "Google Maps" trên trang tìm kiếm).
     */
    private fun findPlacesViaGoogleMapsWeb(
        context: Context,
        cleanedQuery: String,
        coords: Pair<Double, Double>?,
        preferNearby: Boolean,
        zoom: Int = 13,
        maxRadiusKm: Double? = null
    ): List<PlaceResult> {
        return runCatching {
            val searchQuery = if (preferNearby && !cleanedQuery.lowercase(Locale.ROOT).contains("gần")) {
                "$cleanedQuery gần đây"
            } else {
                cleanedQuery
            }
            val encoded = Uri.encode(searchQuery)
            val urlStr = if (coords != null) {
                val latStr = String.format(Locale.US, "%.6f", coords.first)
                val lonStr = String.format(Locale.US, "%.6f", coords.second)
                "https://www.google.com/maps/search/$encoded/@$latStr,$lonStr,${zoom}z?hl=vi&gl=vn"
            } else {
                "https://www.google.com/maps/search/$encoded?hl=vi&gl=vn"
            }
            val req = Request.Builder()
                .url(urlStr)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 10; OXPRO) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.5")
                .get()
                .build()
            val client = SharedHttpClient.withTimeouts(3_000L, 3_000L)
            val (finalUrl, html) = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val bodyStr = resp.body?.string().orEmpty()
                resp.request.url.toString() to bodyStr
            }
            if (html.isBlank()) return@runCatching emptyList()

            fun isValidCoord(la: Double, lo: Double): Boolean {
                if (la !in 8.0..23.6 || lo !in 102.0..110.0) return false
                if (coords != null && kotlin.math.abs(la - coords.first) < 0.00025 && kotlin.math.abs(lo - coords.second) < 0.00025) {
                    return false
                }
                if (coords != null && maxRadiusKm != null) {
                    if (haversineKm(coords.first, coords.second, la, lo) > maxRadiusKm) return false
                }
                return true
            }

            fun extractMeta(prop: String): String {
                val rx1 = Regex("""<meta[^>]+(?:property|itemprop|name)=["']$prop["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                val rx2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|itemprop|name)=["']$prop["']""", RegexOption.IGNORE_CASE)
                val raw = rx1.find(html)?.groupValues?.getOrNull(1)
                    ?: rx2.find(html)?.groupValues?.getOrNull(1)
                    ?: ""
                return decodeHtmlEntities(raw).trim()
            }

            val rawTitle = extractMeta("og:title").ifBlank { extractMeta("name") }
                .replace(" - Google Maps", "", ignoreCase = true)
                .replace("Google Maps", "", ignoreCase = true)
                .trim()
            val metaName = if (rawTitle.contains(" · ")) rawTitle.substringBefore(" · ").trim() else rawTitle
            val metaAddr = if (rawTitle.contains(" · ")) rawTitle.substringAfter(" · ").trim() else ""

            val pinRegex = Regex("""!3d(-?\d{1,2}\.\d{4,})!4d(-?\d{1,3}\.\d{4,})""")
            val out = mutableListOf<PlaceResult>()
            val seen = HashSet<String>()

            fun unescapeJsString(s: String): String {
                return decodeHtmlEntities(
                    s.replace("\\u0026", "&")
                        .replace("\\\"", "\"")
                        .replace("\\n", " ")
                ).trim()
            }

            fun tryAddPin(la: Double, lo: Double, matchStart: Int, sourceBlob: String) {
                if (!isValidCoord(la, lo)) return
                val key = String.format(Locale.US, "%.4f,%.4f", la, lo)
                if (!seen.add(key)) return

                var name = ""
                var addr = ""
                // Tìm chuỗi tên địa điểm gần vị trí pin trong payload Google Maps
                val winStart = (matchStart - 220).coerceAtLeast(0)
                val winEnd = (matchStart + 420).coerceAtMost(sourceBlob.length)
                val window = sourceBlob.substring(winStart, winEnd)
                val quotedStrings = Regex("""(?:\\"|")([^"\\]{3,85})(?:\\"|")""")
                    .findAll(window)
                    .map { unescapeJsString(it.groupValues[1]) }
                    .filter { s ->
                        s.length in 3..80 &&
                            !s.startsWith("http", ignoreCase = true) &&
                            !s.startsWith("0x") &&
                            !s.contains("google.com", ignoreCase = true) &&
                            !s.contains("gstatic.com", ignoreCase = true) &&
                            !s.contains("!1m") &&
                            !s.contains("!3d") &&
                            !s.all { it.isDigit() || it == '.' || it == ',' || it == '-' || it == ':' || it == '/' || it == ' ' } &&
                            s.any { it.isLetter() }
                    }
                    .toList()
                // Ưu tiên chuỗi có từ khóa liên quan hoặc chuỗi tên riêng hợp lệ đầu tiên
                val qWords = cleanedQuery.lowercase(Locale("vi", "VN")).split(" ").filter { it.length >= 2 }
                name = quotedStrings.firstOrNull { s ->
                    val sl = s.lowercase(Locale("vi", "VN"))
                    qWords.any { sl.contains(it) } && !sl.endsWith("gần đây")
                } ?: quotedStrings.firstOrNull { s ->
                    val sl = s.lowercase(Locale("vi", "VN"))
                    !sl.contains("việt nam") && !sl.endsWith("gần đây") && !sl.equals("google", ignoreCase = true)
                }.orEmpty()

                if (name.isBlank() && metaName.isNotBlank() && !metaName.equals("Google", ignoreCase = true) && !metaName.equals(searchQuery, ignoreCase = true)) {
                    name = metaName
                    addr = metaAddr
                }
                if (name.isBlank()) {
                    name = cleanedQuery.replaceFirstChar { it.uppercase() }
                }
                val distKm = coords?.let { haversineKm(it.first, it.second, la, lo) }
                if (maxRadiusKm != null && distKm != null && distKm > maxRadiusKm) return
                out.add(
                    PlaceResult(
                        name = name,
                        shortAddress = addr,
                        lat = la,
                        lon = lo,
                        distanceKm = distKm,
                        source = "Google"
                    )
                )
            }

            pinRegex.find(finalUrl)?.let { m ->
                val la = m.groupValues[1].toDoubleOrNull()
                val lo = m.groupValues[2].toDoubleOrNull()
                if (la != null && lo != null) tryAddPin(la, lo, m.range.first, finalUrl)
            }
            for (m in pinRegex.findAll(html)) {
                val la = m.groupValues[1].toDoubleOrNull()
                val lo = m.groupValues[2].toDoubleOrNull()
                if (la != null && lo != null) {
                    tryAddPin(la, lo, m.range.first, html)
                    if (out.size >= 8) break
                }
            }

            val sorted = out.sortedBy { it.distanceKm ?: Double.MAX_VALUE }
            // Bổ sung địa chỉ ngắn cho kết quả gần nhất nếu còn trống
            if (sorted.isNotEmpty() && sorted.first().shortAddress.isBlank()) {
                val first = sorted.first()
                val rev = reverseGeocodeVietnamese(context, first.lat, first.lon).orEmpty()
                if (rev.isNotBlank()) {
                    return@runCatching listOf(first.copy(shortAddress = rev)) + sorted.drop(1)
                }
            }
            sorted
        }.getOrDefault(emptyList())
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeAreaName(context: Context, coords: Pair<Double, Double>?): String {
        if (coords == null) return ""
        return runCatching {
            val geocoder = android.location.Geocoder(context, Locale("vi", "VN"))
            @Suppress("DEPRECATION")
            val list = geocoder.getFromLocation(coords.first, coords.second, 1) ?: return@runCatching ""
            val a = list.firstOrNull() ?: return@runCatching ""
            listOfNotNull(
                a.subLocality?.takeIf { it.isNotBlank() },
                a.subAdminArea?.takeIf { it.isNotBlank() },
                a.adminArea?.takeIf { it.isNotBlank() }
            ).distinct().joinToString(", ")
        }.getOrDefault("")
    }

    /**
     * Tìm địa điểm gần xe bằng Gemini 2.5 Flash + Google Search Grounding (cho kết quả Google Maps/Local thật ở cả vùng nông thôn như Sơn La).
     */
    private fun findPlacesViaGeminiGoogleSearch(
        context: Context,
        cleanedQuery: String,
        coords: Pair<Double, Double>?,
        preferNearby: Boolean,
        maxRadiusKm: Double? = null
    ): List<PlaceResult> {
        val apiKeys = com.fadil.obdhud.data.PrefsManager(context).getGeminiApiKeyList()
        if (apiKeys.isEmpty()) return emptyList()
        val area = reverseGeocodeAreaName(context, coords)
        val locHint = when {
            coords != null && area.isNotBlank() ->
                "khu vực $area (tọa độ GPS ${String.format(Locale.US, "%.5f, %.5f", coords.first, coords.second)})"
            coords != null ->
                "tọa độ GPS ${String.format(Locale.US, "%.5f, %.5f", coords.first, coords.second)} tại Việt Nam"
            else -> "Việt Nam"
        }
        val prompt = buildString {
            append("Tìm tối đa 8 địa điểm THẬT trên Google Maps khớp với \"$cleanedQuery\" ")
            if (preferNearby) append("gần nhất quanh ") else append("tại ")
            append("$locHint. ")
            if (maxRadiusKm != null) {
                append("CHỈ lấy các địa điểm nằm trong bán kính ${maxRadiusKm.toInt()} km quanh tọa độ GPS trên. ")
                append("Nếu ở gần không có tên khớp 100% từng chữ, HÃY ưu tiên địa điểm cùng loại và có tên gần giống hoặc chung tên riêng ở ngay khu vực gần xe (ví dụ gọi 'quầy thuốc cô Tuyết' thì lấy 'Quầy thuốc Ánh Tuyết' ở gần xe, TUYỆT ĐỐI KHÔNG lấy địa điểm trùng tên ở tỉnh khác cách hàng trăm km). ")
            }
            append("Ưu tiên tuyệt đối các địa điểm có vị trí ghim rõ trên Google Maps kèm tọa độ GPS chính xác (lat, lon). ")
            append("Nếu KHÔNG có tọa độ lat/lon thật từ kết quả tìm kiếm thì để \"lat\":null,\"lon\":null — TUYỆT ĐỐI KHÔNG tự bịa tọa độ hoặc copy tọa độ của xe. ")
            append("Chỉ trả về DUY NHẤT một mảng JSON hợp lệ (không giải thích, không markdown): ")
            append("[{\"name\":\"Tên thật\",\"address\":\"Địa chỉ đầy đủ (xã/phường, huyện, tỉnh)\",\"lat\":null,\"lon\":null}]")
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val client = SharedHttpClient.withTimeouts(6_000L, 12_000L)

        fun buildPayload(useMapsGrounding: Boolean): String {
            val toolsArr = JSONArray().apply {
                if (useMapsGrounding) put(JSONObject().put("google_maps", JSONObject()))
                put(JSONObject().put("google_search", JSONObject()))
            }
            return JSONObject().apply {
                put("contents", JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                    }
                ))
                put("tools", toolsArr)
                if (useMapsGrounding && coords != null) {
                    put("toolConfig", JSONObject().put(
                        "retrievalConfig",
                        JSONObject().put(
                            "latLng",
                            JSONObject()
                                .put("latitude", coords.first)
                                .put("longitude", coords.second)
                        )
                    ))
                }
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("maxOutputTokens", 1400)
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                })
            }.toString()
        }

        for (apiKey in apiKeys.take(3)) {
            val hitList = runCatching {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
                var respText = ""
                var usedMaps = false
                // Ưu tiên gọi Google Maps Grounding + Google Search cùng lúc (có latLng), fallback Google Search nếu key chưa mở Maps tool
                for (tryMaps in listOf(true, false)) {
                    val req = Request.Builder()
                        .url(url)
                        .post(buildPayload(tryMaps).toRequestBody(mediaType))
                        .build()
                    val (code, body) = client.newCall(req).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                    if (code in 200..299 && body.isNotBlank()) {
                        respText = body
                        usedMaps = tryMaps
                        break
                    }
                    if (code == 401 || code == 403 || code == 429) break
                }
                if (respText.isBlank()) return@runCatching emptyList<PlaceResult>()
                val rootObj = JSONObject(respText)
                val cand0 = rootObj.optJSONArray("candidates")?.optJSONObject(0) ?: return@runCatching emptyList<PlaceResult>()

                // Đọc link Google Maps thật từ groundingMetadata.groundingChunks[].maps (giống hệt link chia sẻ Google Maps!)
                val mapsUriByTitle = LinkedHashMap<String, Pair<String, String>>() // normTitle -> (title, uri)
                val chunks = cand0.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
                if (chunks != null) {
                    for (ci in 0 until chunks.length()) {
                        val mObj = chunks.optJSONObject(ci)?.optJSONObject("maps") ?: continue
                        val mTitle = mObj.optString("title").trim()
                        val mUri = mObj.optString("uri").trim()
                        if (mTitle.length >= 2 && mUri.startsWith("http")) {
                            mapsUriByTitle[mTitle.lowercase(Locale.ROOT)] = mTitle to mUri
                        }
                    }
                }

                val parts = cand0.optJSONObject("content")?.optJSONArray("parts")
                val sb = StringBuilder()
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
                val arr = extractFirstJsonObjectArray(sb.toString().trim())
                val rawItems = mutableListOf<Triple<String, String, Pair<Double, Double>>>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim()
                        val addr = obj.optString("address").trim()
                        if (name.length < 2) continue
                        val la = obj.optDouble("lat", Double.NaN)
                        val lo = obj.optDouble("lon", Double.NaN)
                        rawItems.add(Triple(name, addr, la to lo))
                    }
                }
                // Bổ sung thêm các điểm thật từ groundingChunks.maps nếu model bỏ sót trong JSON
                for ((_, pair) in mapsUriByTitle) {
                    val (mTitle, _) = pair
                    if (rawItems.none { it.first.equals(mTitle, ignoreCase = true) }) {
                        rawItems.add(Triple(mTitle, area, Double.NaN to Double.NaN))
                    }
                }

                val withRealCoords = mutableListOf<PlaceResult>()
                val withoutRealCoords = mutableListOf<PlaceResult>()
                val seen = HashSet<String>()
                val srcTag = if (usedMaps) "Google Maps" else "Google Search"

                for ((name, addr, ll) in rawItems.take(8)) {
                    val key = name.lowercase(Locale.ROOT)
                    if (!seen.add(key)) continue
                    // Chặn địa điểm ở tỉnh khác khi đang tìm quanh xe (tránh AI bịa tọa độ 1km cho quán ở tỉnh khác cách 100km!)
                    if (maxRadiusKm != null && isAddressInDifferentProvince(addr, area)) continue

                    val verified = verifyAiPlaceCoords(
                        context = context,
                        name = name,
                        addr = addr,
                        area = area,
                        aiLat = ll.first,
                        aiLon = ll.second,
                        coords = coords,
                        preferNearby = preferNearby,
                        maxRadiusKm = maxRadiusKm
                    )
                    // Ghép link Google Maps thật nếu khớp tên trong groundingChunks
                    val matchedMapsUri = mapsUriByTitle[key]?.second
                        ?: mapsUriByTitle.entries.firstOrNull { (k, _) -> k.contains(key) || key.contains(k) }?.value?.second
                        ?: ""
                    if (verified != null) {
                        val (la, lo, distKm) = verified
                        if (maxRadiusKm != null && distKm != null && distKm > maxRadiusKm) continue
                        withRealCoords.add(
                            PlaceResult(
                                name = name,
                                shortAddress = addr,
                                lat = la,
                                lon = lo,
                                distanceKm = distKm,
                                source = srcTag,
                                mapsUri = matchedMapsUri
                            )
                        )
                    } else if (coords != null && !isAddressInDifferentProvince(addr, area)) {
                        withoutRealCoords.add(
                            PlaceResult(
                                name = name,
                                shortAddress = addr,
                                lat = coords.first,
                                lon = coords.second,
                                distanceKm = null,
                                source = srcTag,
                                mapsUri = matchedMapsUri
                            )
                        )
                    }
                }
                // LUÔN ưu tiên điểm CÓ TỌA ĐỘ THẬT gần xe nhất (sắp tăng dần theo khoảng cách), chỉ dùng điểm không tọa độ nếu cả 8 điểm đều không có!
                val sortedReal = if (coords != null) withRealCoords.sortedBy { it.distanceKm ?: Double.MAX_VALUE } else withRealCoords
                if (sortedReal.isNotEmpty()) sortedReal + withoutRealCoords else withoutRealCoords
            }.getOrDefault(emptyList())
            if (hitList.isNotEmpty()) return hitList
        }
        return emptyList()
    }

    /**
     * Tận dụng trực tiếp kho Groq API Key sẵn có của người dùng (PrefsManager.getGroqApiKeyList())
     * cùng công cụ tìm kiếm web tích hợp `browser_search` của `openai/gpt-oss-20b` / `openai/gpt-oss-120b`
     * để tìm địa điểm thực tế (hiệu thuốc, trường học, quán ăn...) ở Sơn La mà không cần thêm Gemini API Key.
     */
    private fun findPlacesViaGroqWebSearch(
        context: Context,
        cleanedQuery: String,
        coords: Pair<Double, Double>?,
        preferNearby: Boolean,
        maxRadiusKm: Double? = null
    ): List<PlaceResult> {
        val prefs = com.fadil.obdhud.data.PrefsManager(context)
        if (!prefs.groqEnabled) return emptyList()
        val keys = prefs.getGroqApiKeyList()
        if (keys.isEmpty()) return emptyList()
        val area = reverseGeocodeAreaName(context, coords)
        val locHint = when {
            coords != null && area.isNotBlank() ->
                "khu vực $area (GPS ${String.format(Locale.US, "%.5f, %.5f", coords.first, coords.second)})"
            coords != null ->
                "tọa độ GPS ${String.format(Locale.US, "%.5f, %.5f", coords.first, coords.second)} tại Việt Nam"
            else -> "Việt Nam"
        }
        val prompt = buildString {
            append("Dùng công cụ browser_search để tìm tối đa 8 địa điểm THẬT khớp với \"$cleanedQuery\" ")
            if (preferNearby) append("gần nhất quanh ") else append("tại ")
            append("$locHint. ")
            if (maxRadiusKm != null) {
                append("CHỈ lấy địa điểm trong bán kính ${maxRadiusKm.toInt()} km quanh khu vực trên; nếu không khớp 100% từng chữ thì lấy địa điểm cùng loại có tên gần giống ở ngay khu vực gần xe, KHÔNG lấy tỉnh khác cách hàng trăm km. ")
            }
            append("Chỉ trả về DUY NHẤT một mảng JSON hợp lệ (không giải thích, không markdown): ")
            append("[{\"name\":\"Tên thật\",\"address\":\"Địa chỉ ngắn\",\"lat\":21.12345,\"lon\":103.12345}]")
        }
        val models = listOf("openai/gpt-oss-20b", "openai/gpt-oss-120b")
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val client = SharedHttpClient.withTimeouts(6_000L, 12_000L)
        for (model in models) {
            for (apiKey in keys.take(2)) {
                val res = runCatching {
                    val bodyJson = JSONObject().apply {
                        put("model", model)
                        put("temperature", 0.1)
                        put("max_tokens", 900)
                        put("reasoning_effort", "low")
                        put("tools", JSONArray().put(JSONObject().put("type", "browser_search")))
                        put("messages", JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put("content", prompt)
                            }
                        ))
                    }
                    val req = Request.Builder()
                        .url("https://api.groq.com/openai/v1/chat/completions")
                        .header("Authorization", "Bearer $apiKey")
                        .post(bodyJson.toString().toRequestBody(mediaType))
                        .build()
                    val respText = client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching emptyList<PlaceResult>()
                        resp.body?.string().orEmpty()
                    }
                    if (respText.isBlank()) return@runCatching emptyList<PlaceResult>()
                    val content = JSONObject(respText)
                        .optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content")
                        .orEmpty()
                        .trim()
                    val arr = extractFirstJsonObjectArray(content) ?: return@runCatching emptyList<PlaceResult>()
                    val out = mutableListOf<PlaceResult>()
                    val seen = HashSet<String>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("name").trim()
                        val addr = obj.optString("address").trim()
                        if (name.length < 2) continue
                        if (maxRadiusKm != null && isAddressInDifferentProvince(addr, area)) continue
                        val rawLa = obj.optDouble("lat", Double.NaN)
                        val rawLo = obj.optDouble("lon", Double.NaN)
                        val verified = verifyAiPlaceCoords(
                            context = context,
                            name = name,
                            addr = addr,
                            area = area,
                            aiLat = rawLa,
                            aiLon = rawLo,
                            coords = coords,
                            preferNearby = preferNearby,
                            maxRadiusKm = maxRadiusKm
                        )
                        val finalLat: Double
                        val finalLon: Double
                        val distKm: Double?
                        if (verified != null) {
                            finalLat = verified.first
                            finalLon = verified.second
                            distKm = verified.third
                            if (maxRadiusKm != null && distKm != null && distKm > maxRadiusKm) continue
                        } else if (coords != null && !isAddressInDifferentProvince(addr, area)) {
                            finalLat = coords.first
                            finalLon = coords.second
                            distKm = null
                        } else {
                            continue
                        }
                        val key = name.lowercase(Locale.ROOT)
                        if (!seen.add(key)) continue
                        out.add(PlaceResult(name = name, shortAddress = addr, lat = finalLat, lon = finalLon, distanceKm = distKm, source = "Groq Search"))
                    }
                    if (coords != null) out.sortedWith(compareBy<PlaceResult> { it.distanceKm == null }.thenBy { it.distanceKm ?: Double.MAX_VALUE }) else out
                }.getOrDefault(emptyList())
                if (res.isNotEmpty()) return res
            }
        }
        return emptyList()
    }

    /**
     * Kiểm tra địa chỉ trả về có thuộc tỉnh/thành phố khác với khu vực hiện tại của xe không
     * (chặn AI ghép nhầm tọa độ giả ~1 km cho địa điểm thật nằm ở tỉnh khác cách hàng trăm km).
     */
    private fun isAddressInDifferentProvince(address: String, currentArea: String): Boolean {
        if (address.isBlank() || currentArea.isBlank()) return false
        val addrFold = CarAppLauncher.foldVietnamese(address)
        val areaFold = CarAppLauncher.foldVietnamese(currentArea)
        val provinces = listOf(
            "ha noi", "tp hcm", "ho chi minh", "sai gon", "hai phong", "da nang", "can tho",
            "son la", "dien bien", "lai chau", "lao cai", "yen bai", "hoa binh", "phu tho",
            "ha giang", "cao bang", "bac kan", "tuyen quang", "thai nguyen", "lang son",
            "quang ninh", "bac giang", "bac ninh", "vinh phuc", "hai duong", "hung yen",
            "thai binh", "ha nam", "nam dinh", "ninh binh", "thanh hoa", "nghe an", "ha tinh",
            "quang binh", "quang tri", "thua thien hue", "hue", "quang nam", "quang ngai",
            "binh dinh", "phu yen", "khanh hoa", "nha trang", "ninh thuan", "binh thuan",
            "kon tum", "gia lai", "dak lak", "dak nong", "lam dong", "da lat", "binh phuoc",
            "tay ninh", "binh duong", "dong nai", "ba ria", "vung tau", "long an", "tien giang",
            "ben tre", "tra vinh", "vinh long", "dong thap", "an giang", "kien giang", "phu quoc",
            "hau giang", "soc trang", "bac lieu", "ca mau"
        )
        val currentProv = provinces.firstOrNull { areaFold.contains(it) } ?: return false
        val addrProv = provinces.firstOrNull { addrFold.contains(it) } ?: return false
        return addrProv != currentProv
    }

    /**
     * Xác thực tọa độ địa điểm do AI trả về bằng Geocoder thật (Android Google Geocoder / Nominatim).
     * LUÔN ưu tiên tọa độ thật từ Geocoder để tính khoảng cách chính xác — KHÔNG bao giờ tin mù tọa độ AI tự bịa quanh xe!
     */
    private fun verifyAiPlaceCoords(
        context: Context,
        name: String,
        addr: String,
        area: String,
        aiLat: Double,
        aiLon: Double,
        coords: Pair<Double, Double>?,
        preferNearby: Boolean,
        maxRadiusKm: Double?
    ): Triple<Double, Double, Double?>? {
        // 1. Luôn tra Geocoder thật bằng tên + địa chỉ trước (cho tọa độ thật 100%, phát hiện ngay nếu cách >100km!)
        val geoQueryFull = when {
            addr.isNotBlank() -> "$name, $addr"
            area.isNotBlank() -> "$name, $area"
            else -> name
        }
        val geoHit = findPlacesViaAndroidGoogleGeocoder(
            context,
            geoQueryFull,
            coords,
            radiusKm = null, // Tra không khóa bán kính để biết ĐÚNG khoảng cách thật của địa chỉ!
            allowNationwide = true,
            requirePoi = false
        ).firstOrNull() ?: if (addr.isNotBlank()) {
            // Dự phòng tra riêng địa chỉ nếu tên quán nhỏ chưa lên Geocoder
            findPlacesViaAndroidGoogleGeocoder(
                context, addr, coords, radiusKm = null, allowNationwide = true, requirePoi = false
            ).firstOrNull()
        } else {
            null
        } ?: if (coords != null) {
            queryNominatimBounded(geoQueryFull, coords, maxRadiusKm ?: 40.0, limit = 2).firstOrNull()
        } else {
            null
        }

        if (geoHit != null && geoHit.lat in 8.0..23.6 && geoHit.lon in 102.0..110.0) {
            val realDist = coords?.let { haversineKm(it.first, it.second, geoHit.lat, geoHit.lon) }
            if (maxRadiusKm != null && realDist != null && realDist > maxRadiusKm) {
                // Địa chỉ thật nằm cách quá xa -> loại thẳng, không dùng tọa độ AI tự bịa!
                return null
            }
            return Triple(geoHit.lat, geoHit.lon, realDist)
        }

        // 2. Nếu Geocoder không có điểm đó (quán nhỏ vùng sâu) -> chỉ chấp nhận tọa độ AI khi:
        //    - Nằm trong VN, không trùng sát tọa độ xe (< 80m, dấu hiệu AI copy GPS xe),
        //    - Có địa chỉ xác nhận cùng khu vực/tỉnh hiện tại.
        val aiValid = !aiLat.isNaN() && !aiLon.isNaN() && aiLat in 8.0..23.6 && aiLon in 102.0..110.0
        if (!aiValid) return null
        if (maxRadiusKm != null && (addr.isBlank() || isAddressInDifferentProvince(addr, area))) return null
        val aiDist = coords?.let { haversineKm(it.first, it.second, aiLat, aiLon) }
        if (aiDist != null && aiDist < 0.08) return null // AI copy y nguyên tọa độ xe
        if (maxRadiusKm != null && aiDist != null && aiDist > maxRadiusKm) return null
        return Triple(aiLat, aiLon, aiDist)
    }

    private fun extractFirstJsonObjectArray(raw: String): JSONArray? {
        var searchFrom = 0
        while (searchFrom < raw.length) {
            val s = raw.indexOf('[', searchFrom)
            if (s < 0) return null
            var depth = 0
            var inStr = false
            var esc = false
            for (i in s until raw.length) {
                val c = raw[i]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) {
                                val cand = raw.substring(s, i + 1)
                                val parsed = runCatching { JSONArray(cand) }.getOrNull()
                                if (parsed != null && parsed.length() > 0 && parsed.optJSONObject(0) != null) {
                                    return parsed
                                }
                                break
                            }
                        }
                    }
                }
            }
            searchFrom = s + 1
        }
        return null
    }

    private fun findPlacesViaAndroidGoogleGeocoder(
        context: Context,
        cleanedQuery: String,
        coords: Pair<Double, Double>?,
        radiusKm: Double?,
        allowNationwide: Boolean,
        requirePoi: Boolean = false
    ): List<PlaceResult> {
        return runCatching {
            if (!android.location.Geocoder.isPresent()) return@runCatching emptyList()
            val geocoder = android.location.Geocoder(context, Locale("vi", "VN"))
            var list: List<android.location.Address>? = null
            if (coords != null && radiusKm != null) {
                val delta = (radiusKm / 111.0).coerceIn(0.015, 0.55)
                val sLat = (coords.first - delta).coerceAtLeast(-89.0)
                val wLon = (coords.second - delta).coerceAtLeast(-179.0)
                val nLat = (coords.first + delta).coerceAtMost(89.0)
                val eLon = (coords.second + delta).coerceAtMost(179.0)
                list = runCatching {
                    geocoder.getFromLocationName(cleanedQuery, 8, sLat, wLon, nLat, eLon)
                }.getOrNull()
                if (list.isNullOrEmpty()) {
                    val areaHint = reverseGeocodeAreaName(context, coords)
                    if (areaHint.isNotBlank() && !cleanedQuery.contains(areaHint, ignoreCase = true)) {
                        list = runCatching {
                            geocoder.getFromLocationName("$cleanedQuery, $areaHint", 8, sLat, wLon, nLat, eLon)
                        }.getOrNull()
                    }
                }
            }
            if (list.isNullOrEmpty() && allowNationwide) {
                val queryVn = if (cleanedQuery.lowercase(Locale.ROOT).contains("việt nam") || cleanedQuery.lowercase(Locale.ROOT).contains("vietnam")) {
                    cleanedQuery
                } else {
                    "$cleanedQuery, Việt Nam"
                }
                list = runCatching { geocoder.getFromLocationName(queryVn, 5) }.getOrNull()
            }
            if (list.isNullOrEmpty()) return@runCatching emptyList()

            val seen = HashSet<String>()
            val candidates = list.mapNotNull { addr ->
                if (!addr.hasLatitude() || !addr.hasLongitude()) return@mapNotNull null
                val la = addr.latitude
                val lo = addr.longitude
                if (la !in 8.0..23.6 || lo !in 102.0..110.0) return@mapNotNull null
                val distKm = coords?.let { haversineKm(it.first, it.second, la, lo) }
                if (radiusKm != null && distKm != null && distKm > radiusKm) return@mapNotNull null

                val feat = addr.featureName?.trim().orEmpty()
                val adminVals = listOfNotNull(addr.adminArea, addr.subAdminArea, addr.locality, addr.subLocality, addr.countryName)
                    .map { it.trim().lowercase(Locale("vi", "VN")) }
                val isPureAdmin = feat.isBlank() ||
                    feat.lowercase(Locale("vi", "VN")) in adminVals ||
                    feat.all { it.isDigit() || it == '-' || it == '/' || it == '+' || it == ' ' }
                if (requirePoi && isPureAdmin) return@mapNotNull null

                val fullLine = addr.getAddressLine(0)?.trim().orEmpty()
                val parts = listOfNotNull(
                    addr.thoroughfare,
                    addr.subLocality,
                    addr.subAdminArea,
                    addr.adminArea
                ).map { it.trim() }.filter { it.isNotBlank() && !it.equals(feat, ignoreCase = true) }.distinct()
                val shortAddr = if (parts.isNotEmpty()) parts.joinToString(", ") else fullLine
                val placeName = if (feat.isNotBlank() && feat.length >= 3 && !isPureAdmin) feat else cleanedQuery.replaceFirstChar { it.uppercase() }
                val key = "${placeName.lowercase(Locale.ROOT)}_${String.format(Locale.US, "%.3f,%.3f", la, lo)}"
                if (!seen.add(key)) return@mapNotNull null
                PlaceResult(
                    name = placeName,
                    shortAddress = shortAddr,
                    lat = la,
                    lon = lo,
                    distanceKm = distKm,
                    source = "Google"
                )
            }
            if (coords != null) candidates.sortedBy { it.distanceKm ?: Double.MAX_VALUE } else candidates
        }.getOrDefault(emptyList())
    }

    /**
     * Tìm danh sách 3-5 quán ăn / nhà hàng / cà phê / địa điểm gần xe nhất theo 4 nấc 1 km → 5 km → 15 km → 30 km
     * (ưu tiên POI thực tế Overpass + Photon + Nominatim, khóa cứng trần 30 km) và lưu cache 5 phút.
     */
    fun findNearbyPlaces(context: Context, rawQuery: String, limit: Int = 4): List<PlaceResult> {
        if (!isOnline(context)) return emptyList()
        val cleaned = normalizePlaceQuery(rawQuery)
        if (cleaned.isBlank()) return emptyList()
        val coords = getBestAvailableCoords(context) ?: return emptyList()
        val targetLimit = limit.coerceIn(1, 6)
        val merged = mutableListOf<PlaceResult>()
        val seenKeys = HashSet<String>()

        fun addCandidates(items: List<PlaceResult>) {
            for (item in items) {
                if (item.distanceKm != null && item.distanceKm > MAX_NEARBY_RADIUS_KM) continue
                val key = item.name.lowercase(Locale.ROOT).trim()
                if (seenKeys.add(key)) {
                    merged.add(item)
                }
            }
        }

        addCandidates(findPlacesViaGeminiGoogleSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = MAX_NEARBY_RADIUS_KM))
        if (merged.size < targetLimit) {
            addCandidates(findPlacesViaGroqWebSearch(context, cleaned, coords, preferNearby = true, maxRadiusKm = MAX_NEARBY_RADIUS_KM))
        }
        if (merged.size >= targetLimit) {
            val fastTop = merged.sortedBy { it.distanceKm ?: Double.MAX_VALUE }.take(targetLimit)
            lastSuggestedPlaces = fastTop
            lastSuggestedAtMs = System.currentTimeMillis()
            return fastTop
        }

        for (radiusKm in NEARBY_RADII_KM) {
            addCandidates(queryOverpassNearby(cleaned, coords, radiusKm, limit = targetLimit * 2))
            if (merged.size < targetLimit) {
                addCandidates(queryPhotonNearby(cleaned, coords, radiusKm = radiusKm, limit = targetLimit * 2, requirePoi = true))
            }
            if (merged.size < targetLimit) {
                addCandidates(queryNominatimBounded(cleaned, coords, radiusKm, limit = targetLimit * 2).map { it.copy(source = "OSM") })
            }
            if (merged.size < targetLimit) {
                val zoom = when {
                    radiusKm <= 1.5 -> 16
                    radiusKm <= 6.0 -> 14
                    radiusKm <= 16.0 -> 12
                    else -> 11
                }
                val syns = expandVietnamesePoiQueries(cleaned)
                for (syn in syns.take(2)) {
                    addCandidates(findPlacesViaAndroidGoogleGeocoder(context, syn, coords, radiusKm = radiusKm, allowNationwide = false, requirePoi = true))
                    if (merged.size >= targetLimit) break
                }
                if (merged.size < targetLimit) {
                    addCandidates(findPlacesViaGoogleMapsWeb(context, syns.first(), coords, preferNearby = true, zoom = zoom, maxRadiusKm = radiusKm))
                }
            }
            if (merged.size >= targetLimit) break
        }

        val finalTop = merged
            .sortedBy { it.distanceKm ?: Double.MAX_VALUE }
            .take(targetLimit)
        if (finalTop.isNotEmpty()) {
            lastSuggestedPlaces = finalTop
            lastSuggestedAtMs = System.currentTimeMillis()
        }
        return finalTop
    }

    fun getSuggestedPlaceByIndex(oneBasedIndex: Int): PlaceResult? {
        val now = System.currentTimeMillis()
        if (now - lastSuggestedAtMs > 5L * 60L * 1000L) return null
        return lastSuggestedPlaces.getOrNull(oneBasedIndex - 1)
    }

    fun hasFreshSuggestedPlaces(): Boolean {
        return lastSuggestedPlaces.isNotEmpty() &&
            (System.currentTimeMillis() - lastSuggestedAtMs <= 5L * 60L * 1000L)
    }

    private fun parsePlaceCandidates(arr: JSONArray, coords: Pair<Double, Double>?): List<PlaceResult> {
        val seenNames = HashSet<String>()
        val candidates = mutableListOf<PlaceResult>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val lat = obj.optString("lat").toDoubleOrNull() ?: continue
            val lon = obj.optString("lon").toDoubleOrNull() ?: continue
            val displayName = obj.optString("display_name").trim()
            val explicitName = obj.optString("name").trim()
            val parts = displayName.split(",").map { it.trim() }.filter { it.isNotBlank() }
            val name = explicitName.ifBlank { parts.firstOrNull() ?: displayName }
            val key = name.lowercase(Locale.ROOT)
            if (!seenNames.add(key)) continue
            val shortAddr = parts.drop(if (explicitName.isNotBlank() && parts.firstOrNull()?.equals(explicitName, ignoreCase = true) == true) 1 else 0)
                .take(3).joinToString(", ").ifBlank { parts.take(3).joinToString(", ") }
            val dist = coords?.let { haversineKm(it.first, it.second, lat, lon) }
            val extra = obj.optJSONObject("extratags")
            val phone = extra?.optString("phone")?.ifBlank { extra.optString("contact:phone") }.orEmpty().trim()
            val hours = extra?.optString("opening_hours").orEmpty().trim()
            val cuisine = extra?.optString("cuisine").orEmpty().trim()
            candidates.add(PlaceResult(name, shortAddr, lat, lon, dist, phone, hours, cuisine))
        }
        return if (coords != null) {
            candidates.sortedBy { it.distanceKm ?: Double.MAX_VALUE }
        } else {
            candidates
        }
    }

    private fun pickBestPlace(arr: JSONArray, coords: Pair<Double, Double>?): PlaceResult? {
        return parsePlaceCandidates(arr, coords).firstOrNull()
    }

    /**
     * Tra cứu nhanh câu hỏi thực tế cơ bản (Thời tiết theo GPS thực tế hoặc Wikipedia Tiếng Việt).
     * Trả về `null` nếu câu hỏi cần đẩy sang Gemini Pro trả lời sâu hơn.
     */
    fun quickSearchAnswer(context: Context, rawQuestion: String): String? {
        if (!isOnline(context)) return null
        val q = rawQuestion.trim()
        val low = q.lowercase(Locale("vi", "VN"))

        // 1. Thời tiết trực tiếp (hỗ trợ hỏi theo tên tỉnh/huyện cụ thể qua Open-Meteo Geocoding hoặc theo GPS xe)
        if (low.contains("thời tiết") || low.contains("trời có mưa") || low.contains("nhiệt độ ngoài trời") || low.contains("hôm nay có mưa") || low.contains("nhiệt độ ở")) {
            val namedCity = extractWeatherCity(q)
            val resolvedCity = namedCity?.let { geocodeCityOpenMeteo(it) }
            val coords = resolvedCity?.let { it.second to it.third }
                ?: getBestAvailableCoords(context)
                ?: (21.0285 to 105.8542)
            val areaLabel = resolvedCity?.first
            val weather = fetchOpenMeteoWeather(coords.first, coords.second, areaLabel)
            if (!weather.isNullOrBlank()) return weather
        }

        // 2. Chỉ trả null khi người dùng chủ động yêu cầu mở màn hình Gemini
        if (listOf("mở gemini", "mở màn hình gemini", "mở tab gemini").any { low.contains(it) }) {
            return null
        }

        // 3. Tỷ giá ngoại tệ trực tiếp (100% miễn phí, không cần API key - open.er-api.com)
        if (listOf("tỷ giá", "tỉ giá", "đô la", "usd", "euro", "yên nhật", "nhân dân tệ", "won hàn", "bảng anh", "baht", "bạt thái", "thb").any { low.contains(it) }) {
            fetchFreeExchangeRateAnswer(low)?.let { return it }
        }

        // 4. Giá Bitcoin / Ethereum trực tiếp (100% miễn phí - CoinGecko Public API)
        if (listOf("bitcoin", "btc", "ethereum", "eth", "tiền ảo").any { low.contains(it) }) {
            fetchFreeCryptoPriceAnswer(low)?.let { return it }
        }

        // 4B. Nếu người dùng yêu cầu rõ ràng tra Google -> tra thẳng Google Search trước tiên
        val isExplicitGoogle = listOf(
            "tra google", "tìm trên google", "tìm google", "hỏi google", "search google", "tra gú gồ", "tìm gú gồ"
        ).any { low.contains(it) }
        if (isExplicitGoogle) {
            fetchGoogleWebSearchAnswer(q)?.let { return it }
            fetchVietnameseWikiSummary(q)?.let { return it }
            fetchGoogleNewsRssAnswer(q, isGeneralHeadlines = false)?.let { return it }
            return null
        }

        // 5. Tin tức hôm nay / giá vàng / giá xăng / kết quả bóng đá / xổ số / chứng khoán qua Google News RSS Tiếng Việt (0 đồng, không CAPTCHA)
        val isNewsOrLivePrice = listOf(
            "tin tức", "thời sự", "có tin gì", "tin mới", "tin nóng",
            "giá vàng", "giá xăng", "giá dầu", "chứng khoán", "vn-index", "vnindex",
            "bóng đá", "tỷ số", "tỉ số", "xổ số", "kết quả"
        ).any { low.contains(it) }
        if (isNewsOrLivePrice) {
            fetchGoogleNewsRssAnswer(q, isGeneralHeadlines = listOf("tin tức hôm nay", "thời sự hôm nay", "có tin gì mới", "tin nóng hôm nay", "đọc báo", "điểm tin").any { low.contains(it) })
                ?.let { return it }
            fetchGoogleWebSearchAnswer(q)?.let { return it }
            return null
        }

        // TUYỆT ĐỐI không đẩy lệnh thiết bị/hệ thống/xe sang tra cứu web để tránh đọc lạc đề!
        val isDeviceOrSystemQuery = listOf(
            "âm lượng", "tâm lượng", "volume", "độ sáng", "màn hình", "wifi", "wi-fi",
            "bluetooth", "ứng dụng", "phần mềm", "loa", "nhạc", "bài hát", "dẫn đường", "cam 360", "camera 360"
        ).any { low.contains(it) }
        if (isDeviceOrSystemQuery) return null

        // 6. Tra trực tiếp Google Search (trả lời ngắn gọn từ Featured Snippet / đoạn trích top Google)
        fetchGoogleWebSearchAnswer(q)?.let { return it }

        // 7. Dự phòng Wikipedia Tiếng Việt cho kiến thức/địa danh/nhân vật/khái niệm
        fetchVietnameseWikiSummary(q)?.let { return it }

        // 8. Dự phòng DuckDuckGo Instant Answer (0 đồng, không key)
        fetchDuckDuckGoInstantAnswer(q)?.let { return it }

        val looksLikeNewsOrWeb = listOf(
            "tin", "báo", "sự kiện", "thời sự", "bóng đá", "giá ", "tỷ giá", "thời tiết",
            "tra mạng", "tìm trên mạng", "mới nhất", "hôm nay"
        ).any { low.contains(it) }
        return if (looksLikeNewsOrWeb) fetchGoogleNewsRssAnswer(q, isGeneralHeadlines = false) else null
    }

    /**
     * Tra cứu câu hỏi trực tiếp trên Google Search (bản HTML nhẹ gbv=1 không cần JavaScript, không cần API key),
     * trích xuất câu trả lời nhanh (Featured Snippet / Knowledge Box / đoạn trích top) gọn 1-2 câu để đọc TTS tự nhiên.
     * Tự động dự phòng DuckDuckGo HTML Lite tiếng Việt nếu mạng 4G tạm bị Google yêu cầu xác minh.
     */
    fun fetchGoogleWebSearchAnswer(rawQuestion: String): String? {
        val cleaned = rawQuestion
            .replace(
                Regex(
                    """(?i)(vinfast fadil|fadil ơi|fadil|em ơi|hãy|cho (anh|em|mình|tôi|ông chủ) (hỏi|biết|xem)|tra giúp|tìm giúp|tra google|tìm trên google|tìm google|hỏi google|search google|tra gú gồ|tìm gú gồ|trên google|trên mạng|nhé|nha|ạ)"""
                ),
                " "
            )
            .replace(REGEX_WHITESPACE, " ")
            .trim(' ', '?', '.', ',', '!', ':', ';')
        if (cleaned.length < 3) return null

        // Lớp 1: Google Search Basic HTML (gbv=1)
        val googleAns = queryGoogleBasicHtml(cleaned)
        if (!googleAns.isNullOrBlank()) return "Theo Google, $googleAns"

        // Lớp 2: Dự phòng DuckDuckGo HTML Lite (kl=vn-vi) nếu IP 4G bị Google giới hạn tạm thời
        val ddgAns = queryDuckDuckGoHtmlLite(cleaned)
        if (!ddgAns.isNullOrBlank()) return "Theo tra cứu mạng, $ddgAns"

        return null
    }

    private fun queryGoogleBasicHtml(cleanedQuery: String): String? {
        return runCatching {
            val encoded = Uri.encode(cleanedQuery)
            val urlStr = "https://www.google.com/search?q=$encoded&hl=vi&gl=vn&gbv=1&num=5"
            val req = Request.Builder()
                .url(urlStr)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.5")
                .get()
                .build()
            val client = SharedHttpClient.withTimeouts(3_500L, 3_500L)
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string().orEmpty()
            }
            if (html.length < 400 || html.contains("unusual traffic", ignoreCase = true) || html.contains("/sorry/", ignoreCase = true)) {
                return@runCatching null
            }

            val strippedHtml = html
                .replace(Regex("""<script[\s\S]*?</script>""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""<style[\s\S]*?</style>""", RegexOption.IGNORE_CASE), " ")

            fun cleanBlock(rawHtml: String): String {
                val plain = decodeHtmlEntities(
                    rawHtml
                        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), ". ")
                        .replace(Regex("""<[^>]+>"""), " ")
                ).replace(REGEX_WHITESPACE, " ").trim()
                return plain
            }

            val junkCues = listOf(
                "bỏ qua để xem nội dung", "đăng nhập", "công cụ tìm kiếm", "mọi người cũng hỏi",
                "tìm kiếm có liên quan", "cookie", "chính sách quyền riêng tư", "hình ảnh", "video",
                "›", "http://", "https://", "www.", "xem thêm", "kết quả tìm kiếm"
            )

            fun isUsableSnippet(txt: String): Boolean {
                if (txt.length < 18 || txt.length > 520) return false
                val lowTxt = txt.lowercase(Locale("vi", "VN"))
                if (junkCues.any { lowTxt.contains(it) }) return false
                // Tránh dòng chỉ toàn ngày tháng / ký tự đặc biệt
                val letters = txt.count { it.isLetter() }
                return letters >= 12
            }

            // 1. Ưu tiên hộp trả lời trực tiếp của Google (BNeawe iBp4i AP7Wnd)
            val directRx = Regex("""class="BNeawe iBp4i AP7Wnd"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
            val directAnswer = directRx.find(strippedHtml)?.groupValues?.getOrNull(1)?.let { cleanBlock(it) }

            // 2. Đoạn trích Featured Snippet / mô tả top (BNeawe s3v9rd AP7Wnd)
            val snippetRx = Regex("""class="BNeawe s3v9rd AP7Wnd"[^>]*>([\s\S]*?)</div>""", RegexOption.IGNORE_CASE)
            val snippets = snippetRx.findAll(strippedHtml)
                .map { cleanBlock(it.groupValues[1]) }
                .filter { isUsableSnippet(it) }
                .distinct()
                .take(3)
                .toList()

            val chosen = when {
                !directAnswer.isNullOrBlank() && directAnswer.length in 2..140 -> {
                    val support = snippets.firstOrNull { !it.equals(directAnswer, ignoreCase = true) }
                    if (support != null && directAnswer.length < 60) {
                        "$directAnswer. $support"
                    } else {
                        directAnswer
                    }
                }
                snippets.isNotEmpty() -> snippets.first()
                else -> null
            } ?: return@runCatching null

            trimForVoice(chosen)
        }.getOrNull()
    }

    private fun queryDuckDuckGoHtmlLite(cleanedQuery: String): String? {
        return runCatching {
            val encoded = Uri.encode(cleanedQuery)
            val urlStr = "https://html.duckduckgo.com/html/?q=$encoded&kl=vn-vi"
            val req = Request.Builder()
                .url(urlStr)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept-Language", "vi-VN,vi;q=0.9")
                .get()
                .build()
            val client = SharedHttpClient.withTimeouts(3_200L, 3_200L)
            val html = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                resp.body?.string().orEmpty()
            }
            if (html.length < 300) return@runCatching null
            val snippetRx = Regex("""class="result__snippet"[^>]*>([\s\S]*?)</(?:a|div|span)>""", RegexOption.IGNORE_CASE)
            val best = snippetRx.findAll(html)
                .map {
                    decodeHtmlEntities(it.groupValues[1].replace(Regex("""<[^>]+>"""), " "))
                        .replace(REGEX_WHITESPACE, " ")
                        .trim()
                }
                .firstOrNull { it.length >= 25 && it.count { ch -> ch.isLetter() } >= 15 }
                ?: return@runCatching null
            trimForVoice(best)
        }.getOrNull()
    }

    private fun trimForVoice(text: String): String {
        val cleaned = text
            .replace(Regex("""\s*\.\.\.\s*"""), ". ")
            .replace(Regex("""\s*…\s*"""), ". ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        val sentences = cleaned.split(REGEX_SENTENCE_SPLIT).map { it.trim() }.filter { it.length >= 6 }
        val joined = if (sentences.isNotEmpty()) sentences.take(2).joinToString(" ") else cleaned
        return if (joined.length <= 320) joined else joined.take(316).substringBeforeLast(' ') + "."
    }

    private fun fetchFreeExchangeRateAnswer(lowQuery: String): String? {
        val body = httpGetText("https://open.er-api.com/v6/latest/USD", timeoutMs = 3_200) ?: return null
        return runCatching {
            val rates = JSONObject(body).optJSONObject("rates") ?: return null
            val vndPerUsd = rates.optDouble("VND", Double.NaN)
            if (vndPerUsd.isNaN() || vndPerUsd <= 0.0) return null

            fun fmtVnd(v: Double): String = String.format(Locale("vi", "VN"), "%,.0f", v).replace(',', '.')

            when {
                lowQuery.contains("euro") || lowQuery.contains("eur") -> {
                    val eur = rates.optDouble("EUR", Double.NaN)
                    if (eur.isNaN() || eur <= 0.0) return null
                    "Tỷ giá hiện tại 1 Euro khoảng ${fmtVnd(vndPerUsd / eur)} đồng Việt Nam, còn 1 đô la Mỹ khoảng ${fmtVnd(vndPerUsd)} đồng ạ."
                }
                lowQuery.contains("yên") || lowQuery.contains("jpy") -> {
                    val jpy = rates.optDouble("JPY", Double.NaN)
                    if (jpy.isNaN() || jpy <= 0.0) return null
                    "Tỷ giá hiện tại 1 Yên Nhật khoảng ${fmtVnd(vndPerUsd / jpy)} đồng, tức 100 Yên khoảng ${fmtVnd(vndPerUsd / jpy * 100)} đồng Việt Nam ạ."
                }
                lowQuery.contains("tệ") || lowQuery.contains("cny") -> {
                    val cny = rates.optDouble("CNY", Double.NaN)
                    if (cny.isNaN() || cny <= 0.0) return null
                    "Tỷ giá hiện tại 1 Nhân dân tệ khoảng ${fmtVnd(vndPerUsd / cny)} đồng Việt Nam ạ."
                }
                lowQuery.contains("won") || lowQuery.contains("krw") -> {
                    val krw = rates.optDouble("KRW", Double.NaN)
                    if (krw.isNaN() || krw <= 0.0) return null
                    "Tỷ giá hiện tại 1.000 Won Hàn Quốc khoảng ${fmtVnd(vndPerUsd / krw * 1000)} đồng Việt Nam ạ."
                }
                lowQuery.contains("bảng anh") || lowQuery.contains("gbp") -> {
                    val gbp = rates.optDouble("GBP", Double.NaN)
                    if (gbp.isNaN() || gbp <= 0.0) return null
                    "Tỷ giá hiện tại 1 Bảng Anh khoảng ${fmtVnd(vndPerUsd / gbp)} đồng Việt Nam ạ."
                }
                lowQuery.contains("baht") || lowQuery.contains("bạt") || lowQuery.contains("thb") -> {
                    val thb = rates.optDouble("THB", Double.NaN)
                    if (thb.isNaN() || thb <= 0.0) return null
                    "Tỷ giá hiện tại 1 Baht Thái khoảng ${fmtVnd(vndPerUsd / thb)} đồng Việt Nam ạ."
                }
                else -> {
                    val eur = rates.optDouble("EUR", Double.NaN)
                    val eurPart = if (!eur.isNaN() && eur > 0.0) ", 1 Euro khoảng ${fmtVnd(vndPerUsd / eur)} đồng" else ""
                    "Tỷ giá tham khảo hôm nay: 1 đô la Mỹ khoảng ${fmtVnd(vndPerUsd)} đồng$eurPart ạ."
                }
            }
        }.getOrNull()
    }

    private fun fetchFreeCryptoPriceAnswer(lowQuery: String): String? {
        val url = "https://api.coingecko.com/api/v3/simple/price?ids=bitcoin,ethereum&vs_currencies=usd,vnd"
        val body = httpGetText(url, timeoutMs = 3_200) ?: return null
        return runCatching {
            val root = JSONObject(body)
            val isEth = lowQuery.contains("ethereum") || lowQuery.contains("eth")
            val coinKey = if (isEth) "ethereum" else "bitcoin"
            val coinLabel = if (isEth) "Ethereum" else "Bitcoin"
            val obj = root.optJSONObject(coinKey) ?: return null
            val usd = obj.optDouble("usd", Double.NaN)
            val vnd = obj.optDouble("vnd", Double.NaN)
            if (usd.isNaN()) return null
            val usdStr = String.format(Locale.US, "%,.0f", usd).replace(',', '.')
            val vndPart = if (!vnd.isNaN() && vnd > 0.0) {
                val trieu = vnd / 1_000_000.0
                if (trieu >= 1000.0) {
                    " (tương đương khoảng ${String.format(Locale.US, "%.2f", trieu / 1000.0).replace(".", " phẩy ")} tỷ đồng)"
                } else {
                    " (tương đương khoảng ${String.format(Locale.US, "%.1f", trieu).replace(".", " phẩy ")} triệu đồng)"
                }
            } else ""
            "Giá $coinLabel hiện tại khoảng $usdStr đô la Mỹ$vndPart ạ."
        }.getOrNull()
    }

    private fun fetchDuckDuckGoInstantAnswer(rawQuery: String): String? {
        val cleanQ = rawQuery.trim().take(120)
        if (cleanQ.length < 3) return null
        val url = "https://api.duckduckgo.com/?q=${Uri.encode(cleanQ)}&format=json&no_html=1&skip_disambig=1"
        val body = httpGetText(url, timeoutMs = 2_800) ?: return null
        return runCatching {
            val obj = JSONObject(body)
            val abs = obj.optString("AbstractText", "").trim()
            if (abs.length >= 20) return@runCatching abs.take(320)
            val ans = obj.optString("Answer", "").trim()
            if (ans.length >= 4) return@runCatching ans.take(320)
            val def = obj.optString("Definition", "").trim()
            if (def.length >= 20) return@runCatching def.take(320)
            null
        }.getOrNull()
    }

    private fun fetchGoogleNewsRssAnswer(rawQuery: String, isGeneralHeadlines: Boolean): String? {
        val cleanQ = rawQuery.lowercase(Locale("vi", "VN"))
            .replace(REGEX_NEWS_PREFIX, "")
            .replace(REGEX_NEWS_FILLER, "")
            .replace(REGEX_PUNCT_SIMPLE, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        val url = if (isGeneralHeadlines || cleanQ.length < 3) {
            "https://news.google.com/rss?hl=vi&gl=VN&ceid=VN:vi"
        } else {
            "https://news.google.com/rss/search?q=${Uri.encode(cleanQ)}&hl=vi&gl=VN&ceid=VN:vi"
        }
        val xml = httpGetText(url, timeoutMs = 3_500) ?: return null
        val titles = REGEX_RSS_ITEM_TITLE.findAll(xml)
            .map { m ->
                val rawTitle = decodeHtmlEntities(m.groupValues[1]).trim()
                // Bỏ đuôi " - Tên báo" để đọc giọng nói tự nhiên hơn
                val dashIdx = rawTitle.lastIndexOf(" - ")
                if (dashIdx > 12) rawTitle.substring(0, dashIdx).trim() else rawTitle
            }
            .filter { it.length >= 12 }
            .distinct()
            .take(3)
            .toList()
        if (titles.isEmpty()) return null
        val intro = if (isGeneralHeadlines) {
            "Điểm nhanh tin mới hôm nay ạ: "
        } else {
            "Tin mới nhất liên quan đến $cleanQ: "
        }
        val joined = titles.mapIndexed { idx, t -> "${idx + 1}. $t" }.joinToString(". ")
        return "$intro$joined."
    }

    private fun extractWeatherCity(raw: String): String? {
        val m = REGEX_WEATHER_CITY.find(raw)
        val city = m?.groupValues?.get(1)?.trim()
        return city?.takeIf { it.length >= 2 && !it.equals("ngoài trời", ignoreCase = true) && !it.equals("đây", ignoreCase = true) }
    }

    private fun geocodeCityOpenMeteo(cityName: String): Triple<String, Double, Double>? {
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=${Uri.encode(cityName)}&count=3&language=vi&format=json"
        val body = httpGetText(url, timeoutMs = 2_800) ?: return null
        return runCatching {
            val arr = JSONObject(body).optJSONArray("results") ?: return null
            var best: JSONObject? = null
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("country_code").equals("VN", ignoreCase = true)) {
                    best = item
                    break
                }
                if (best == null) best = item
            }
            val hit = best ?: return null
            val name = hit.optString("name", cityName).trim()
            val lat = hit.optDouble("latitude", Double.NaN)
            val lon = hit.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) null else Triple(name, lat, lon)
        }.getOrNull()
    }

    private fun fetchOpenMeteoWeather(lat: Double, lon: Double, areaLabel: String? = null): String? {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=Asia%2FBangkok&forecast_days=1"
        val jsonStr = httpGetText(url, timeoutMs = 3_500) ?: return null
        return runCatching {
            val root = JSONObject(jsonStr)
            val cur = root.getJSONObject("current")
            val temp = cur.optDouble("temperature_2m", Double.NaN)
            val hum = cur.optInt("relative_humidity_2m", -1)
            val wCode = cur.optInt("weather_code", -1)
            val wind = cur.optDouble("wind_speed_10m", Double.NaN)
            val daily = root.optJSONObject("daily")
            val rainProb = daily?.optJSONArray("precipitation_probability_max")?.optInt(0, -1) ?: -1
            val tMax = daily?.optJSONArray("temperature_2m_max")?.optDouble(0, Double.NaN) ?: Double.NaN
            val tMin = daily?.optJSONArray("temperature_2m_min")?.optDouble(0, Double.NaN) ?: Double.NaN

            val desc = weatherCodeToVi(wCode)
            val whereText = if (!areaLabel.isNullOrBlank()) "tại $areaLabel" else "ngay khu vực xe đang đi"
            val sb = StringBuilder("Thời tiết $whereText hiện là $desc")
            if (!temp.isNaN()) sb.append(", nhiệt độ ${temp.toInt()} độ C")
            if (hum >= 0) sb.append(", độ ẩm $hum phần trăm")
            if (!wind.isNaN()) sb.append(", gió ${wind.toInt()} ki-lô-mét trên giờ")
            sb.append(".")
            if (!tMin.isNaN() && !tMax.isNaN()) {
                sb.append(" Hôm nay dao động từ ${tMin.toInt()} đến ${tMax.toInt()} độ C")
                if (rainProb >= 0) sb.append(", khả năng mưa $rainProb phần trăm")
                sb.append(".")
            }
            sb.toString()
        }.getOrNull()
    }

    private fun fetchVietnameseWikiSummary(rawQuery: String): String? {
        val topic = rawQuery.lowercase(Locale("vi", "VN"))
            .replace(REGEX_WIKI_PREFIX, "")
            .replace(REGEX_WIKI_FILLER, "")
            .replace(REGEX_PUNCT_SIMPLE, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        if (topic.length < 2) return null

        val searchUrl = "https://vi.wikipedia.org/w/api.php?action=opensearch&search=${Uri.encode(topic)}&limit=3&namespace=0&format=json"
        val searchBody = httpGetText(searchUrl, timeoutMs = 3_000) ?: return null
        val title = runCatching {
            val arr = JSONArray(searchBody)
            val titles = arr.optJSONArray(1) ?: return null
            var picked = ""
            for (i in 0 until titles.length()) {
                val cand = titles.optString(i).trim()
                if (cand.isNotBlank() && !cand.contains("định hướng", ignoreCase = true)) {
                    picked = cand
                    break
                }
            }
            picked
        }.getOrNull().orEmpty()
        if (title.isBlank()) return null

        val sumUrl = "https://vi.wikipedia.org/api/rest_v1/page/summary/${Uri.encode(title.replace(' ', '_'))}"
        val sumBody = httpGetText(sumUrl, timeoutMs = 3_000) ?: return null
        return runCatching {
            val obj = JSONObject(sumBody)
            val extract = obj.optString("extract").trim()
            if (extract.length < 20) return null
            // Rút gọn 2 câu đầu để đọc bằng giọng nói trên xe dễ nghe, không dài dòng
            val sentences = extract.split(REGEX_SENTENCE_SPLIT).filter { it.isNotBlank() }
            sentences.take(2).joinToString(" ").take(320)
        }.getOrNull()
    }

    private fun normalizePlaceQuery(raw: String): String {
        var q = raw.trim()
        for ((rx, rep) in PLACE_QUERY_REPLACEMENTS) {
            q = q.replace(rx, rep)
        }
        return q.replace(REGEX_WHITESPACE, " ").trim()
    }

    private fun weatherCodeToVi(code: Int): String = when (code) {
        0 -> "trời quang đãng"
        1, 2 -> "ít mây"
        3 -> "nhiều mây"
        45, 48 -> "có sương mù"
        51, 53, 55 -> "mưa phùn nhẹ"
        61, 63, 65 -> "có mưa"
        80, 81, 82 -> "mưa rào"
        95, 96, 99 -> "có dông"
        else -> "khá ổn định"
    }

    fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun decodeHtmlEntities(input: String): String {
        val named = input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&ndash;", "-")
            .replace("&mdash;", "-")
            .replace("&lsquo;", "'")
            .replace("&rsquo;", "'")
            .replace("&ldquo;", "\"")
            .replace("&rdquo;", "\"")
        return REGEX_HTML_ENTITY_NUM.replace(named) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 32..65535) code.toChar().toString() else " "
        }.replace(REGEX_WHITESPACE, " ")
    }

    private fun httpGetText(urlStr: String, timeoutMs: Int): String? {
        return try {
            val request = Request.Builder()
                .url(urlStr)
                .header("User-Agent", "Fadil-HUD-DNT/3.55 (Android Car HUD)")
                .header("Accept-Language", "vi-VN,vi;q=0.9")
                .get()
                .build()
            val client = SharedHttpClient.withTimeouts(timeoutMs.toLong(), timeoutMs.toLong())
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }
}
