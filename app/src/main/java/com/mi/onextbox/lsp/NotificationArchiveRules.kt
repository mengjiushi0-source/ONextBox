package com.mi.onextbox.lsp

/**
 * Pure notification-archive rules: identity matching, merging and encoded storage.
 *
 * A rule is `[uid, packageName, channelId?, archived]`. An app-level rule (blank channel) and a
 * channel-level rule may both exist for one package; the channel rule always wins.
 */
internal object NotificationArchiveRules {
    const val STORAGE_KEY = "notification_archive_rules"

    data class Rule(val uid: Int, val packageName: String, val channelId: String?, val archived: Boolean)

    data class Target(val uid: Int, val packageName: String, val channelId: String?)

    fun target(uid: Int, packageName: String, channelId: String?): Target? {
        if (uid < 0 || packageName.isBlank()) return null
        return Target(uid, packageName, channelId?.takeIf { it.isNotEmpty() })
    }

    /** Channel rules override the app-level rule of the same uid + package. */
    fun archived(rules: Collection<Rule>, target: Target): Boolean {
        val samePackage = rules.filter { it.uid == target.uid && it.packageName == target.packageName }
        samePackage.firstOrNull { it.channelId != null && it.channelId == target.channelId }?.let { return it.archived }
        return samePackage.firstOrNull { it.channelId == null }?.archived == true
    }

    fun countChannelOverrides(rules: Collection<Rule>, uid: Int, packageName: String): Int =
        rules.count { it.uid == uid && it.packageName == packageName && it.channelId != null }

    /** True when [target] must stay out of the view that is currently displayed. */
    fun hidden(archived: Boolean, archiveView: Boolean): Boolean = if (archiveView) !archived else archived

    fun withRule(rules: Collection<Rule>, rule: Rule): Set<Rule> {
        val next = LinkedHashSet(rules)
        next.removeAll { it.uid == rule.uid && it.packageName == rule.packageName && it.channelId == rule.channelId }
        next += rule
        return next
    }

    fun withoutRule(rules: Collection<Rule>, target: Target): Set<Rule> =
        rules.filterNotTo(LinkedHashSet()) {
            it.uid == target.uid && it.packageName == target.packageName && it.channelId == target.channelId
        }

    /** Rules whose app-level flag differs from the supplied archive view. */
    fun forPackage(rules: Collection<Rule>, uid: Int, packageName: String): List<Rule> =
        rules.filter { it.uid == uid && it.packageName == packageName }

    fun encode(rules: Collection<Rule>): Set<String> = rules.mapTo(LinkedHashSet()) { rule ->
        listOf(
            rule.uid.toString(),
            rule.packageName.replace(SEPARATOR, ' '),
            rule.channelId?.replace(SEPARATOR, ' ').orEmpty(),
            if (rule.archived) "1" else "0",
        ).joinToString(SEPARATOR.toString())
    }

    fun decode(encoded: Collection<String>): Set<Rule> = encoded.mapNotNullTo(LinkedHashSet()) { line ->
        val parts = line.split(SEPARATOR)
        if (parts.size != 4) return@mapNotNullTo null
        val uid = parts[0].toIntOrNull() ?: return@mapNotNullTo null
        val packageName = parts[1]
        if (uid < 0 || packageName.isBlank()) return@mapNotNullTo null
        Rule(uid, packageName, parts[2].takeIf { it.isNotEmpty() }, parts[3] == "1")
    }

    /** ASCII unit separator cannot appear in a package name or a notification channel id. */
    private const val SEPARATOR = '\u001F'
}
