package com.fadil.obdhud.data

import android.content.Context
import org.json.JSONObject
import java.util.Locale

data class CarProfile(
    val id: String,
    val name: String,
    val brand: String,
    val aliases: List<String>,
    val fuelType: String,
    val fuelCapSide: String,
    val tankLiters: String,
    val tirePressureBar: String,
    val engineOilSpec: String,
    val oilIntervalKm: Int,
    val transmissionType: String,
    val transmissionNote: String,
    val batterySpec: String,
    val coolantNote: String,
    val commonIssues: String,
    val beginnerTips: String
)

data class DetailedCarGuide(
    val id: String,
    val title: String,
    val keywords: List<String>,
    val steps: String
)

object CarKnowledgeRepository {
    private val REGEX_NON_HEX = Regex("[^0-9A-Fa-f]")

    @Volatile
    private var loaded = false
    private var wmiMap: Map<String, String> = emptyMap()
    private var carProfiles: List<CarProfile> = emptyList()
    private var guides: List<DetailedCarGuide> = emptyList()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching {
                val raw = context.applicationContext.assets.open("car_knowledge_vi.json")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val root = JSONObject(raw)

                val wObj = root.optJSONObject("wmiMap")
                val wMap = mutableMapOf<String, String>()
                if (wObj != null) {
                    val keys = wObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        wMap[k.uppercase(Locale.US)] = wObj.optString(k)
                    }
                }
                wmiMap = wMap

                val cArr = root.optJSONArray("cars")
                val cList = mutableListOf<CarProfile>()
                if (cArr != null) {
                    for (i in 0 until cArr.length()) {
                        val o = cArr.getJSONObject(i)
                        val aArr = o.optJSONArray("aliases")
                        val aliases = mutableListOf<String>()
                        if (aArr != null) {
                            for (j in 0 until aArr.length()) aliases.add(aArr.optString(j).lowercase(Locale("vi", "VN")))
                        }
                        cList.add(
                            CarProfile(
                                id = o.optString("id"),
                                name = o.optString("name"),
                                brand = o.optString("brand"),
                                aliases = aliases,
                                fuelType = o.optString("fuelType"),
                                fuelCapSide = o.optString("fuelCapSide"),
                                tankLiters = o.optString("tankLiters"),
                                tirePressureBar = o.optString("tirePressureBar"),
                                engineOilSpec = o.optString("engineOilSpec"),
                                oilIntervalKm = o.optInt("oilIntervalKm", 5000),
                                transmissionType = o.optString("transmissionType"),
                                transmissionNote = o.optString("transmissionNote"),
                                batterySpec = o.optString("batterySpec"),
                                coolantNote = o.optString("coolantNote"),
                                commonIssues = o.optString("commonIssues"),
                                beginnerTips = o.optString("beginnerTips")
                            )
                        )
                    }
                }
                carProfiles = cList

