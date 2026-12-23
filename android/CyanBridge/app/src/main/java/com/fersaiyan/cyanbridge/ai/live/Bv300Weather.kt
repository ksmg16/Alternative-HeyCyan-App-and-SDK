package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Free noncommercial Open-Meteo public weather data. No key, GPS, precise address or payment.
 * Only a city spoken by the user is geocoded. Provider errors are never presented as weather.
 */
internal object Bv300Weather {
    private const val PREFIX = "weather:"
    fun isWeatherTask(task: String): Boolean = task.startsWith(PREFIX, ignoreCase = true)
    fun cityFromTask(task: String): String? {
        if (!isWeatherTask(task)) return null
        val city = task.substring(PREFIX.length).trim()
        return city.takeIf { it.length in 2..40 && it.matches(Regex("[\\p{L}0-9 .,'-]+")) }
    }

    private fun error(message: String) = JSONObject().put("result", "unavailable").put("message", message)

    @Suppress("DEPRECATION")
    private fun domestic(context: android.content.Context, region: String): JSONObject? {
        val policy = Bv300ConversationPolicy
        val key = policy.normalizedRegion(region)
        if (key in setOf("중구","동구","남구","서구","북구","강서구","고성군","광주"))
            return error("동명 지역입니다. 시도 또는 시군구를 함께 말씀해 주세요.").put("clarify", true)
        if (!android.location.Geocoder.isPresent()) return null
        val matches = android.location.Geocoder(context, java.util.Locale.KOREA)
            .getFromLocationName("대한민국 " + region, 8).orEmpty().mapNotNull { address ->
                if (address.countryCode != "KR" || !address.hasLatitude() || !address.hasLongitude()) return@mapNotNull null
                val label = address.getAddressLine(0)?.removePrefix("대한민국 ") ?: return@mapNotNull null
                val normalized = policy.normalizedRegion(label)
                if (!normalized.contains(key) && !normalized.replace("시","").contains(key.replace("시","").ifBlank { key })) return@mapNotNull null
                val area = listOfNotNull(address.adminArea, address.subAdminArea, address.locality, address.subLocality)
                    .distinct().joinToString(" ")
                JSONObject().put("latitude",address.latitude).put("longitude",address.longitude)
                    .put("name",region).put("admin1",area)
            }
        if (matches.map { it.optString("admin1") }.distinct().size > 1)
            return error("동명 지역입니다. 시도 또는 시군구를 함께 말씀해 주세요.").put("clarify", true)
        return matches.firstOrNull()
    }

