package io.github.inquirydev.host

import io.github.inquirydev.Approval
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ToolFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.Serializable

@Serializable
data class Note(val date: String, val text: String)

@Serializable
internal data class Search(val from: String, val until: String, val query: String)

@Serializable
internal data class EditNote(val original: Note, val replacement: String)

class Notes {
    private val notes = mutableListOf<Note>().also { it.addAll(initialNotes()) }

    @Synchronized
    fun reset() {
        notes.clear()
        notes.addAll(initialNotes())
    }

    private fun initialNotes() = listOf(
        Note("2026-12-06", "Previous meeting — set priorities"),
        Note("2026-12-07", "Planning meeting — review sketches"),
        Note("2026-12-10", "Pick up prints"),
        Note("2026-12-13", "Team meeting — confirm delivery"),
        Note("2026-12-14", "Next meeting — check inventory"),
    )

    @Synchronized
    fun all(): List<Note> = notes.toList()

    @Synchronized
    fun save(index: Int?, note: Note) {
        if (index == null) notes.add(note) else notes[index] = note
    }

    fun register(inquiry: Inquiry) {
        inquiry.tools.register<EditNote, Unit>(
            "edit_note",
            "Replace the text of a matching dated note.",
            Approval.Required(ApprovalScope.Always) { arguments ->
                val edit = Json.decodeFromJsonElement<EditNote>(arguments)
                "Replace the note for ${edit.original.date}:\n" +
                    "\u201c${edit.original.text}\u201d\n\nNew text:\n\u201c${edit.replacement}\u201d"
            },
        ) { edit ->
            synchronized(this) {
                val index = notes.indices.singleOrNull { notes[it] == edit.original }
                    ?: throw ToolFailure("No unique matching note")
                if (edit.replacement.isBlank()) throw ToolFailure("Empty note")
                notes[index] = edit.original.copy(text = edit.replacement)
            }
        }
        inquiry.tools.register<Search, List<Note>>(
            "search_notes",
            "Find notes containing query from an inclusive ISO date until an exclusive ISO date.",
        ) { search ->
            all().filter {
                it.date >= search.from && it.date < search.until && it.text.contains(search.query, ignoreCase = true)
            }.sortedBy { it.date }
        }
    }
}