                val gArr = root.optJSONArray("detailedGuides")
                val gList = mutableListOf<DetailedCarGuide>()
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val o = gArr.getJSONObject(i)
                        val kArr = o.optJSONArray("keywords")
                        val kws = mutableListOf<String>()
                        if (kArr != null) {
                            for (j in 0 until kArr.length()) kws.add(kArr.optString(j).lowercase(Locale("vi", "VN")))
                        }
                        gList.add(
                            DetailedCarGuide(
                                id = o.optString("id"),
                                title = o.optString("title"),
                                keywords = kws,
                                steps = o.optString("steps")
                            )
                        )
                    }
                }
                guides = gList
                loaded = true
            }
        }
    }

    fun getAllCars(context: Context): List<CarProfile> {
        ensureLoaded(context)
        return carProfiles
    }

    fun getAllGuides(context: Context): List<DetailedCarGuide> {
        ensureLoaded(context)
        return guides
    }

    fun getCarById(context: Context, id: String): CarProfile? {
        ensureLoaded(context)
        return carProfiles.firstOrNull { it.id == id }
    }

    fun getActiveCar(context: Context): CarProfile {
        ensureLoaded(context)
        val prefs = PrefsManager(context)
        val selected = prefs.selectedCarId
        if (selected.isNotBlank()) {
            carProfiles.firstOrNull { it.id == selected }?.let { return it }
        }
        return carProfiles.firstOrNull { it.id == "vinfast_fadil" }
            ?: carProfiles.firstOrNull()
            ?: CarProfile(
                id = "universal_car",
                name = "Ô tô phổ thông",
                brand = "Đa hãng",
                aliases = emptyList(),
                fuelType = "Xem tem nắp bình xăng",
                fuelCapSide = "Nhìn mũi tên cạnh hình cây xăng trên đồng hồ",
                tankLiters = "32–80L",
                tirePressureBar = "2,2–2,5 kg/cm²",
                engineOilSpec = "5W-30",
                oilIntervalKm = 5000,
                transmissionType = "AT / CVT",
                transmissionNote = "Đổ đèo về số thấp.",
                batterySpec = "12V",
                coolantNote = "Chỉ châm khi máy nguội.",
                commonIssues = "Yếu bình, non lốp.",
                beginnerTips = "Kiểm tra lốp mỗi 2 tuần."
            )
    }

    fun findCarInQuery(context: Context, queryLower: String): CarProfile? {
        ensureLoaded(context)
        return carProfiles
            .filter { it.id != "universal_car" }
            .firstOrNull { profile ->
                profile.aliases.any { alias -> alias.isNotBlank() && queryLower.contains(alias) }
            }
    }

    fun decodeVinSummary(context: Context, vinRaw: String): String {
        ensureLoaded(context)
        val vin = vinRaw.trim().uppercase(Locale.US)
        if (vin.length < 10) return "Mã VIN chưa đầy đủ ($vin)"
        val wmi = vin.substring(0, 3)
        val brand = wmiMap[wmi] ?: wmiMap[vin.substring(0, 2)] ?: "Không rõ hãng (WMI $wmi)"
        val yearCode = vin[9]
        val year = when (yearCode) {
            'J' -> "2018"; 'K' -> "2019"; 'L' -> "2020"; 'M' -> "2021"; 'N' -> "2022"
            'P' -> "2023"; 'R' -> "2024"; 'S' -> "2025"; 'T' -> "2026"; 'V' -> "2027"
            'H' -> "2017"; 'G' -> "2016"; 'F' -> "2015"; 'E' -> "2014"; 'D' -> "2013"
            else -> "mã $yearCode"
        }
        return "$brand • Đời ~$year • VIN: $vin"
    }

    fun parseVinFromObdHex(rawResponse: String): String? {
        val cleaned = rawResponse.replace("\r", " ").replace("\n", " ")
            .replace("SEARCHING...", "", ignoreCase = true)
            .replace(">", "")
            .trim()
        if (cleaned.isBlank() || cleaned.contains("NO DATA", ignoreCase = true) || cleaned.contains("ERROR", ignoreCase = true)) {
            return null
        }
        val hexOnly = cleaned.replace(REGEX_NON_HEX, "")
        val idx = hexOnly.uppercase(Locale.US).indexOf("4902")
        if (idx < 0 || idx + 6 >= hexOnly.length) return null
        val payload = hexOnly.substring(idx + 6)
        val chars = StringBuilder()
        var i = 0
        while (i + 1 < payload.length && chars.length < 17) {
            val b = payload.substring(i, i + 2).toIntOrNull(16) ?: break
            if (b in 48..57 || b in 65..90) {
                chars.append(b.toChar())
            }
            i += 2
        }
        val vin = chars.toString()
        return if (vin.length >= 11) vin else null
    }

    fun compareCarsText(a: CarProfile, b: CarProfile): String = buildString {
        appendLine("⚖️ SO SÁNH NHANH:")
        appendLine("• Xe của bạn: ${a.name}")
        appendLine("• Đối chiếu với: ${b.name}")
        appendLine()
        appendLine("⛽ Nhiên liệu:")
        appendLine("  - ${a.brand}: ${a.fuelType}")
        appendLine("  - ${b.brand}: ${b.fuelType}")
        appendLine("🚪 Nắp bình xăng & Dung tích:")
        appendLine("  - ${a.brand}: ${a.fuelCapSide} (${a.tankLiters})")
        appendLine("  - ${b.brand}: ${b.fuelCapSide} (${b.tankLiters})")
        appendLine("🛞 Áp suất lốp:")
        appendLine("  - ${a.brand}: ${a.tirePressureBar}")
        appendLine("  - ${b.brand}: ${b.tirePressureBar}")
        appendLine("🛢️ Dầu máy:")
        appendLine("  - ${a.brand}: ${a.engineOilSpec} / ${a.oilIntervalKm} km")
        appendLine("  - ${b.brand}: ${b.engineOilSpec} / ${b.oilIntervalKm} km")
        appendLine("⚙️ Hộp số:")
        appendLine("  - ${a.brand}: ${a.transmissionType}")
        appendLine("  - ${b.brand}: ${b.transmissionType}")
        appendLine("🔋 Ắc quy:")
        appendLine("  - ${a.brand}: ${a.batterySpec}")
        appendLine("  - ${b.brand}: ${b.batterySpec}")
        appendLine("💧 Nước làm mát:")
        appendLine("  - ${a.brand}: ${a.coolantNote}")
        appendLine("  - ${b.brand}: ${b.coolantNote}")
    }

    fun answerOfflineQuestion(context: Context, queryLower: String): String? {
        ensureLoaded(context)

        // 1. Check step-by-step detailed guides first
        guides.firstOrNull { g -> g.keywords.any { kw -> queryLower.contains(kw) } }?.let { guide ->
            return "${guide.title}: ${guide.steps}"
        }

        // 2. Check specific car profile mentioned in query (or active car if user asks spec question)
        val mentionedCar = findCarInQuery(context, queryLower)
        val asksSpec = listOf(
            "dầu máy", "nhớt máy", "thay nhớt", "thay dầu", "bao nhiêu lít", "bình xăng", "nắp xăng",
            "bơm lốp", "áp suất lốp", "mấy cân", "ắc quy", "hộp số", "bệnh hay gặp", "lỗi hay gặp",
            "thông số", "nước làm mát", "đời xe", "xăng gì", "dầu gì"
        ).any { queryLower.contains(it) }

        if (mentionedCar == null && !asksSpec) return null
        val car = mentionedCar ?: getActiveCar(context)

        return when {
            listOf("nắp xăng", "bình xăng bên", "đổ xăng bên").any { queryLower.contains(it) } ->
                "${car.name}: Nắp bình xăng ở ${car.fuelCapSide}. Dung tích bình ${car.tankLiters}, dùng ${car.fuelType}."
            listOf("bơm lốp", "áp suất lốp", "mấy cân").any { queryLower.contains(it) } ->
                "${car.name}: Bơm lốp chuẩn ${car.tirePressureBar}."
            listOf("dầu máy", "nhớt máy", "thay nhớt", "thay dầu").any { queryLower.contains(it) } ->
                "${car.name}: Dùng ${car.engineOilSpec}, thay định kỳ mỗi ${car.oilIntervalKm} km."
            listOf("ắc quy", "bình điện").any { queryLower.contains(it) } ->
                "${car.name}: Dùng bình ắc quy ${car.batterySpec}."
            listOf("hộp số").any { queryLower.contains(it) } ->
                "${car.name} dùng hộp số ${car.transmissionType}. ${car.transmissionNote}"
            listOf("nước làm mát").any { queryLower.contains(it) } ->
                "${car.name}: ${car.coolantNote}"
            listOf("bệnh hay gặp", "lỗi hay gặp", "lưu ý").any { queryLower.contains(it) } ->
                "${car.name} — bệnh thường gặp: ${car.commonIssues} Mẹo cho người mới: ${car.beginnerTips}"
            listOf("xăng gì", "dầu gì", "nhiên liệu").any { queryLower.contains(it) } ->
                "${car.name}: Dùng ${car.fuelType}, bình ${car.tankLiters}, nắp xăng ${car.fuelCapSide}."
            mentionedCar != null ->
                "${car.name}: ${car.fuelType} (nắp ${car.fuelCapSide}, bình ${car.tankLiters}); lốp ${car.tirePressureBar}; dầu ${car.engineOilSpec} mỗi ${car.oilIntervalKm} km; hộp số ${car.transmissionType}. ${car.beginnerTips}"
            else -> null
        }
    }
}
