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
        return city.takeIf { it.length in 2..40 && it.matches(Regex("[\\p{L} .,'-]+")) }
    }

    private fun error(message: String) = JSONObject().put("result", "unavailable").put("message", message)

    fun fetch(task: String): JSONObject {
        val city = cityFromTask(task) ?: return error("어느 도시의 날씨인지 다시 물어보세요.")
        return runCatching {
            val place = city.removeSuffix("특별시").removeSuffix("광역시").removeSuffix("특별자치시").let { if (it.length >= 3) it.removeSuffix("시") else it }
            val first = if (place.replace(" ", "") in setOf("장군면","세종장군면","세종시장군면","세종특별자치시장군면")) {
                // Approximate area for the forecast grid, never the user's GPS.
                JSONObject().put("name","세종시 장군면 일대").put("latitude",36.497).put("longitude",127.206)
            } else {
            val query = URLEncoder.encode(place, "UTF-8")
            val geocode = readJson("https://geocoding-api.open-meteo.com/v1/search?name=$query&count=5&language=ko&format=json")
            val places = geocode.optJSONArray("results") ?: return error("도시를 찾을 수 없습니다. 도시명을 확인하세요.")
            (0 until places.length()).mapNotNull { places.optJSONObject(it) }
                .firstOrNull { it.optString("country_code") == "KR" && it.optString("name").startsWith(place) }
                ?: places.optJSONObject(0) ?: return error("도시를 찾을 수 없습니다. 도시명을 확인하세요.")
            }
            val name = first.getString("name")
            val lat = first.getDouble("latitude")
            val lon = first.getDouble("longitude")
            check(lat.isFinite() && lat in -90.0..90.0 && lon.isFinite() && lon in -180.0..180.0)
            val weather = readJson(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&timezone=auto&forecast_days=1",
            )
            val current = weather.getJSONObject("current")
            val daily = weather.getJSONObject("daily")
            JSONObject().put("result", "success")
                .put("source", "Open-Meteo")
                .put("location", listOf(name, first.optString("admin1"), first.optString("country")).filter { it.isNotBlank() }.distinct().joinToString(", "))
                .put("local_time", current.getString("time"))
                .put("timezone", weather.getString("timezone"))
                .put("temperature_c", finite(current.getDouble("temperature_2m")))
                .put("feels_like_c", finite(current.getDouble("apparent_temperature")))
                .put("humidity_percent", finite(current.getDouble("relative_humidity_2m")))
                .put("weather", weatherDescription(current.getInt("weather_code")))
                .put("wind_kmh", finite(current.getDouble("wind_speed_10m")))
                .put("today_max_c", finite(daily.getJSONArray("temperature_2m_max").getDouble(0)))
                .put("today_min_c", finite(daily.getJSONArray("temperature_2m_min").getDouble(0)))
                .put("today_rain_probability_percent", finite(daily.getJSONArray("precipitation_probability_max").getDouble(0)))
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
