package com.aura.live.operator

import java.util.Locale

/**
 * Conservative keyword floor for high-risk screen actions, adapted from
 * Open Skydive's safety gate.
 *
 * A tap, long-press or double-tap on a control whose visible label says
 * Send, Delete, Pay, Submit, Call and similar is never performed on the first
 * attempt. The service answers CONFIRMATION REQUIRED; only after the user
 * speaks a new request (so MaxAccessibility's request serial advances) may a
 * retry with confirm=true run. This is a floor, not a full risk model:
 * ordinary controls run without friction, risky words always ask.
 */
object RiskyActions {

    private val RISKY = Regex(
        "\\b(" +
            "send|submit|delete|remove|erase|wipe|clear all|" +
            "factory reset|reset all|reset phone|erase all data|" +
            "pay|payment|pay now|buy|buy now|purchase|checkout|place order|order now|" +
            "transfer|confirm|complete purchase|donate|subscribe|unsubscribe|" +
            "book now|reserve|call|dial|block|report|uninstall|install|" +
            "sign out|log out|logout|deactivate|close account|delete account|" +
            "allow|grant" +
            ")\\b",
        RegexOption.IGNORE_CASE
    )

    /** Labels that contain a risky word but are ordinary navigation or info. */
    private val SAFE_LABELS = setOf(
        "call logs",
        "call log",
        "call history",
        "recent calls",
        "calls",
        "blocked numbers",
        "blocked callers",
        "report a problem",
        "send feedback",
        "sent",
        "payment methods",
        "payment method",
        "payment history"
    )

    fun normalize(label: String): String =
        label.trim().replace(Regex("\\s+"), " ").lowercase(Locale.US)

    /** The matched risky word, or null when the label is ordinary. */
    fun riskWord(label: String): String? {
        val clean = normalize(label)
        if (clean.isEmpty() || clean in SAFE_LABELS) return null
        val match = RISKY.find(clean) ?: return null
        return match.groupValues[1].lowercase(Locale.US)
    }

    fun isRisky(label: String): Boolean = riskWord(label) != null
}
