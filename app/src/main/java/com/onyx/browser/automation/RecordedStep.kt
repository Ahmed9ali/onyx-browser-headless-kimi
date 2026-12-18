package com.onyx.browser.automation

import org.json.JSONObject
import java.util.UUID

enum class StepKind { Field, Wait, CaptchaWait, ClickNext, DeleteCookies, Loop, LoopStart, LoopEnd }

data class RecordedStep(
    val id: String = UUID.randomUUID().toString(),
    val sequenceIndex: Int,
    val kind: StepKind,

    val fieldType: String = "",
    val displayLabel: String = "",
    val tag: String = "",
    val domType: String = "",
    val name: String = "",
    val domId: String = "",
    val placeholder: String = "",
    val ariaLabel: String = "",
    val cssSelector: String = "",
    val xpath: String = "",
    val index: Int = -1,

    val customValue: String = "",
    /** Choice steps: name of a My Data field to take the option from. Blank = always pick the recorded option. */
    val dataKey: String = "",

    /** Loop steps: first / last step (by id) of the block, how many times in total it runs, [waitMs] pause between passes. */
    val loopFromId: String = "",
    val loopToId: String = "",
    val loopTimes: Int = 1,

    val waitMs: Long = 0L,
    val buttonLabel: String = "",
    val verified: Boolean = true,
    val addedAt: Long = System.currentTimeMillis(),
    /** Stable DOM field identifier supplied by the recorder; distinct from this step's persisted id. */
    val fid: String = "",
) {
    val isField get() = kind == StepKind.Field
    val isWait get() = kind == StepKind.Wait
    val isCaptchaWait get() = kind == StepKind.CaptchaWait
    val isClickNext get() = kind == StepKind.ClickNext
    val isDeleteCookies get() = kind == StepKind.DeleteCookies
    val isLoop get() = kind == StepKind.Loop || kind == StepKind.LoopStart || kind == StepKind.LoopEnd

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("fid", fid)
        put("sequenceIndex", sequenceIndex)
        put("kind", kind.name)
        put("fieldType", fieldType)
        put("displayLabel", displayLabel)
        put("tag", tag)
        put("domType", domType)
        put("name", name)
        put("domId", domId)
        put("placeholder", placeholder)
        put("ariaLabel", ariaLabel)
        put("cssSelector", cssSelector)
        put("xpath", xpath)
        put("index", index)
        put("customValue", customValue)
        put("dataKey", dataKey)
        put("loopFromId", loopFromId)
        put("loopToId", loopToId)
        put("loopTimes", loopTimes)
        put("waitMs", waitMs)
        put("buttonLabel", buttonLabel)
        put("verified", verified)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): RecordedStep = RecordedStep(
            id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
            fid = json.optString("fid", ""),
            sequenceIndex = json.optInt("sequenceIndex", 0),
            kind = runCatching { StepKind.valueOf(json.optString("kind", "Field")) }.getOrDefault(StepKind.Field),
            fieldType = json.optString("fieldType"),
            displayLabel = json.optString("displayLabel"),
            tag = json.optString("tag"),
            domType = json.optString("domType"),
            name = json.optString("name"),
            domId = json.optString("domId"),
            placeholder = json.optString("placeholder"),
            ariaLabel = json.optString("ariaLabel"),
            cssSelector = json.optString("cssSelector"),
            xpath = json.optString("xpath"),
            index = json.optInt("index", -1),
            customValue = json.optString("customValue", ""),
            dataKey = json.optString("dataKey", ""),
            loopFromId = json.optString("loopFromId", ""),
            loopToId = json.optString("loopToId", ""),
            loopTimes = json.optInt("loopTimes", 1),
            waitMs = json.optLong("waitMs", 0L),
            buttonLabel = json.optString("buttonLabel"),
            verified = json.optBoolean("verified", true),
            addedAt = json.optLong("addedAt", System.currentTimeMillis()),
        )
    }
}

object FieldTypeMapper {
    data class Option(val canonical: String, val label: String)

    val assignOptions: List<Option> = listOf(
        Option("email", "Email"), Option("emailmobile", "Email/Mobile"), Option("confirmemail", "Confirm Email"),
        Option("password", "Password"), Option("confirmpassword", "Confirm Password"),
        Option("phone", "Phone"), Option("confirmphone", "Confirm Phone"),
        Option("firstname", "First Name"), Option("middlename", "Middle Name"),
        Option("lastname", "Last Name"), Option("fullname", "Full Name"),
        Option("username", "Username"), Option("nickname", "Nickname"),
        Option("message", "Message"), Option("subject", "Subject"),
        Option("dob", "Date of Birth"), Option("dobyear", "Birth Year"),
        Option("dobmonth", "Birth Month"), Option("dobday", "Birth Day"),
        Option("date", "Date"), Option("datetime", "Date & Time"),
        Option("currency", "Currency"), Option("gender", "Gender"),
        Option("address", "Address"), Option("city", "City"),
        Option("state", "State"), Option("zip", "Zip / Postal Code"),
        Option("country", "Country"), Option("countrycode", "Country Code"),
        Option("company", "Company"), Option("website", "Website"), Option("jobtitle", "Job Title"),
        Option("otp", "OTP / Verification Code"), Option("termscheckbox", "Terms / Agree Checkbox"),
        Option("checkbox", "Checkbox (tick)"),
        Option("text", "Text"),
    )

    private val looksLikeToCanonical: Map<String, String> = mapOf(
        "email" to "email", "emailmobile" to "emailmobile", "confirmemail" to "confirmemail",
        "password" to "password", "confirmpassword" to "confirmpassword",
        "username" to "username", "firstname" to "firstname", "middlename" to "middlename",
        "lastname" to "lastname", "nickname" to "nickname", "fullname" to "fullname",
        "subject" to "subject", "message" to "message", "dob" to "dob",
        "dobyear" to "dobyear", "dobmonth" to "dobmonth", "dobday" to "dobday", "date" to "date", "datetime" to "datetime",
        "currency" to "currency", "gender" to "gender",
        "zip" to "zip", "city" to "city", "state" to "state", "country" to "country",
        "countrycode" to "countrycode", "address" to "address", "company" to "company",
        "jobtitle" to "jobtitle", "website" to "website", "choice" to "choice", "phone" to "phone", "confirmphone" to "confirmphone",
        "otp" to "otp", "termscheckbox" to "termscheckbox", "checkbox" to "checkbox", "text" to "text",
    )

    private val canonicalToLabel: Map<String, String> = assignOptions.associate { it.canonical to it.label }

    fun normalizeLooksLike(looksLike: String): String = looksLikeToCanonical[looksLike.trim().lowercase()] ?: ""

    fun displayLabel(canonical: String): String {
        canonicalToLabel[canonical]?.let { return it }
        // "dob2", "email3": the label of the base type plus its number
        val m = Regex("^([a-z]+)([2-9])$").find(canonical)
        if (m != null) canonicalToLabel[m.groupValues[1]]?.let { return it + " " + m.groupValues[2] }
        return canonical.replaceFirstChar { it.uppercase() }
    }

    fun fieldRowLabel(canonical: String, fallback: String): String = when {
        canonical == "termscheckbox" -> "Terms Checkbox"
        canonical == "checkbox" -> if (fallback.isNotBlank()) "$fallback Checkbox" else "Checkbox"
        canonical.isNotBlank() -> "${displayLabel(canonical)} Input"
        fallback.isNotBlank() -> fallback
        else -> "Unknown field"
    }
}