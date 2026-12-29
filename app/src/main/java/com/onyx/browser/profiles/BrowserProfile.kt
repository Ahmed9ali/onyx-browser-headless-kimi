package com.onyx.browser.profiles

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/** The values a profile reports to pages. Generated once and stored, so a site sees the same "device" on every visit. */
data class Fingerprint(
    val seed: Int,
    val cores: Int,
    val memory: Int,
    val languages: List<String>,
    val gpuVendor: String,
    val gpuRenderer: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("seed", seed).put("cores", cores).put("memory", memory)
        .put("languages", JSONArray(languages))
        .put("gpuVendor", gpuVendor).put("gpuRenderer", gpuRenderer)

    companion object {
        private val GPUS = listOf(
            "Qualcomm" to "Adreno (TM) 610", "Qualcomm" to "Adreno (TM) 619", "Qualcomm" to "Adreno (TM) 660",
            "Qualcomm" to "Adreno (TM) 740", "ARM" to "Mali-G52", "ARM" to "Mali-G57", "ARM" to "Mali-G68", "ARM" to "Mali-G78",
        )

        /** [languages] is the phone's own list: a random language would contradict the Accept-Language header and the IP address. */
        fun random(languages: List<String>): Fingerprint {
            val gpu = GPUS.random()
            return Fingerprint(
                seed = Random.nextInt(1, Int.MAX_VALUE),
                cores = listOf(4, 6, 8).random(),
                memory = listOf(4, 6, 8).random().let { if (it == 6) 8 else it }, // navigator.deviceMemory only reports powers of two
                languages = languages,
                gpuVendor = gpu.first,
                gpuRenderer = gpu.second,
            )
        }

        fun fromJson(o: JSONObject): Fingerprint = Fingerprint(
            seed = o.optInt("seed", 1),
            cores = o.optInt("cores", 8),
            memory = o.optInt("memory", 8),
            languages = o.optJSONArray("languages")?.let { a -> (0 until a.length()).map { a.getString(it) } }?.takeIf { it.isNotEmpty() }
                ?: listOf("en-US", "en"),
            gpuVendor = o.optString("gpuVendor", "Qualcomm"),
            gpuRenderer = o.optString("gpuRenderer", "Adreno (TM) 619"),
        )
    }
}

/** One identity: its own cookies and site storage (an AndroidX WebView profile), fingerprint and optional User-Agent. */
data class BrowserProfile(
    val id: String,
    val name: String,
    val userAgent: String = "",
    val fingerprint: Fingerprint? = null,
    /** Made for a single tab by the "separate session per tab" setting. */
    val automatic: Boolean = false,
) {
    val webProfileName: String get() = "onyx_p_$id"

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("userAgent", userAgent)
        .put("automatic", automatic)
        .also { o -> fingerprint?.let { o.put("fingerprint", it.toJson()) } }

    companion object {
        fun fromJson(o: JSONObject) = BrowserProfile(
            id = o.getString("id"),
            name = o.optString("name", "Profile"),
            userAgent = o.optString("userAgent", ""),
            fingerprint = o.optJSONObject("fingerprint")?.let { Fingerprint.fromJson(it) },
            automatic = o.optBoolean("automatic", false),
        )
    }
}
