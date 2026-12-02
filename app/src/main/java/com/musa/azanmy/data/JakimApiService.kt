package com.musa.azanmy.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

object JakimApiService {

    private val MY_ZONE_ID: ZoneId = ZoneId.of("Asia/Kuala_Lumpur")
    private val HH_MM_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val jakimDateInputFormat = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d-MMM-yyyy")
        .toFormatter(Locale.ENGLISH)

    private val jakimSpaceDateFormat = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d MMM yyyy")
        .toFormatter(Locale.ENGLISH)

    private val jakimNumericDateFormat = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d-MM-yyyy")
        .toFormatter(Locale.ENGLISH)

    private val jakimSlashDateFormat = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d/MM/yyyy")
        .toFormatter(Locale.ENGLISH)

    private val hijriMonths = listOf(
        "Muharam",
        "Safar",
        "Rabiulawal",
        "Rabiulakhir",
        "Jamadilawal",
        "Jamadilakhir",
        "Rejab",
        "Syaaban",
        "Ramadan",
        "Syawal",
        "Zulkaedah",
        "Zulhijjah"
    )

    private val malayMonthMap = mapOf(
        "januari" to "Jan",
        "februari" to "Feb",
        "mac" to "Mar",
        "mei" to "May",
        "julai" to "Jul",
        "ogos" to "Aug",
        "ogo" to "Aug",
        "sept" to "Sep",
        "september" to "Sep",
        "oktober" to "Oct",
        "okt" to "Oct",
        "november" to "Nov",
        "disember" to "Dec",
        "dis" to "Dec"
    )

    suspend fun fetchMonthSchedule(
        zoneCode: String,
        yearMonth: YearMonth = YearMonth.now()
    ): Result<List<DailyPrayerTimes>> = withContext(Dispatchers.IO) {
        val cleanZone = zoneCode.trim().uppercase(Locale.ENGLISH)
        val monthPrefix = yearMonth.toString()
        val startDate = yearMonth.atDay(1).toString()
        val endDate = yearMonth.atEndOfMonth().toString()
        val nowMonth = YearMonth.now()

        var lastError: Throwable? = null
        var skipRemainingJakim = false

        // 1A. Sumber Rasmi JAKIM: GET period=month (paling pantas untuk bulan semasa)
        if (yearMonth == nowMonth) {
            val monthUrl =
                "https://www.e-solat.gov.my/index.php?r=esolatApi/takwimsolat&period=month&zone=$cleanZone"
            val res = executeJakimFetch(
                fullUrl = monthUrl,
                zoneCode = cleanZone,
                filterMonthPrefix = monthPrefix
            )
            if (res.isSuccess && !res.getOrNull().isNullOrEmpty()) {
                return@withContext res
            }
            lastError = res.exceptionOrNull()
            if (isHostUnreachableOrTimeout(lastError)) {
                skipRemainingJakim = true
            }
        }

        // 1B. Sumber Rasmi JAKIM: POST period=duration (untuk bulan depan atau fallback)
        if (!skipRemainingJakim) {
            val durationUrl =
                "https://www.e-solat.gov.my/index.php?r=esolatApi/takwimsolat&period=duration&zone=$cleanZone"
            val res = executeJakimFetch(
                fullUrl = durationUrl,
                zoneCode = cleanZone,
                postFields = mapOf(
                    "datestart" to startDate,
                    "dateend" to endDate
                ),
                filterMonthPrefix = monthPrefix
            )
            if (res.isSuccess && !res.getOrNull().isNullOrEmpty()) {
                return@withContext res
            }
            lastError = res.exceptionOrNull()
            if (isHostUnreachableOrTimeout(lastError)) {
                skipRemainingJakim = true
            }
        }

        // 1C. Sumber Rasmi JAKIM: GET period=year dan tapis bulan sasaran
        if (!skipRemainingJakim && yearMonth.year == LocalDate.now().year) {
            val yearUrl =
                "https://www.e-solat.gov.my/index.php?r=esolatApi/takwimsolat&period=year&zone=$cleanZone"
            val res = executeJakimFetch(
                fullUrl = yearUrl,
                zoneCode = cleanZone,
                filterMonthPrefix = monthPrefix
            )
            if (res.isSuccess && !res.getOrNull().isNullOrEmpty()) {
                return@withContext res
            }
            lastError = res.exceptionOrNull()
        }

        // 2. Fallback Mirror Data Rasmi JAKIM: Waktu Solat API v2 (api.waktusolat.app)
        val mirrorRes = executeWaktuSolatMirrorFetch(
            zoneCode = cleanZone,
            yearMonth = yearMonth,
            filterMonthPrefix = monthPrefix
        )
        if (mirrorRes.isSuccess && !mirrorRes.getOrNull().isNullOrEmpty()) {
            return@withContext mirrorRes
        }

        val finalErr = mirrorRes.exceptionOrNull() ?: lastError
        Result.failure(
            IllegalStateException(buildFriendlyErrorMessage(finalErr, lastError, cleanZone))
        )
    }

