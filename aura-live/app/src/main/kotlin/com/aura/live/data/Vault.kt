package com.aura.live.data

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.time.Instant
import java.util.Locale

/**
 * One note in the local vault. The id is the markdown file name without the
 * extension; the title comes from frontmatter, then the first heading, then the
 * file name.
 */
data class VaultNote(
    val id: String,
    val title: String,
    val body: String,
    val tags: List<String>,
    val links: List<String>,
    val createdAt: Long,
    val updatedAt: Long
)

data class VaultStats(
    val notes: Int,
    val links: Int,
    val tags: Int,
    val words: Int
)

/**
 * A self-contained Obsidian-style vault.
 *
 * The framework, built here rather than imported, is deliberately small:
 *  - every note is a plain UTF-8 markdown file in `filesDir/vault`
 *  - optional YAML frontmatter holds title, created, updated and tags
 *  - `[[Note title]]` and `[[Note title|alias]]` are real links
 *  - `#tag` anywhere in the note is a tag
 *  - backlinks are computed by scanning the vault, so the graph needs no
 *    database and survives copying the folder to another editor
 *
 * Files are written atomically (temp file then rename). The app is the only
 * writer, but the folder remains readable and portable markdown.
 */
class Vault private constructor(
    private val root: File,
    private val legacyFile: File
) {

    constructor(context: Context) : this(
        File(context.filesDir, "vault"),
        File(context.filesDir, "memory.json")
    )

    /** Host tests and future importers can point at any plain directory. */
    constructor(root: File) : this(root, File(root.parentFile, "memory.json"))
    private val lock = Any()

    init {
        runCatching { root.mkdirs() }
    }

    fun all(): List<VaultNote> = synchronized(lock) {
        migrateLegacyOnce()
        loadAll()
    }

    fun stats(): VaultStats = synchronized(lock) {
        migrateLegacyOnce()
        val notes = loadAll()
        VaultStats(
            notes = notes.size,
            links = notes.sumOf { it.links.size },
            tags = notes.flatMap { it.tags }.map { it.lowercase(Locale.ROOT) }
                .distinct().size,
            words = notes.sumOf { note ->
                note.body.split(Regex("\\s+")).count { it.isNotBlank() }
            }
        )
    }

    /** Creates a memory note and returns it, or null when the text is empty. */
    fun addMemory(text: String): VaultNote? {
        val clean = text.trim().replace(Regex("\\s+"), " ")
        if (clean.isEmpty()) return null
        return synchronized(lock) {
            migrateLegacyOnce()
            val title = uniqueTitle(autoTitle(clean))
            writeNote(
                file = File(root, "${slug(title)}.md"),
                title = title,
                body = clean,
                tags = listOf(TAG_MEMORY),
                created = System.currentTimeMillis(),
                updated = System.currentTimeMillis()
            )
        }
    }

    /**
     * Creates a general note. The body is raw markdown, so it may contain
     * `[[links]]` and `#tags` of its own.
     */
    fun create(title: String, body: String, tags: List<String> = emptyList()): VaultNote? {
        val cleanTitle = cleanTitleText(title)
        val cleanBody = body.trim()
        if (cleanTitle.isEmpty() || cleanBody.isEmpty()) return null
        return synchronized(lock) {
            migrateLegacyOnce()
            val finalTitle = uniqueTitle(cleanTitle)
            writeNote(
                file = File(root, "${slug(finalTitle)}.md"),
                title = finalTitle,
                body = cleanBody,
                tags = cleanTags(tags),
                created = System.currentTimeMillis(),
                updated = System.currentTimeMillis()
            )
        }
    }

    fun update(noteId: String, title: String? = null, body: String? = null): VaultNote? =
        synchronized(lock) {
            migrateLegacyOnce()
            val file = File(root, "$noteId.md")
            val existing = (if (file.exists()) parse(file) else null) ?: return null
            val nextTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: existing.title
            val nextBody = body?.trim()?.takeIf { it.isNotEmpty() } ?: existing.body
            writeNote(
                file = file,
                title = nextTitle,
                body = nextBody,
                tags = existing.tags.filterNot { it == TAG_MEMORY },
                created = existing.createdAt,
                updated = System.currentTimeMillis()
            )
        }

    fun delete(noteId: String): Boolean = synchronized(lock) {
        migrateLegacyOnce()
        val file = File(root, "$noteId.md")
        file.exists() && file.delete()
    }

    /** Deletes every note whose title, body or tags match the phrase. */
    fun deleteMatching(query: String): Int = synchronized(lock) {
        migrateLegacyOnce()
        val needle = query.trim().trimStart('#')
        if (needle.isEmpty()) return 0
        var removed = 0
        for (note in loadAll()) {
            val hit = note.title.contains(needle, ignoreCase = true) ||
                note.body.contains(needle, ignoreCase = true) ||
                note.tags.any { it.contains(needle, ignoreCase = true) }
            if (hit && File(root, "${note.id}.md").delete()) removed++
        }
        removed
    }

    /** Ranked full-text search. Title and tag hits weigh more than body hits. */
    fun find(query: String, limit: Int = 12): List<VaultNote> = synchronized(lock) {
        migrateLegacyOnce()
        val tokens = query.lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .map { it.trimStart('#') }
            .filter { it.length >= 2 }
        if (tokens.isEmpty()) return emptyList()
        loadAll()
            .map { note ->
                var score = 0
                val title = note.title.lowercase(Locale.ROOT)
                val body = note.body.lowercase(Locale.ROOT)
                val tags = note.tags.joinToString(" ").lowercase(Locale.ROOT)
                for (token in tokens) {
                    if (title.contains(token)) score += 6
                    if (tags.contains(token)) score += 4
                    if (body.contains(token)) score += 1
                    if (note.links.any { it.lowercase(Locale.ROOT).contains(token) }) score += 2
                }
                note to score
            }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<VaultNote, Int>> { it.second }
                .thenByDescending { it.first.updatedAt })
            .take(limit)
            .map { it.first }
    }

    fun byTitle(title: String): VaultNote? = synchronized(lock) {
        migrateLegacyOnce()
        val needle = normalize(cleanTitleText(title))
        loadAll().firstOrNull {
            normalize(it.title) == needle || normalize(it.id) == needle
        }
    }

    /** Notes that link to [note], in either `[[Title]]` or `[[Title|alias]]` form. */
    fun backlinks(note: VaultNote): List<VaultNote> = synchronized(lock) {
        migrateLegacyOnce()
        val target = normalize(note.title)
        loadAll().filter { other ->
            other.id != note.id && other.links.any {
                normalize(it) == target || normalize(it) == normalize(note.id)
            }
        }.sortedByDescending { it.updatedAt }
    }

    /**
     * The block appended to the system instruction. It keeps the prompt small:
     * the most recent notes only, with an honest note that older ones exist and
     * can be found with the search tool.
     */
    fun promptBlock(limit: Int = 24): String = synchronized(lock) {
        migrateLegacyOnce()
        val notes = loadAll().sortedByDescending { it.updatedAt }
        if (notes.isEmpty()) {
            return "Memory vault: empty. There are no saved notes yet."
        }
        val shown = notes.take(limit)
        buildString {
            appendLine("Memory vault (local markdown notes; [[links]] point to real notes):")
            for (note in shown) {
                val tagText = if (note.tags.isEmpty()) "" else
                    " " + note.tags.joinToString(" ") { "#$it" }
                appendLine("- [[${note.title}]]$tagText — ${excerpt(note.body, 220)}")
            }
            val hidden = notes.size - shown.size
            if (hidden > 0) {
                appendLine("($hidden older note${if (hidden == 1) "" else "s"} not shown. " +
                    "Use search_memories to find them.)")
            }
        }.trim()
    }

    fun noteCount(): Int = synchronized(lock) {
        migrateLegacyOnce()
        loadAll().size
    }

    // ------------------------------------------------------------ file layer

    private fun loadAll(): List<VaultNote> {
        val files = root.listFiles { file -> file.isFile && file.extension == "md" }
            ?: return emptyList()
        return files.mapNotNull { runCatching { parse(it) }.getOrNull() }
    }

    private fun parse(file: File): VaultNote? {
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        var body = raw.trimStart('\uFEFF')
        var meta = emptyMap<String, String>()
        val front = FRONTMATTER.find(body)
        if (front != null) {
            meta = front.groupValues[1].lineSequence()
                .mapNotNull { line ->
                    val index = line.indexOf(':')
                    if (index <= 0) null
                    else line.substring(0, index).trim().lowercase(Locale.ROOT) to
                        line.substring(index + 1).trim()
                }
                .toMap()
            body = body.substring(front.range.last + 1).trimStart('\n', '\r')
        }
        val title = meta["title"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: firstHeading(body)
            ?: file.nameWithoutExtension
        val created = parseTime(meta["created"]) ?: file.lastModified()
        val updated = parseTime(meta["updated"]) ?: file.lastModified()
        val metaTags = parseTags(meta["tags"])
        val inlineTags = INLINE_TAG.findAll(body)
            .map { it.groupValues[1].lowercase(Locale.ROOT) }
            .toList()
        val tags = (metaTags + inlineTags).distinct()
        val links = LINK.findAll(body)
            .map { it.groupValues[1].trim().removeSuffix("\\") }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        return VaultNote(
            id = file.nameWithoutExtension,
            title = title,
            body = body.trim(),
            tags = tags,
            links = links,
            createdAt = created,
            updatedAt = updated
        )
    }

    private fun writeNote(
        file: File,
        title: String,
        body: String,
        tags: List<String>,
        created: Long,
        updated: Long
    ): VaultNote {
        val tagLine = if (tags.isEmpty()) "" else
            "tags: [${tags.joinToString(", ")}]\n"
        val text = buildString {
            appendLine("---")
            appendLine("title: ${title.replace("\n", " ")}")
            appendLine("created: ${Instant.ofEpochMilli(created)}")
            appendLine("updated: ${Instant.ofEpochMilli(updated)}")
            append(tagLine)
            appendLine("---")
            appendLine()
            append(body)
            appendLine()
        }
        runCatching { root.mkdirs() }
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text, Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.delete()
            if (!temp.renameTo(file)) file.writeText(text, Charsets.UTF_8)
        }
        return parse(file) ?: VaultNote(
            id = file.nameWithoutExtension,
            title = title,
            body = body,
            tags = tags,
            links = emptyList(),
            createdAt = created,
            updatedAt = updated
        )
    }

    /**
     * One-time import of the old JSON diary. It writes the same markdown notes
     * the new system uses, keeps the original file as a `.legacy` backup, and
     * marks the migration so it never duplicates notes.
     */
    private fun migrateLegacyOnce() {
        val marker = File(root, ".legacy-migrated")
        if (marker.exists()) return
        val raw = runCatching {
            if (legacyFile.exists()) legacyFile.readText(Charsets.UTF_8) else ""
        }.getOrNull().orEmpty()
        if (raw.isNotBlank()) {
            val array = runCatching { JSONArray(raw) }.getOrNull()
            if (array != null) {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val text = item.optString("text", "").trim()
                    if (text.isEmpty()) continue
                    val time = item.optLong("time", System.currentTimeMillis())
                    val title = uniqueTitle(autoTitle(text))
                    writeNote(
                        file = File(root, "${slug(title)}.md"),
                        title = title,
                        body = text,
                        tags = listOf(TAG_MEMORY),
                        created = time,
                        updated = time
                    )
                }
            }
        }
        runCatching {
            marker.writeText("1", Charsets.UTF_8)
            if (legacyFile.exists()) {
                legacyFile.renameTo(File(legacyFile.parentFile, "memory.json.legacy"))
            }
        }
    }

    // --------------------------------------------------------------- helpers

    private fun cleanTitleText(value: String): String =
        value.trim()
            .removePrefix("[[")
            .removeSuffix("]]")
            .substringBefore("|")
            .substringBefore("#")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun autoTitle(text: String): String {
        val firstSentence = text.lineSequence().firstOrNull().orEmpty().trim()
        val words = firstSentence.split(Regex("\\s+")).filter { it.isNotBlank() }
        val base = if (firstSentence.length <= 64) {
            words.joinToString(" ")
        } else {
            words.take(9).joinToString(" ")
        }
        return base
            .trim(' ', '.', ',', ';', ':', '!', '?', '-')
            .take(64)
            .ifBlank { "Memory" }
    }

    private fun uniqueTitle(base: String): String {
        val existing = loadAll().map { normalize(it.title) }.toSet()
        var candidate = base
        var index = 2
        while (normalize(candidate) in existing) {
            candidate = "$base $index"
            index++
        }
        return candidate
    }

    private fun slug(title: String): String {
        var base = title.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), "-")
            .trim('-')
            .take(52)
        if (base.isBlank()) base = "note"
        var candidate = base
        var index = 2
        while (File(root, "$candidate.md").exists()) {
            candidate = "$base-$index"
            index++
        }
        return candidate
    }

    private fun cleanTags(tags: List<String>): List<String> = tags
        .map { it.trim().removePrefix("#").lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it.length <= 32 }
        .distinct()

    private fun parseTags(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        return value
            .removePrefix("[")
            .removeSuffix("]")
            .split(',')
            .map { it.trim().trim('"', '\'').removePrefix("#").lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
    }

    private fun parseTime(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        value.toLongOrNull()?.let { return it }
        return runCatching { Instant.parse(value.trim()).toEpochMilli() }.getOrNull()
    }

    private fun firstHeading(body: String): String? =
        body.lineSequence().firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")?.trim()?.takeIf { it.isNotEmpty() }

    private fun excerpt(body: String, max: Int): String {
        val clean = body
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("#+\\s*"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (clean.length <= max) clean else clean.take(max).trimEnd() + "…"
    }

    private fun normalize(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private companion object {
        const val TAG_MEMORY = "memory"
        val FRONTMATTER = Regex("^---\\r?\\n([\\s\\S]*?)\\r?\\n---\\r?\\n?")
        val LINK = Regex("\\[\\[([^\\]|#]+)(?:[|#][^\\]]*)?\\]\\]")
        val INLINE_TAG = Regex("(?<![#\\p{L}\\p{N}_])#([\\p{L}\\p{N}_/-]{2,})")
    }
}
