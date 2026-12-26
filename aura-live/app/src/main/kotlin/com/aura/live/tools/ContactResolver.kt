package com.aura.live.tools

import android.content.Context
import android.provider.ContactsContract
import java.util.Locale
import kotlin.math.min

/**
 * Finds the closest contact for a spoken name.
 *
 * Rules:
 *  - Numbers are reduced to their last 10 digits; identical numbers count once.
 *  - A contact's WhatsApp number is preferred over its mobile number.
 *  - An exact full-name match wins outright; otherwise small spelling errors
 *    are tolerated.
 *  - More than one different plausible person returns Multiple, never a guess.
 */
class ContactResolver(private val context: Context) {

    sealed class Match {
        data class Found(val name: String, val number: String) : Match() {
            val last4: String get() = number.takeLast(4)
        }

        data class Multiple(val names: List<String>) : Match()
        data class NotFound(val suggestions: List<String>) : Match()
    }

    private data class Phone(
        val number: String,
        val normalized: String,
        val accountType: String?,
        val type: Int
    )

    private data class Person(
        val id: Long,
        val name: String,
        val phones: MutableList<Phone> = mutableListOf()
    ) {
        fun bestPhone(): Phone? =
            phones.firstOrNull { it.accountType.equals("com.whatsapp", ignoreCase = true) }
                ?: phones.firstOrNull { it.type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE }
                ?: phones.firstOrNull()
    }

    fun find(query: String): Match {
        val asked = query.trim()
        if (asked.isEmpty()) return Match.NotFound(emptyList())

        val people = loadPeople()
        if (people.isEmpty()) return Match.NotFound(emptyList())

        // One entry per unique phone number. Prefer the WhatsApp-backed entry.
        val byNumber = LinkedHashMap<String, Person>()
        for (person in people) {
            val best = person.bestPhone() ?: continue
            val existing = byNumber[best.normalized]
            if (existing == null) {
                byNumber[best.normalized] = person
            } else if (!isWhatsApp(existing.bestPhone()) && isWhatsApp(best)) {
                byNumber[best.normalized] = person
            }
        }
        val candidates = byNumber.values.toList()
        if (candidates.isEmpty()) return Match.NotFound(emptyList())

        val exact = candidates.filter { it.name.equals(asked, ignoreCase = true) }
        if (exact.size == 1) {
            val phone = exact[0].bestPhone() ?: return Match.NotFound(emptyList())
            return Match.Found(exact[0].name, waNumber(phone.normalized))
        }
        if (exact.size > 1) {
            return Match.Multiple(exact.map { it.name }.distinct())
        }

        val needle = normalizeName(asked)
        if (needle.isEmpty()) return Match.NotFound(emptyList())
        val threshold = maxOf(2, min(3, needle.length / 3 + 1))
        val scored = candidates.map { person ->
            val name = normalizeName(person.name)
            val distance = when {
                name == needle -> 0
                name.contains(needle) || needle.contains(name) -> 1
                else -> levenshtein(name, needle)
            }
            Triple(person, name, distance)
        }.filter { (_, _, distance) -> distance <= threshold }
            .sortedBy { it.third }

        if (scored.isNotEmpty()) {
            if (scored.size > 1) {
                return Match.Multiple(scored.map { it.first.name }.distinct())
            }
            val person = scored.first().first
            val phone = person.bestPhone() ?: return Match.NotFound(emptyList())
            return Match.Found(person.name, waNumber(phone.normalized))
        }

        val suggestions = candidates
            .map { it to levenshtein(normalizeName(it.name), needle) }
            .sortedBy { it.second }
            .take(3)
            .map { it.first.name }
        return Match.NotFound(suggestions)
    }

    private fun loadPeople(): List<Person> {
        val resolver = context.contentResolver
        val base = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE
        )
        val withAccount = base + "account_type"

        val cursor = runCatching {
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                withAccount,
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )
        }.getOrNull() ?: runCatching {
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                base,
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            )
        }.getOrNull() ?: return emptyList()

        val people = LinkedHashMap<Long, Person>()
        cursor.use {
            val idIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val nameIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIndex = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val accountIndex = it.getColumnIndex("account_type")
            if (idIndex < 0 || nameIndex < 0 || numberIndex < 0) return emptyList()

            while (it.moveToNext()) {
                val id = it.getLong(idIndex)
                val name = it.getString(nameIndex)?.trim().orEmpty()
                val rawNumber = it.getString(numberIndex).orEmpty()
                val normalized = normalizeNumber(rawNumber)
                if (name.isEmpty() || normalized.isEmpty()) continue

                val person = people.getOrPut(id) { Person(id, name) }
                if (person.phones.any { phone -> phone.normalized == normalized }) continue
                person.phones += Phone(
                    number = rawNumber,
                    normalized = normalized,
                    accountType = if (accountIndex >= 0) it.getString(accountIndex) else null,
                    type = if (typeIndex >= 0) it.getInt(typeIndex) else 0
                )
            }
        }
        return people.values.toList()
    }

    private fun normalizeNumber(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    private fun waNumber(normalized: String): String =
        if (normalized.length == 10) "91$normalized" else normalized

    private fun isWhatsApp(phone: Phone?): Boolean =
        phone?.accountType.equals("com.whatsapp", ignoreCase = true)

    private fun normalizeName(value: String): String {
        val cleaned = buildString(value.length) {
            for (char in value.lowercase(Locale.US)) {
                append(if (char.isLetterOrDigit()) char else ' ')
            }
        }
        return cleaned.replace(Regex("\\s+"), " ").trim()
    }

    private fun levenshtein(first: String, second: String): Int {
        if (first == second) return 0
        if (first.isEmpty()) return second.length
        if (second.isEmpty()) return first.length
        var previous = IntArray(second.length + 1) { it }
        var current = IntArray(second.length + 1)
        for (i in 1..first.length) {
            current[0] = i
            for (j in 1..second.length) {
                val cost = if (first[i - 1] == second[j - 1]) 0 else 1
                current[j] = min(
                    min(current[j - 1] + 1, previous[j] + 1),
                    previous[j - 1] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[second.length]
    }
}
