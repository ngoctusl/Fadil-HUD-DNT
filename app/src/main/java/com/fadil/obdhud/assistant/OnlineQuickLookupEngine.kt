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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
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
        val distanceKm: Double?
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

    private const val WEATHER_CACHE_TTL_MS = 25L * 60L * 1000L

    /**
     * Tải ngầm thời tiết thực tế theo GPS xe (chạy song song trong lúc chờ lời chào, không bao giờ làm trễ tiếng).
     */
    fun prefetchWeatherContextAsync(context: Context, scope: CoroutineScope) {
        val cur = cachedWeather
        if (cur != null && System.currentTimeMillis() - cur.fetchedAtMs < WEATHER_CACHE_TTL_MS) return
        if (!isOnline(context)) return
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
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            var bestLoc: Location? = null
            for (p in providers) {
                val loc = runCatching { lm?.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (bestLoc == null || loc.time > bestLoc.time) {
                    bestLoc = loc
                }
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
     * Tìm địa chỉ / quán ăn / cây xăng / địa điểm gần vị trí xe nhất qua Nominatim (miễn phí, không cần API key).
     */
    fun findNearestPlace(context: Context, rawQuery: String, preferNearby: Boolean): PlaceResult? {
        if (!isOnline(context)) return null
        val cleaned = normalizePlaceQuery(rawQuery)
        if (cleaned.isBlank()) return null

        val coords = getBestAvailableCoords(context)
        val encodedQ = Uri.encode(cleaned)
        val urlStr = if (coords != null && preferNearby) {
            val (lat, lon) = coords
            val delta = 0.12 // ~13 km bán kính quanh xe
            val left = lon - delta
            val right = lon + delta
            val top = lat + delta
            val bottom = lat - delta
            "https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=5&addressdetails=1&countrycodes=vn&accept-language=vi&viewbox=$left,$top,$right,$bottom&bounded=1"
        } else {
            "https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=5&addressdetails=1&countrycodes=vn&accept-language=vi"
        }

        val body = httpGetText(urlStr, timeoutMs = 3_500)
            ?: if (coords != null && preferNearby) {
                // Nếu bán kính 13km không thấy -> mở rộng toàn quốc không bounded
                httpGetText("https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=5&addressdetails=1&countrycodes=vn&accept-language=vi", timeoutMs = 3_500)
            } else null

        if (body.isNullOrBlank()) return null
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        if (arr.length() == 0 && coords != null && preferNearby) {
            val wideBody = httpGetText(
                "https://nominatim.openstreetmap.org/search?q=$encodedQ&format=json&limit=5&addressdetails=1&countrycodes=vn&accept-language=vi",
                timeoutMs = 3_500
            ) ?: return null
            return pickBestPlace(JSONArray(wideBody), coords)
        }
        return pickBestPlace(arr, coords)
    }

    private fun pickBestPlace(arr: JSONArray, coords: Pair<Double, Double>?): PlaceResult? {
        val candidates = mutableListOf<PlaceResult>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val lat = obj.optString("lat").toDoubleOrNull() ?: continue
            val lon = obj.optString("lon").toDoubleOrNull() ?: continue
            val displayName = obj.optString("display_name").trim()
            val explicitName = obj.optString("name").trim()
            val parts = displayName.split(",").map { it.trim() }.filter { it.isNotBlank() }
            val name = explicitName.ifBlank { parts.firstOrNull() ?: displayName }
            val shortAddr = parts.take(3).joinToString(", ")
            val dist = coords?.let { haversineKm(it.first, it.second, lat, lon) }
            candidates.add(PlaceResult(name, shortAddr, lat, lon, dist))
        }
        if (candidates.isEmpty()) return null
        return if (coords != null) {
            candidates.minByOrNull { it.distanceKm ?: Double.MAX_VALUE }
        } else {
            candidates.first()
        }
    }

    /**
     * Tra cứu nhanh câu hỏi thực tế cơ bản (Thời tiết theo GPS thực tế hoặc Wikipedia Tiếng Việt).
     * Trả về `null` nếu câu hỏi cần đẩy sang Gemini Pro trả lời sâu hơn.
     */
    fun quickSearchAnswer(context: Context, rawQuestion: String): String? {
        if (!isOnline(context)) return null
        val q = rawQuestion.trim()
        val low = q.lowercase(Locale.ROOT)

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

        // 2. Không dùng Wikipedia cho các câu cần giá live/tin nóng/Gemini rõ ràng
        val needsLiveGemini = listOf(
            "gemini", "giá vàng", "giá xăng", "tỷ giá", "tỉ giá", "chứng khoán", "bitcoin",
            "xổ số", "kết quả bóng đá", "tin tức hôm nay", "thời sự", "viết ", "soạn ", "dịch "
        ).any { low.contains(it) }
        if (needsLiveGemini) return null

        // 3. Tra nhanh Wikipedia Tiếng Việt cho kiến thức/địa danh/nhân vật/khái niệm
        return fetchVietnameseWikiSummary(q)
    }

    private fun extractWeatherCity(raw: String): String? {
        val m = Regex("""(?i)(?:thời tiết|nhiệt độ|trời)\s+(?:ở|tại|khu vực)\s+([\p{L}\s]{2,32}?)(?:\s+(?:hôm nay|ngày mai|bây giờ|hiện tại|có mưa|thế nào|sao|không|nhé|nha|ạ)|[?!.]|$)""").find(raw)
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
        val topic = rawQuery.lowercase(Locale.ROOT)
            .replace(Regex("""^(hãy\s+|cho\s+(anh|em|mình)\s+hỏi\s+|hỏi\s+|tra\s+mạng\s+|tìm\s+hiểu\s+về\s+)"""), "")
            .replace(Regex("""\b(là gì|là ai|ở đâu|như thế nào|có nghĩa là gì|bao nhiêu|nhé|nha|ạ)\b"""), "")
            .replace(Regex("""[?!.,]+"""), " ")
            .replace(Regex("""\s+"""), " ")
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
            val sentences = extract.split(Regex("""(?<=[.!?])\s+""")).filter { it.isNotBlank() }
            sentences.take(2).joinToString(" ").take(320)
        }.getOrNull()
    }

    private fun normalizePlaceQuery(raw: String): String {
        var q = raw.trim()
        val replacements = listOf(
            Regex("""(?i)\b(gần đây|gần nhất|quanh đây|xung quanh|cho anh|cho em|cho mình|giúp anh|giúp mình|với|nhé|nha|ạ)\b""") to " ",
            Regex("""(?i)\bcây xăng\b""") to "trạm xăng",
            Regex("""(?i)\bquán ăn\b""") to "nhà hàng quán ăn",
            Regex("""(?i)\bsửa xe\b""") to "gara ô tô"
        )
        for ((rx, rep) in replacements) {
            q = q.replace(rx, rep)
        }
        return q.replace(Regex("""\s+"""), " ").trim()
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

    private fun httpGetText(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Fadil-HUD-DNT/3.12 (Android Car HUD)")
                setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
