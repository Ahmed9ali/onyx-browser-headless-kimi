package com.onyx.browser.automation

import org.json.JSONObject
import java.util.UUID

enum class StepKind { Field, Wait, CaptchaWait, ClickNext, DeleteCookies, Loop, LoopStart, LoopEnd, RefreshPage }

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
    /** How a popup this step opened was answered while recording: "ok", "cancel", "text:..." ("" = OK). */
    val dialogAnswer: String = "",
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
        put("dialogAnswer", dialogAnswer)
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
            dialogAnswer = json.optString("dialogAnswer", ""),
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

    const val CLICK_ONLY = "click"

    val assignOptions: List<Option> = listOf(
        Option("email", "Email"), Option("emailmobile", "Email/Mobile"), Option("confirmemail", "Confirm Email"),
        Option("password", "Password"), Option("confirmpassword", "Confirm Password"),
        Option("phone", "Phone"), Option("confirmphone", "Confirm Phone"),
        Option("firstname", "First Name"), Option("middlename", "Middle Name"),
        Option("lastname", "Last Name"), Option("fullname", "Full Name"),
        Option("username", "Username"), Option("nickname", "Nickname"),
        Option("fathername", "Father Name"), Option("mothername", "Mother Name"),
        Option("referralcode", "Referral Code"), Option("promocode", "Promo / Coupon Code"),
        Option("idnumber", "ID Number"), Option("passportnumber", "Passport Number"),
        Option("nationality", "Nationality"),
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
        Option("number", "Number"),
        Option("amount", "Amount"),
        Option("quantity", "Quantity"),
        Option("age", "Age"),
        Option("time", "Time"),
        Option("search", "Search Text"),
        Option("apartment", "Apartment / Address Line 2"),
        Option("landmark", "Landmark"),
        Option("county", "County / District"),
        Option("occupation", "Occupation"),
        Option("department", "Department"),
        Option("experience", "Years of Experience"),
        Option("salary", "Salary / Income"),
        Option("education", "Qualification"),
        Option("school", "School / College"),
        Option("employeeid", "Employee ID"),
        Option("studentid", "Student ID"),
        Option("maritalstatus", "Marital Status"),
        Option("language", "Language"),
        Option("religion", "Religion"),
        Option("bloodgroup", "Blood Group"),
        Option("height", "Height"),
        Option("weight", "Weight"),
        Option("cardnumber", "Card Number"),
        Option("cardname", "Name on Card"),
        Option("cardexpiry", "Card Expiry"),
        Option("cardcvv", "Card CVV"),
        Option("bankaccount", "Bank Account"),
        Option("ifsc", "IFSC / Routing Code"),
        Option("iban", "IBAN"),
        Option("upiid", "UPI ID"),
        Option("walletaddress", "Wallet Address"),
        Option("taxid", "Tax ID / PAN"),
        Option("ssn", "SSN"),
        Option("drivinglicense", "Driving Licence"),
        Option("vehiclenumber", "Vehicle Number"),
        Option("securityquestion", "Security Question"),
        Option("securityanswer", "Security Answer"),
        Option("linkedin", "LinkedIn"),
        Option("github", "GitHub"),
        Option("twitter", "Twitter / X"),
        Option("instagram", "Instagram"),
        Option("facebook", "Facebook"),
        Option("telegram", "Telegram"),
        Option("discord", "Discord"),
        Option("skype", "Skype"),
        // not a data type: the step becomes a plain tap
        Option(CLICK_ONLY, "Button (click only)"),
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
        "fathername" to "fathername", "mothername" to "mothername", "referralcode" to "referralcode", "promocode" to "promocode",
        "idnumber" to "idnumber", "passportnumber" to "passportnumber", "nationality" to "nationality",
        "otp" to "otp", "termscheckbox" to "termscheckbox", "checkbox" to "checkbox", "text" to "text",
        "number" to "number", "amount" to "amount", "quantity" to "quantity", "age" to "age", "time" to "time",
        "search" to "search", "apartment" to "apartment", "landmark" to "landmark", "county" to "county", "occupation" to "occupation",
        "department" to "department", "experience" to "experience", "salary" to "salary", "education" to "education", "school" to "school",
        "employeeid" to "employeeid", "studentid" to "studentid", "maritalstatus" to "maritalstatus", "language" to "language", "religion" to "religion",
        "bloodgroup" to "bloodgroup", "height" to "height", "weight" to "weight", "cardnumber" to "cardnumber", "cardname" to "cardname",
        "cardexpiry" to "cardexpiry", "cardcvv" to "cardcvv", "bankaccount" to "bankaccount", "ifsc" to "ifsc", "iban" to "iban",
        "upiid" to "upiid", "walletaddress" to "walletaddress", "taxid" to "taxid", "ssn" to "ssn", "drivinglicense" to "drivinglicense",
        "vehiclenumber" to "vehiclenumber", "securityquestion" to "securityquestion", "securityanswer" to "securityanswer", "linkedin" to "linkedin", "github" to "github",
        "twitter" to "twitter", "instagram" to "instagram", "facebook" to "facebook", "telegram" to "telegram", "discord" to "discord",
        "skype" to "skype",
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

    private val LEADING_VERB = Regex("^(please\\s+)?(enter|type|input|select|choose|pick|add|provide|fill( in)?)(\\s+(your|a|an|the))?\\s+", RegexOption.IGNORE_CASE)
    private val TRAILING_NOTE = Regex("\\s*\\((optional|required)\\)\\s*$", RegexOption.IGNORE_CASE)
    private val MASK = Regex("(dd|mm|yyyy|yy)\\s*[/.\\-]|x{3,}|#{3,}|_{2,}|•{3,}", RegexOption.IGNORE_CASE)

    /** The page's own words for a box, when they read as a name ("Parent name"), else null (an example value, a mask, a raw id). */
    fun pageName(label: String): String? {
        var n = label.replace(Regex("\\s+"), " ").trim().trimEnd('*', ':', ' ')
        n = TRAILING_NOTE.replace(n, "").trimEnd('*', ':', ' ')
        n = LEADING_VERB.replace(n, "")
        val letters = n.count { it.isLetter() }
        val rawId = !n.contains(' ') && (n.contains('_') || n.contains('[') || n.contains('-') && n == n.lowercase() || Regex("^[a-z]+[A-Z]").containsMatchIn(n))
        val usable = letters >= 2 && letters >= n.count { it.isDigit() } && !rawId && !n.contains('@') && !MASK.containsMatchIn(n) &&
            !n.startsWith("e.g", true) && !n.equals("Element", true) && !n.equals("Unknown field", true) && !n.endsWith(" Input")
        if (!usable) return null
        n = n.replaceFirstChar { it.uppercase() }
        return if (n.length > 30) n.take(29).trimEnd() + "…" else n
    }

    /** Name of a recorded field: what its data type is called; what the page calls it only when no type was detected. */
    fun stepName(canonical: String, pageLabel: String): String {
        val base = canonical.trimEnd { it.isDigit() }
        // "text" says only that it is a box: the page's words say more
        if (base.isBlank() || base == "text") return pageName(pageLabel) ?: fieldRowLabel(canonical, pageLabel)
        return fieldRowLabel(canonical, pageLabel)
    }

    fun fieldRowLabel(canonical: String, fallback: String): String = when {
        canonical == "termscheckbox" -> "Terms Checkbox"
        canonical == "otp" -> "Verification Code"
        canonical == "checkbox" -> if (fallback.isNotBlank()) "$fallback Checkbox" else "Checkbox"
        canonical.isNotBlank() -> "${displayLabel(canonical)} Input"
        fallback.isNotBlank() -> fallback
        else -> "Unknown field"
    }
}