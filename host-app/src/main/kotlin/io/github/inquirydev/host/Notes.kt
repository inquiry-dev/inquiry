package io.github.inquirydev.host

import io.github.inquirydev.Inquiry
import kotlinx.serialization.Serializable

@Serializable
data class Note(val date: String, val text: String)

@Serializable
internal data class Search(val from: String, val until: String, val query: String)

class Notes {
    private val notes = mutableListOf(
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
