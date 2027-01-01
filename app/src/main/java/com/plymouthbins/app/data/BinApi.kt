package com.plymouthbins.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AuthExpired(msg: String) : RuntimeException(msg)

object BinApi {

    // Single shared connection pool / dispatcher across all sessions. Derived per-fetch
    // clients only differ by cookieJar, so HTTP/2 connections are reused.
    private val sharedPool = ConnectionPool(maxIdleConnections = 5, keepAliveDuration = 5, TimeUnit.MINUTES)
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .connectionPool(sharedPool)
        .build()

    private class JarCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, Cookie>()
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            store.values.filter { it.matches(url) }
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) store["${c.domain}|${c.name}"] = c
        }
        fun seed(host: String, header: String) {
            for (pair in header.split(";")) {
                val kv = pair.trim().split("=", limit = 2)
                if (kv.size != 2 || kv[0].isBlank()) continue
                val c = Cookie.Builder()
                    .domain(host)
                    .path("/")
                    .name(kv[0].trim())
                    .value(kv[1].trim())
                    .build()
                store["${c.domain}|${c.name}"] = c
            }
        }
    }

    private fun clientForJar(jar: JarCookieJar): OkHttpClient =
        baseClient.newBuilder().cookieJar(jar).build()

    data class FetchResult(
        val rows: List<BinCollection>,
        val premiseLookupId: String,
        // Resolved related UPRN. Equal to garden UPRN for private dwellings; different
        // (often a 9-prefixed entity ID) for communal/shared-bin properties. Callers
        // should cache this to skip future premise probes for the same address.
        val relatedUprn: String,
    )

    data class AddressOption(val uprn: String, val label: String)

    /** POST 560d with a postcode; returns the address list. WebView-free. */
    suspend fun searchAddresses(creds: BootstrapCreds, postcode: String): List<AddressOption> =
        withContext(Dispatchers.IO) {
            val jar = JarCookieJar().apply { seed(Constants.BASE.toHttpUrl().host, creds.cookieHeader) }
            val fv = JSONObject().apply {
                put("postcode_search", field("postcode_search", postcode))
                put("chooseAddress", field("chooseAddress", "", "select"))
            }
            val data = postLookup(jar, creds, Constants.LOOKUP_ADDRESS_SEARCH, fv)
            val rows = (data.optJSONObject("integration")?.optJSONObject("transformed")?.opt("rows_data")) ?: return@withContext emptyList()
            val out = mutableListOf<AddressOption>()
            val push: (JSONObject?) -> Unit = { r ->
                if (r != null) {
                    val uprn = r.optString("uprn").ifBlank { r.optString("name") }
                    val label = r.optString("display").ifBlank { r.optString("name") }
                    if (uprn.isNotBlank() && label.isNotBlank())
                        out += AddressOption(uprn, label)
                }
            }
            when (rows) {
                is JSONArray -> for (i in 0 until rows.length()) push(rows.optJSONObject(i))
                is JSONObject -> rows.keys().forEach { push(rows.optJSONObject(it)) }
            }
            out
        }

    /** POST 6936 with a UPRN; returns the matching collectiveKey. WebView-free. */
    suspend fun fetchCollectiveKey(creds: BootstrapCreds, uprn: String): String =
        withContext(Dispatchers.IO) {
            val jar = JarCookieJar().apply { seed(Constants.BASE.toHttpUrl().host, creds.cookieHeader) }
            val fv = JSONObject().apply {
                put("collectiveUPRN", field("collectiveUPRN", uprn))
                put("collectiveUPRNGarden", field("collectiveUPRNGarden", uprn))
                put("UPRN", field("UPRN", uprn))
                put("collectivePremiseDetailGetUPRN", field("collectivePremiseDetailGetUPRN", uprn))
            }
            val data = postLookup(jar, creds, Constants.LOOKUP_COLLECTIVE_KEY, fv)
            val rows = data.optJSONObject("integration")?.optJSONObject("transformed")?.opt("rows_data")
                ?: return@withContext ""
            val first: JSONObject? = when (rows) {
                is JSONArray -> rows.optJSONObject(0)
                is JSONObject -> rows.keys().asSequence().firstOrNull()?.let { rows.optJSONObject(it) }
                else -> null
            }
            first?.optString("collectiveKey")?.trim().orEmpty()
        }

    /** POSTs one runLookup. Every lookup goes through here so they all send the same credentials. */
    private fun postLookup(
        jar: JarCookieJar,
        creds: BootstrapCreds,
        lookupId: String,
        formValues: JSONObject,
        noRetry: Boolean = false,
    ): JSONObject {
        val url = (Constants.BASE + "/apibroker/runLookup").toHttpUrl().newBuilder()
            .addQueryParameter("id", lookupId)
            .addQueryParameter("repeat_against", "")
            .addQueryParameter("noRetry", noRetry.toString())
            .addQueryParameter("getOnlyTokens", "undefined")
            .addQueryParameter("log_id", "")
            .addQueryParameter("lookupContextToken", creds.lookupContextToken)
            .addQueryParameter("app_name", "AF-Renderer::Self")
            .addQueryParameter("_", System.currentTimeMillis().toString())
            .addQueryParameter("sid", creds.sid)
            .build()
        val body = JSONObject().apply {
            put("stopOnFailure", true)
            put("usePHPIntegrations", true)
            put("stage_id", Constants.STAGE_ID)
            put("stage_name", Constants.STAGE_NAME)
            put("formId", Constants.FORM_ID)
            put("processId", Constants.PROCESS_ID)
            put("formValues", JSONObject().put("Section 1", formValues))
            put("tokens", JSONObject().put("csrf_token", creds.csrf))
        }.toString()
        val req = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .header("x-requested-with", "XMLHttpRequest")
            .header("content-type", "application/json")
            .header("referer", Constants.FILLFORM_URL)
            .header("accept", "*/*")
            .header("User-Agent", Constants.USER_AGENT)
            .build()
        clientForJar(jar).newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                // The body names the reason, e.g. {"error":"missing_context_token"}.
                val reason = runCatching { JSONObject(raw).optString("error") }.getOrDefault("")
                val msg = "Council site refused the request (HTTP ${resp.code}${if (reason.isBlank()) "" else ": $reason"})"
                AppLog.e("API: $lookupId $msg")
                if (resp.code in setOf(401, 403, 419)) throw AuthExpired(msg)
                error(msg)
            }
            val json = JSONObject(raw)
            harvestCsrf(json, creds)
            if (json.optString("status") != "done") {
                AppLog.e("API: $lookupId status != done :: ${raw.take(300)}")
                if (looksLikeAuthFailure(raw)) throw AuthExpired("Council session expired")
                error("Council lookup failed")
            }
            return json
        }
    }

    suspend fun fetchSchedule(
        creds: BootstrapCreds,
        uprn: String,
        collectiveKey: String,
        daysAhead: Int = 60,
        daysBack: Int = 1,
        cachedRelatedUprn: String = "",
    ): FetchResult {
        val jar = JarCookieJar()
        val host = Constants.BASE.toHttpUrl().host
        jar.seed(host, creds.cookieHeader)

        var premiseId = ""
        var relatedUprn = uprn

        when {
            cachedRelatedUprn == uprn -> {
                AppLog.i("API: skipping premise probe — cached as private")
            }
            cachedRelatedUprn.isNotBlank() && cachedRelatedUprn != uprn -> {
                relatedUprn = cachedRelatedUprn
                premiseId = Constants.LOOKUP_PREMISE
                AppLog.i("API: using cached related=$cachedRelatedUprn (communal)")
            }
            else -> {
                Progress.set("Checking premise…")
                runCatching { fetchRelatedUprn(jar, creds, uprn, collectiveKey, Constants.LOOKUP_PREMISE) }
                    .onSuccess { rel ->
                        if (rel.isNotEmpty() && rel != uprn) {
                            premiseId = Constants.LOOKUP_PREMISE
                            relatedUprn = rel
                            AppLog.i("API: premise=${Constants.LOOKUP_PREMISE} -> related=$rel")
                        }
                    }
                    .onFailure { AppLog.w("API: premise resolve failed (${it.message})") }
            }
        }

        Progress.set("Fetching schedule…")
        // Failures propagate: a refused request must not look like an empty schedule.
        val rows = withContext(Dispatchers.IO) {
            fetchScheduleRows(jar, creds, uprn, relatedUprn, collectiveKey, daysAhead, daysBack)
        }
        AppLog.i("API: schedule -> ${rows.size} rows")

        return FetchResult(
            rows = rows.distinctBy { it.id() }.sortedBy { it.date },
            premiseLookupId = premiseId,
            relatedUprn = relatedUprn,
        )
    }

    private fun fetchRelatedUprn(
        jar: JarCookieJar,
        creds: BootstrapCreds,
        uprn: String,
        collectiveKey: String,
        lookupId: String = Constants.LOOKUP_PREMISE,
    ): String {
        val now = LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0)
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        val start = now.format(fmt)
        val end = now.plusDays(14).format(fmt)

        val formValues = JSONObject().apply {
            put("collectiveKey", field("collectiveKey", collectiveKey, "textarea"))
            put("collectiveUPRNGarden", field("collectiveUPRNGarden", uprn))
            put("collectiveUPRN", field("collectiveUPRN", uprn))
            put("UPRN", field("UPRN", uprn))
            put("collectivePremiseDetailGetUPRN", field("collectivePremiseDetailGetUPRN", uprn))
            put("collectiveGetJobStartDate", field("collectiveGetJobStartDate", start))
            put("collectiveGetJobEndDate", field("collectiveGetJobEndDate", end))
        }
        val rows = postLookup(jar, creds, lookupId, formValues, noRetry = true)
            .optJSONObject("integration")
            ?.optJSONObject("transformed")
            ?.opt("rows_data") ?: return ""
        val firstRow: JSONObject? = when (rows) {
            is JSONArray -> rows.optJSONObject(0)
            is JSONObject -> rows.keys().asSequence().firstOrNull()?.let { rows.optJSONObject(it) }
            else -> null
        }
        return firstRow?.optString("collectiveRelatedUPRN", "")?.trim() ?: ""
    }

    private fun fetchScheduleRows(
        jar: JarCookieJar,
        creds: BootstrapCreds,
        gardenUprn: String,
        relatedUprn: String,
        collectiveKey: String,
        daysAhead: Int,
        daysBack: Int,
    ): List<BinCollection> {
        val lookupId = Constants.LOOKUP_SCHEDULE
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        val now = LocalDateTime.now().withHour(0).withMinute(0).withSecond(0).withNano(0)
        val start = now.minusDays(daysBack.toLong()).format(fmt)
        val end = now.plusDays(daysAhead.toLong() + 1).format(fmt)

        val formValues = JSONObject().apply {
            put("collectiveKey", field("collectiveKey", collectiveKey, "textarea"))
            put("collectiveUPRNGarden", field("collectiveUPRNGarden", gardenUprn))
            put("collectiveUPRN", field("collectiveUPRN", relatedUprn))
            put("UPRN", field("UPRN", gardenUprn))
            put("collectiveRelatedUPRN", field("collectiveRelatedUPRN", relatedUprn))
            put("collectivePremiseDetailGetUPRN", field("collectivePremiseDetailGetUPRN", gardenUprn))
            put("collectiveGetJobStartDate", field("collectiveGetJobStartDate", start))
            put("collectiveGetJobEndDate", field("collectiveGetJobEndDate", end))
        }

        AppLog.i("API: POST $lookupId garden=$gardenUprn related=$relatedUprn")
        val rows = postLookup(jar, creds, lookupId, formValues)
            .optJSONObject("integration")
            ?.optJSONObject("transformed")
            ?.opt("rows_data") ?: return emptyList()
        return parseRows(rows)
    }

    private fun harvestCsrf(json: JSONObject, creds: BootstrapCreds) {
        val candidates = listOf(
            json.optString("csrf_token"),
            json.optJSONObject("tokens")?.optString("csrf_token") ?: "",
            json.optJSONObject("integration")?.optJSONObject("transformed")
                ?.optJSONObject("tokens")?.optString("csrf_token") ?: "",
        )
        for (c in candidates) {
            if (c.isNotBlank() && c.matches(Regex("[a-f0-9]{16,}")) && c != creds.csrf) {
                AppLog.i("API: csrf rotated -> ${c.take(8)}…")
                creds.csrf = c
                return
            }
        }
    }

    private fun looksLikeAuthFailure(raw: String): Boolean {
        val s = raw.lowercase()
        return "csrf" in s || "session" in s && "expir" in s || "unauthor" in s || "token" in s && "invalid" in s
    }

    private val DATE_FORMATS = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS"),
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d MMM yyyy"),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy"),
    )

    private fun tryParseDate(raw: String): LocalDate? {
        val s = raw.trim().substringBefore('T').let { if (it.contains(' ')) raw.trim().substringBefore(' ') else it }
        for (f in DATE_FORMATS) {
            runCatching { return LocalDate.parse(if (s.length in 8..10) s else raw.trim(), f) }
        }
        runCatching { return LocalDate.parse(raw.trim()) }
        return null
    }

    private fun parseRows(rows: Any): List<BinCollection> {
        val list = mutableListOf<BinCollection>()
        var rejectedDate = 0
        var rejectedBlank = 0
        var rejectedSentinel = 0
        var firstSample: String? = null
        val each: (JSONObject) -> Unit = { r ->
            if (firstSample == null) firstSample = r.toString().take(300)
            val ds = r.optString("collectiveCollectionDate")
            val wt = r.optString("collectiveWasteType")
            val st = r.optString("collectiveStatus")
            val wp = r.optString("collectiveWorkpackName")
            val round = Regex("Waste-([A-Z]\\d+)-").find(wp)?.groupValues?.getOrNull(1) ?: ""
            val date = tryParseDate(ds)
            when {
                wt.isBlank() -> rejectedBlank++
                wt.equals("No jobs found", ignoreCase = true) -> rejectedSentinel++
                date == null -> { rejectedDate++; AppLog.w("Row parse: bad date '$ds' waste='$wt'") }
                else -> list += BinCollection(date, wt, st, round = round)
            }
        }
        when (rows) {
            is JSONArray -> for (i in 0 until rows.length()) (rows.optJSONObject(i))?.let(each)
            is JSONObject -> rows.keys().forEach { k -> rows.optJSONObject(k)?.let(each) }
        }
        if (firstSample != null) AppLog.i("Row sample: $firstSample")
        val rej = rejectedDate + rejectedBlank + rejectedSentinel
        if (rej > 0) AppLog.w("Rows rejected: date=$rejectedDate blank=$rejectedBlank sentinel=$rejectedSentinel")
        return list.sortedBy { it.date }
    }

    private fun field(name: String, value: String, ftype: String = "text"): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("type", ftype)
            put("value", value)
            put("value_changed", true)
            put("hidden", false)
            put("_hidden", true)
            put("valid", true)
            put("isMandatory", false)
            put("isRepeatable", false)
        }
}
