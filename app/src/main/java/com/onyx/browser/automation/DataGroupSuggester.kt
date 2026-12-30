package com.onyx.browser.automation

/**
 * Which recurring data groups a script needs, so the script screen can tick them for the person (and tuck the rest away).
 * A group matches a pool ("email", "referralcode") by its name, or because its entries are of that type.
 */
object DataGroupSuggester {

    /** The data pools the fields of [steps] draw from ("dob" for the day / month / year of one date). Ticks, choices and fixed texts need none. */
    fun neededPools(steps: List<RecordedStep>): List<String> {
        val out = linkedSetOf<String>()
        for (st in steps) {
            if (st.kind != StepKind.Field || st.customValue.isNotBlank()) continue
            val (base, ord) = VaultRepository.splitOrdinal(st.fieldType)
            if (base.endsWith("checkbox") || base == "choice" || base == "otp" || base.isBlank()) continue
            val b = if (base == "dobyear" || base == "dobmonth" || base == "dobday") "dob" else base
            out.add(if (ord > 1) b + ord else b)
            // a "date and time" box takes its date from the dob data and its time from the time data, when there is some
            if (wantsTime(st)) out.add("time")
        }
        return out.toList()
    }

    /** A date box that also takes a time of day ("Date and time"). */
    fun wantsTime(step: RecordedStep): Boolean = step.kind == StepKind.Field && step.customValue.isBlank() &&
        VaultRepository.splitOrdinal(step.fieldType).first == "dob" &&
        (step.domType.equals("datetime-local", true) || Regex("hh\\s*:\\s*mm", RegexOption.IGNORE_CASE).containsMatchIn(step.placeholder))

    /** Does [group] hold the values of pool [key]? The name decides first ("referral code" = referralcode, "emails" = email), then the entries. */
    fun matches(group: VaultGroup, key: String): Boolean {
        val base = VaultRepository.splitOrdinal(key).first
        // an "Email/Mobile" box is served by plain e-mail data or plain phone data as well
        if (base == "emailmobile" && (matches(group, "email") || matches(group, "phone"))) return true
        val gk = VaultRepository.slotKey(group.name)
        if (gk == key || VaultRepository.splitOrdinal(group.name).first == base && VaultRepository.splitOrdinal(group.name).second <= 1 && key == base) return true
        if (VaultRepository.similarKey(gk, listOf(key)) != null) return true
        val loose = group.name.lowercase().replace(Regex("[^a-z]"), "")
        if (base.length >= 4 && (loose == base + "s" || loose == base)) return true
        return group.entries.asSequence().take(60).any { VaultRepository.slotKey(VaultRepository.effectiveType(it, group.name)) == key }
    }

    /** A data pool that no chosen group serves, and the (1-based) steps of the script that need it. */
    data class Missing(val pool: String, val label: String, val steps: List<Int>)

    /**
     * What [groups] (the ticked data and the default data) do not cover, step by step, so the person knows which dataset to make.
     * A confirm box repeats the box above it (no data of its own), and a 2nd / 3rd box is served by the plain data of its type too.
     */
    fun missing(steps: List<RecordedStep>, groups: List<VaultGroup>): List<Missing> {
        val out = linkedMapOf<String, MutableList<Int>>()
        steps.forEachIndexed { i, st ->
            val pool = neededPools(listOf(st)).firstOrNull() ?: return@forEachIndexed
            // neededPools sees one step only: the number of a 2nd date / e-mail is already part of the step's type
            val (base, ord) = VaultRepository.splitOrdinal(pool)
            if (base.startsWith("confirm") || base == "time") return@forEachIndexed   // a time is made up when there is no data
            val served = groups.any { matches(it, pool) || (ord > 1 && matches(it, base)) }
            if (!served) out.getOrPut(pool) { mutableListOf() }.add(i + 1)
        }
        return out.map { (pool, nums) ->
            val (base, ord) = VaultRepository.splitOrdinal(pool)
            val name = if (base == "unknown") "Unassigned field (assign a type)" else FieldTypeMapper.displayLabel(base) + if (ord > 1) " $ord" else ""
            Missing(pool, name, nums)
        }
    }

    /** Every group that could serve some pool of the script, in the order the groups were made. */
    fun relevant(steps: List<RecordedStep>, groups: List<VaultGroup>): Set<String> {
        val pools = neededPools(steps)
        return groups.filter { g -> pools.any { matches(g, it) } }.map { it.name }.toSet()
    }

    /**
     * The groups a script should have now: a script with none gets [suggest]; a script that already has some also gets a group for
     * each pool that nothing ticked serves, if that group was made AFTER the groups were chosen (it is not in [known]). A group the person
     * saw and left unticked stays unticked.
     */
    fun complete(steps: List<RecordedStep>, groups: List<VaultGroup>, selected: Collection<String>, known: Collection<String>): List<String> {
        // a dataset that was deleted (or renamed) is no longer part of the script
        val out = LinkedHashSet(selected.filter { name -> groups.any { it.name == name } })
        if (out.isEmpty()) return suggest(steps, groups).toList()
        for (key in neededPools(steps)) {
            val fit = groups.filter { matches(it, key) }
            val exact = fit.filter { VaultRepository.slotKey(it.name) == key }
            val ticked = fit.filter { it.name in out }
            if (ticked.any { VaultRepository.slotKey(it.name) == key }) continue
            // a group that only HOLDS such entries already serves the pool, unless one named exactly for it has been made since
            val fresh = (if (ticked.isNotEmpty()) exact else exact.ifEmpty { fit }).filter { it.name !in known && it.name !in out }
            val add = fresh.lastOrNull { it.unusedCount > 0 } ?: fresh.lastOrNull() ?: continue
            out.add(add.name)
        }
        return out.toList()
    }

    /**
     * One group per pool. Groups with similar names that fit the same pool: the one not already ticked for another pool,
     * and if every one of them is, the most recently made.
     */
    fun suggest(steps: List<RecordedStep>, groups: List<VaultGroup>): Set<String> {
        val chosen = linkedSetOf<String>()
        for (key in neededPools(steps)) {
            val fit = groups.filter { matches(it, key) }
            if (fit.isEmpty()) continue
            // a group named exactly like the pool comes first, then groups that only hold entries of it
            val exact = fit.filter { VaultRepository.slotKey(it.name) == key }
            var pool = if (exact.isNotEmpty()) exact else fit
            // "Email/Mobile" next to a country-code box is a phone box: tick the phone data before the e-mail data
            if (exact.isEmpty() && key == "emailmobile" && "countrycode" in neededPools(steps)) {
                pool = pool.filter { matches(it, "phone") }.ifEmpty { pool }
            }
            if (pool.any { it.name in chosen }) continue   // an earlier pool's group already serves this pool too
            val fresh = pool.filter { it.name !in chosen && it.unusedCount > 0 }
            chosen.add((fresh.lastOrNull() ?: pool.last()).name)
        }
        return chosen
    }
}
