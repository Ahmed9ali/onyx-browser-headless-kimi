package com.onyx.browser.automation

import org.json.JSONObject
import java.util.UUID

enum class StepKind {
    // Original recorded kinds (keep order stable for stored scripts)
    Field, Wait, CaptchaWait, ClickNext, DeleteCookies, Loop, LoopStart, LoopEnd,

    // New generic / Scrapling-style actions (executed via __onyxExt in the page)
    ExtractText,      // params: cssSelector/xpath, attribute?, includeHtml?, fields?
    ExtractAll,       // same but returns all matches as items[]
    ExtractAttribute, // params: cssSelector/xpath + attribute
    EvalJs,           // js source goes in customValue
    WaitForSelector,  // timeoutMs falls back to waitMs
    WaitForText,      // text goes in customValue
    ScrollTo,         // scroll first match into view
    ScrollBottom      // params: customValue = times, waitMs = pause between scrolls
}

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
    /** Recording only: unique id the recorder gave the tapped control; picks update exactly this step. */
    val fid: String = "",
) {
    val isField get() = kind == StepKind.Field
    val isWait get() = kind == StepKind.Wait
    val isCaptchaWait get() = kind == StepKind.CaptchaWait
    val isClickNext get() = kind == StepKind.ClickNext
    val isDeleteCookies get() = kind == StepKind.DeleteCookies
    val isLoop get() = kind == StepKind.Loop || kind == StepKind.LoopStart || kind == StepKind.LoopEnd
    val isExtract get() = kind == StepKind.ExtractText || kind == StepKind.ExtractAll || kind == StepKind.ExtractAttribute
    val isEval get() = kind == StepKind.EvalJs
    val isWaitFor get() = kind == StepKind.WaitForSelector || kind == StepKind.WaitForText
    val isScroll get() = kind == StepKind.ScrollTo || kind == StepKind.ScrollBottom
    /** Kinds that run page JS through the executor + __onyxExt bridge. */
    val isJsAction get() = isField || isClickNext || isExtract || isEval || isWaitFor || isScroll

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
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
        put("fid", fid)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): RecordedStep {
            val kindName = json.optString("kind", "Field")
            val kind = try { StepKind.valueOf(kindName) } catch (_: Exception) { StepKind.Field }
            return RecordedStep(
                id = json.optString("id", UUID.randomUUID().toString()),
                sequenceIndex = json.optInt("sequenceIndex", 0),
                kind = kind,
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
                loopFromId = json.optString("loopFromId"),
                loopToId = json.optString("loopToId"),
                loopTimes = json.optInt("loopTimes", 1),
                waitMs = json.optLong("waitMs", 0L),
                buttonLabel = json.optString("buttonLabel"),
                verified = json.optBoolean("verified", true),
                addedAt = json.optLong("addedAt", System.currentTimeMillis()),
                fid = json.optString("fid", ""),
            )
        }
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
        "dobyear" to "dobyear", "dobmonth" to "dobmonth", "dobday" to "dobday",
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