    private fun isHostUnreachableOrTimeout(err: Throwable?): Boolean {
        return err is UnknownHostException ||
            err is ConnectException ||
            err is SocketTimeoutException ||
            err is SSLException
    }

    private fun executeJakimFetch(
        fullUrl: String,
        zoneCode: String,
        postFields: Map<String, String>? = null,
        filterMonthPrefix: String? = null
    ): Result<List<DailyPrayerTimes>> {
        return try {
            val requestBuilder = Request.Builder()
                .url(fullUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept", "application/json, */*")

            if (postFields != null) {
                val formBuilder = FormBody.Builder()
                postFields.forEach { (k, v) -> formBuilder.add(k, v) }
                requestBuilder.post(formBuilder.build())
            } else {
                requestBuilder.get()
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Pelayan JAKIM memulangkan kod HTTP ${response.code}")
                }
                val body = response.body?.string()
                    ?: throw IllegalStateException("Respons kosong daripada pelayan JAKIM")
                val parsedAll = parseJakimJson(body)
                val parsed = if (filterMonthPrefix != null) {
                    parsedAll.filter { it.dateIso.startsWith(filterMonthPrefix) }
                } else {
                    parsedAll
                }
                if (parsed.isEmpty()) {
                    throw IllegalStateException("Tiada rekod waktu solat JAKIM untuk zon $zoneCode")
                }
                Result.success(parsed)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun executeWaktuSolatMirrorFetch(
        zoneCode: String,
        yearMonth: YearMonth,
        filterMonthPrefix: String
    ): Result<List<DailyPrayerTimes>> {
        return try {
            val mirrorUrl =
                "https://api.waktusolat.app/v2/solat/$zoneCode?year=${yearMonth.year}&month=${yearMonth.monthValue}"
            val request = Request.Builder()
                .url(mirrorUrl)
                .header("User-Agent", "AzanMY/1.0 (Android)")
                .header("Accept", "application/json")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Pelayan sandaran memulangkan kod HTTP ${response.code}")
                }
                val body = response.body?.string()
                    ?: throw IllegalStateException("Respons kosong daripada pelayan sandaran")
                val parsedAll = parseWaktuSolatMirrorJson(body, yearMonth)
                val parsed = parsedAll.filter { it.dateIso.startsWith(filterMonthPrefix) }
                if (parsed.isEmpty()) {
                    throw IllegalStateException("Tiada rekod waktu solat sandaran untuk zon $zoneCode")
                }
                Result.success(parsed)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseJakimJson(rawJson: String): List<DailyPrayerTimes> {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return emptyList()
        val root = JSONObject(trimmed)
        val array = root.optJSONArray("prayerTime") ?: return emptyList()
        val list = ArrayList<DailyPrayerTimes>(array.length())

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawDate = item.optString("date", "")
            val dateIso = normalizeDateToIso(rawDate)
            if (dateIso.isBlank()) continue

            val subuh = cleanTime(item.optString("fajr", ""))
            val syuruk = cleanTime(item.optString("syuruk", ""))
            val zohor = cleanTime(item.optString("dhuhr", ""))
            val asar = cleanTime(item.optString("asr", ""))
            val maghrib = cleanTime(item.optString("maghrib", ""))
            val isyak = cleanTime(item.optString("isha", ""))
            if (subuh.isBlank() || zohor.isBlank() || maghrib.isBlank()) continue

            val hijriRaw = item.optString("hijri", "")
            val dayEng = item.optString("day", "")

            list.add(
                DailyPrayerTimes(
                    dateIso = dateIso,
                    hijriRaw = hijriRaw,
                    hijriFormatted = formatHijriDate(hijriRaw),
                    dayName = translateDayToMalay(dayEng, dateIso),
                    subuh = subuh,
                    syuruk = syuruk,
                    zohor = zohor,
                    asar = asar,
                    maghrib = maghrib,
                    isyak = isyak
                )
            )
        }
        return list
    }

    private fun parseWaktuSolatMirrorJson(
        rawJson: String,
        requestedMonth: YearMonth
    ): List<DailyPrayerTimes> {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return emptyList()
        val root = JSONObject(trimmed)
        val array = root.optJSONArray("prayers") ?: return emptyList()

        val respYear = root.optInt("year", requestedMonth.year)
        val respMonth = root.optInt("month_number", requestedMonth.monthValue)
        val targetMonth = try {
            YearMonth.of(respYear, respMonth)
        } catch (_: Exception) {
            requestedMonth
        }

        val list = ArrayList<DailyPrayerTimes>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue

            val dayOfMonth = item.optInt("day", -1)
            val dateIso = if (dayOfMonth in 1..targetMonth.lengthOfMonth()) {
                targetMonth.atDay(dayOfMonth).toString()
            } else {
                normalizeDateToIso(item.optString("date", ""))
            }
            if (dateIso.isBlank()) continue

            val subuh = parseFlexibleTimeField(item, "fajr")
            val syuruk = parseFlexibleTimeField(item, "syuruk")
            val zohor = parseFlexibleTimeField(item, "dhuhr")
            val asar = parseFlexibleTimeField(item, "asr")
            val maghrib = parseFlexibleTimeField(item, "maghrib")
            val isyak = parseFlexibleTimeField(item, "isha")
            if (subuh.isBlank() || zohor.isBlank() || maghrib.isBlank()) continue

            val hijriRaw = item.optString("hijri", "")

            list.add(
                DailyPrayerTimes(
                    dateIso = dateIso,
                    hijriRaw = hijriRaw,
                    hijriFormatted = formatHijriDate(hijriRaw),
                    dayName = translateDayToMalay("", dateIso),
                    subuh = subuh,
                    syuruk = syuruk,
                    zohor = zohor,
                    asar = asar,
                    maghrib = maghrib,
                    isyak = isyak
                )
            )
        }
        return list
    }

    private fun parseFlexibleTimeField(item: JSONObject, key: String): String {
        val raw = item.opt(key) ?: return ""
        return when (raw) {
            is Number -> formatEpochToTime24(raw.toLong())
            is String -> {
                val trimmed = raw.trim()
                val asEpoch = trimmed.toLongOrNull()
                if (asEpoch != null && asEpoch > 100_000L) {
                    formatEpochToTime24(asEpoch)
                } else {
                    cleanTime(trimmed)
                }
            }
            else -> ""
        }
    }

    private fun formatEpochToTime24(epochValue: Long): String {
        if (epochValue <= 0L) return ""
        return try {
            val instant = if (epochValue > 100_000_000_000L) {
                Instant.ofEpochMilli(epochValue)
            } else {
                Instant.ofEpochSecond(epochValue)
            }
            instant.atZone(MY_ZONE_ID).format(HH_MM_FORMAT)
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildFriendlyErrorMessage(
        primaryErr: Throwable?,
        jakimErr: Throwable?,
        zoneCode: String
    ): String {
        val err = primaryErr ?: jakimErr
        return when (err) {
            is UnknownHostException ->
                "Tiada sambungan internet atau DNS gagal. Sila semak Wi-Fi/data mudah alih."
            is SocketTimeoutException ->
                "Sambungan ke pelayan JAKIM & sandaran tamat masa (timeout). Cuba lagi sebentar."
            is ConnectException ->
                "Gagal menyambung ke pelayan jadual solat. Semak sambungan rangkaian anda."
            is SSLException ->
                "Ralat sijil keselamatan (SSL) semasa menghubungi pelayan."
            else -> {
                val detail = err?.message?.takeIf { it.isNotBlank() }
                detail ?: "Gagal memuat turun jadual zon $zoneCode daripada JAKIM & pelayan sandaran."
            }
        }
    }

    private fun normalizeDateToIso(rawDate: String): String {
        val trimmed = rawDate.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) {
            return trimmed
        }

        val normalized = normalizeMalayMonthTokens(trimmed)
        val formatters = listOf(
            jakimDateInputFormat,
            jakimSpaceDateFormat,
            jakimNumericDateFormat,
            jakimSlashDateFormat
        )
        for (fmt in formatters) {
            try {
                return LocalDate.parse(normalized, fmt).toString()
            } catch (_: Exception) {
            }
        }
        return ""
    }

    private fun normalizeMalayMonthTokens(input: String): String {
        var result = input
        for ((myMonth, enMonth) in malayMonthMap) {
            val regex = Regex("\\b$myMonth\\b", RegexOption.IGNORE_CASE)
            if (regex.containsMatchIn(result)) {
                result = regex.replace(result, enMonth)
            }
        }
        return result
    }

    private fun cleanTime(rawTime: String): String {
        val parts = rawTime.trim().split(":")
        return if (parts.size >= 2) {
            "${parts[0].padStart(2, '0')}:${parts[1].padStart(2, '0')}"
        } else {
            rawTime.trim().take(5)
        }
    }

    fun formatHijriDate(hijriRaw: String): String {
        return try {
            val parts = hijriRaw.trim().split("-")
            if (parts.size == 3) {
                val year = parts[0]
                val monthIdx = parts[1].toInt() - 1
                val day = parts[2].toInt()
                val monthName = hijriMonths.getOrNull(monthIdx) ?: return hijriRaw
                "$day $monthName ${year}H"
            } else {
                hijriRaw
            }
        } catch (_: Exception) {
            hijriRaw
        }
    }

    private fun translateDayToMalay(dayEng: String, dateIso: String): String {
        return when (dayEng.trim().lowercase(Locale.ENGLISH)) {
            "monday" -> "Isnin"
            "tuesday" -> "Selasa"
            "wednesday" -> "Rabu"
            "thursday" -> "Khamis"
            "friday" -> "Jumaat"
            "saturday" -> "Sabtu"
            "sunday" -> "Ahad"
            else -> try {
                when (LocalDate.parse(dateIso).dayOfWeek.value) {
                    1 -> "Isnin"
                    2 -> "Selasa"
                    3 -> "Rabu"
                    4 -> "Khamis"
                    5 -> "Jumaat"
                    6 -> "Sabtu"
                    else -> "Ahad"
                }
            } catch (_: Exception) {
                dayEng
            }
        }
    }
}