    fun fetch(task: String, context: android.content.Context? = null): JSONObject {
        val city = cityFromTask(task) ?: return error("어느 도시의 날씨인지 다시 물어보세요.")
        return runCatching {
            val place = city.removeSuffix("특별시").removeSuffix("광역시").removeSuffix("특별자치시").let { if (it.length >= 3) it.removeSuffix("시") else it }
            val korean = city.any { it in '가'..'힣' }
            val local = if (context != null && korean) runCatching { domestic(context, city) }.getOrNull() else null
            if (local != null && local.optBoolean("clarify")) return local
            val first = local ?: run {
                val query = URLEncoder.encode(place, "UTF-8")
                val geocode = readJson("https://geocoding-api.open-meteo.com/v1/search?name=$query&count=10&language=ko&format=json")
                val places = geocode.optJSONArray("results") ?: return error("지역을 찾을 수 없습니다.")
                val hits = (0 until places.length()).mapNotNull { places.optJSONObject(it) }.filter {
                    !korean || (it.optString("country_code") == "KR" &&
                        Bv300ConversationPolicy.normalizedRegion(it.optString("name")).removeSuffix("시") ==
                        Bv300ConversationPolicy.normalizedRegion(place).removeSuffix("시"))
                }
                if (korean && hits.size > 1) return error("상위 지역을 함께 말씀해 주세요.").put("clarify",true)
                hits.firstOrNull() ?: return error("지역을 확인할 수 없습니다.")
            }
            val name = first.getString("name")
            val lat = first.getDouble("latitude")
            val lon = first.getDouble("longitude")
            check(lat.isFinite() && lat in -90.0..90.0 && lon.isFinite() && lon in -180.0..180.0)
            val weather = readJson(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code" +
                    "&hourly=temperature_2m&past_days=1" +
                    "&timezone=auto&forecast_days=1",
            )
            val current = weather.getJSONObject("current")
            val daily = weather.getJSONObject("daily")
            val date = java.time.LocalDate.parse(current.getString("time").take(10))
            val dates = daily.getJSONArray("time")
            val today = (0 until dates.length()).first { dates.getString(it) == date.toString() }
            val yesterday = date.minusDays(1).toString()
            val prev = (0 until dates.length()).firstOrNull { dates.getString(it) == yesterday }
            val output = JSONObject().put("result", "success")
                .put("source", "Open-Meteo")
                .put("location", listOf(name, first.optString("admin1"), first.optString("country")).filter { it.isNotBlank() }.distinct().joinToString(", "))
                .put("local_time", current.getString("time"))
                .put("timezone", weather.getString("timezone"))
                .put("temperature_c", finite(current.getDouble("temperature_2m")))
                .put("feels_like_c", finite(current.getDouble("apparent_temperature")))
                .put("humidity_percent", finite(current.getDouble("relative_humidity_2m")))
                .put("weather", weatherDescription(current.getInt("weather_code")))
                .put("wind_kmh", finite(current.getDouble("wind_speed_10m")))
                .put("today_max_c", finite(daily.getJSONArray("temperature_2m_max").getDouble(today)))
                .put("today_min_c", finite(daily.getJSONArray("temperature_2m_min").getDouble(today)))
                .put("today_rain_probability_percent", finite(daily.getJSONArray("precipitation_probability_max").getDouble(today)))
            if (prev != null) {
                val diff = Bv300ConversationPolicy
                val high = daily.getJSONArray("temperature_2m_max").optDouble(prev)
                val low = daily.getJSONArray("temperature_2m_min").optDouble(prev)
                output.put("yesterday_date", yesterday)
                    .put("guide","어제는 모델 추정, 오늘은 예보. 차이는 오늘에서 어제를 뺀 값. 어제 현재 시각 관측치로 표현하지 마세요.")
                if (high.isFinite()) output.put("yesterday_max_c",high)
                    .put("max_delta_c",diff.deltaC(output.getDouble("today_max_c"), high))
                if (low.isFinite()) output.put("yesterday_min_c",low)
                    .put("min_delta_c",diff.deltaC(output.getDouble("today_min_c"), low))
                daily.optJSONArray("weather_code")?.let { codes ->
                    if (!codes.isNull(prev)) output.put("yesterday_weather",weatherDescription(codes.getInt(prev)))
                }
                weather.optJSONObject("hourly")?.let { hourly ->
                    val times = hourly.optJSONArray("time") ?: return@let
                    val temps = hourly.optJSONArray("temperature_2m") ?: return@let
                    val hour = current.getString("time").substring(10,13) + ":00"
                    fun temp(day: String) = (0 until times.length()).firstOrNull { times.optString(it) == day + hour }
                        ?.let { temps.optDouble(it) }?.takeIf { it.isFinite() }
                    val a = temp(date.toString())
                    val b = temp(yesterday)
                    if (a != null && b != null) output.put("comparison_hour",hour.drop(1))
                        .put("today_hour_c",a).put("yesterday_hour_c",b).put("hour_delta_c",diff.deltaC(a,b))
                }
            }
            output
        }.getOrElse { error("현재 날씨 정보를 받아오지 못했습니다. 인터넷 연결을 확인하고 다시 물어보세요.") }
    }

    private fun finite(value: Double): Double {
        check(value.isFinite())
        return value
    }

    private fun readJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        connection.instanceFollowRedirects = false
        try {
            check(connection.responseCode == 200)
            val bytes = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() + count <= 128 * 1024)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            return JSONObject(bytes.toString(Charsets.UTF_8))
        } finally { connection.disconnect() }
    }

    internal fun weatherDescription(code: Int): String = when (code) {
        0 -> "맑음"
        1, 2 -> "구름 조금"
        3 -> "흐림"
        45, 48 -> "안개"
        51, 53, 55, 56, 57 -> "이슬비"
        61, 63, 65, 66, 67 -> "비"
        71, 73, 75, 77 -> "눈"
        80, 81, 82 -> "소나기"
        85, 86 -> "눈 소나기"
        95, 96, 99 -> "뇌우"
        else -> "날씨 상태 미확인"
    }
}
