package io.github.inquirydev.host

import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import java.time.LocalDate
import java.time.format.DateTimeParseException

internal fun LinearLayout.addNoteEditor(notes: Notes): () -> Unit {
    val date = EditText(context).apply {
        id = R.id.note_date
        hint = "Date (YYYY-MM-DD)"
        setText("2026-12-09")
    }
    val body = EditText(context).apply {
        id = R.id.note_text
        hint = "Write a note"
        minLines = 2
    }
    val save = Button(context).apply {
        id = R.id.save_note
        text = "Save note"
    }
    val list = LinearLayout(context).apply {
        id = R.id.notes
        orientation = LinearLayout.VERTICAL
    }
    addView(date)
    addView(body)
    addView(save)
    addView(list)

    var editing: Int? = null
    fun showNotes() {
        list.removeAllViews()
        notes.all().forEachIndexed { index, note ->
            list.addView(Button(context).apply {
                isAllCaps = false
                text = "${note.date} · ${note.text}"
                setOnClickListener {
                    editing = index
                    date.setText(note.date)
                    body.setText(note.text)
                    body.requestFocus()
                    save.text = "Update note"
                }
            })
        }
    }

    save.setOnClickListener {
        val day = try {
            LocalDate.parse(date.text.toString().trim())
        } catch (_: DateTimeParseException) {
            date.error = "Use YYYY-MM-DD"
            return@setOnClickListener
        }
        val text = body.text.toString().trim()
        if (text.isEmpty()) {
            body.error = "Enter note text"
            return@setOnClickListener
        }
        notes.save(editing, Note(day.toString(), text))
        editing = null
        save.text = "Save note"
        body.text.clear()
        showNotes()
    }
    showNotes()
    return ::showNotes
}
