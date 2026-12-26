package com.aura.live.data

import android.content.Context

data class MemoryEntry(
    val text: String,
    val time: Long,
    val noteId: String = "",
    val title: String = "",
    val tags: List<String> = emptyList(),
    val links: List<String> = emptyList()
)

/**
 * MAX's memory is a local Obsidian-style markdown vault (see [Vault]). This
 * class keeps the small API the rest of the app and the voice tools already
 * use, so the old diary can be replaced without touching call sites.
 */
class Memory(context: Context) {

    private val vault = Vault(context)

    fun add(text: String): Boolean = vault.addMemory(text) != null

    fun remember(text: String): VaultNote? = vault.addMemory(text)

    fun createNote(title: String, body: String, tags: String = ""): VaultNote? {
        val tagList = tags.split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return vault.create(title, body, tagList)
    }

    fun remove(about: String): Int = vault.deleteMatching(about)

    fun deleteNote(noteId: String): Boolean = vault.delete(noteId)

    fun all(): List<MemoryEntry> = vault.all()
        .sortedByDescending { it.updatedAt }
        .map { note ->
            MemoryEntry(
                text = note.body.ifBlank { note.title },
                time = note.updatedAt,
                noteId = note.id,
                title = note.title,
                tags = note.tags,
                links = note.links
            )
        }

    fun promptBlock(): String = vault.promptBlock()

    fun search(query: String): List<VaultNote> = vault.find(query)

    fun read(title: String): VaultNote? = vault.byTitle(title)

    fun stats(): VaultStats = vault.stats()

    /** Spoken/tool result for a vault search. Keeps the tool layer thin. */
    fun searchResult(query: String): String {
        val results = vault.find(query)
        if (results.isEmpty()) return "No note matched: $query"
        return buildString {
            appendLine("Found ${results.size} note${if (results.size == 1) "" else "s"}:")
            for (note in results) {
                val tags = if (note.tags.isEmpty()) "" else
                    " " + note.tags.joinToString(" ") { "#$it" }
                appendLine("[[${note.title}]]$tags — ${note.body.replace(Regex("\\s+"), " ").take(200)}")
                val back = vault.backlinks(note)
                if (back.isNotEmpty()) {
                    appendLine("Linked from: " +
                        back.joinToString(", ") { "[[${it.title}]]" })
                }
            }
        }.trim()
    }

    /** Full note plus tags, outgoing links and computed backlinks. */
    fun readResult(title: String): String {
        val note = vault.byTitle(title)
            ?: return "No note titled: $title"
        val back = vault.backlinks(note)
        return buildString {
            appendLine("[[${note.title}]]")
            if (note.tags.isNotEmpty()) {
                appendLine("Tags: " + note.tags.joinToString(" ") { "#$it" })
            }
            if (note.links.isNotEmpty()) {
                appendLine("Links: " + note.links.joinToString(", ") { "[[$it]]" })
            }
            if (back.isNotEmpty()) {
                appendLine("Backlinks: " + back.joinToString(", ") { "[[${it.title}]]" })
            }
            appendLine()
            append(note.body)
        }.trim()
    }

    fun listResult(): String {
        val notes = vault.all().sortedByDescending { it.updatedAt }
        if (notes.isEmpty()) return "No memories yet"
        return buildString {
            appendLine("${notes.size} notes in the memory vault:")
            for (note in notes) {
                val tags = if (note.tags.isEmpty()) "" else
                    " " + note.tags.joinToString(" ") { "#$it" }
                appendLine("- [[${note.title}]]$tags")
            }
        }.trim()
    }
}
