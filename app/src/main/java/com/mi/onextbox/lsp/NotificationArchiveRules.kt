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

    // ---- FreeShift `vd1.java:205-214` wire format -------------------------
    //
    // Each rule is one JSON array string inside a StringSet:
    //   [uid, packageName, channelId|null, archived]
    // The reference module builds it with `new JSONArray().put(b).put(c).put(d).put(e)` and stores
    // the joined strings under `app_channel_rules_v2`.

    fun encodeJson(rule: Rule): String =
        "[" + rule.uid + ",\"" + escape(rule.packageName) + "\"," +
            (rule.channelId?.let { "\"" + escape(it) + "\"" } ?: "null") + "," +
            rule.archived + "]"

    fun decodeJson(line: String): Rule? {
        val text = line.trim()
        if (!text.startsWith("[") || !text.endsWith("]")) return null
        val parts = splitJson(text.substring(1, text.length - 1)) ?: return null
        if (parts.size != 4) return null
        val uid = parts[0].trim().toIntOrNull() ?: return null
        val packageName = unquote(parts[1])?.takeIf { it.isNotBlank() } ?: return null
        val channel = unquote(parts[2])
        val archived = parts[3].trim().toBooleanStrictOrNull() ?: return null
        if (uid < 0) return null
        return Rule(uid, packageName, channel?.takeIf { it.isNotEmpty() }, archived)
    }

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun unquote(value: String): String? {
        val text = value.trim()
        if (text == "null") return null
        if (text.length < 2 || !text.startsWith("\"") || !text.endsWith("\"")) return null
        val inner = text.substring(1, text.length - 1)
        val out = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            if (inner[i] == '\\' && i + 1 < inner.length) {
                out.append(inner[i + 1]); i += 2
            } else {
                out.append(inner[i]); i++
            }
        }
        return out.toString()
    }

    private fun splitJson(body: String): List<String>? {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var inString = false
        var escaped = false
        for (c in body) {
            when {
                escaped -> { current.append(c); escaped = false }
                c == '\\' && inString -> { current.append(c); escaped = true }
                c == '\"' -> { current.append(c); inString = !inString }
                c == ',' && !inString -> { parts += current.toString(); current.setLength(0) }
                else -> current.append(c)
            }
        }
        if (inString) return null
        parts += current.toString()
        return parts
    }
}
