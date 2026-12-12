package io.github.inquirydev.host

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val screen = MainScope()
    private var taskId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gap = (24 * resources.displayMetrics.density).toInt()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, gap, gap, gap)
        }
        fun label(size: Float, viewId: Int = TextView.NO_ID) = TextView(this).apply {
            id = viewId
            textSize = size
            setPadding(0, gap / 2, 0, 0)
            form.addView(this)
        }

        label(28f).apply {
            text = "Inquiry"
            setTypeface(typeface, Typeface.BOLD)
        }
        label(16f).text = "Search the demo week (Dec 7–13, 2026) or run an offline echo."
        val find = Button(this).apply {
            id = R.id.find_meetings
            text = FIND_MEETINGS
            form.addView(this)
        }
        val instruction = EditText(this).apply {
            id = R.id.instruction
            hint = "Enter an instruction"
            minLines = 2
            form.addView(this)
        }
        val submit = Button(this).apply {
            id = R.id.submit
            text = "Run task"
            form.addView(this)
        }
        val progress = label(14f, R.id.progress)
        val reply = label(20f, R.id.reply)
        val result = label(14f, R.id.result)
        label(22f).text = "Notes"
        label(16f).text = "Add a note or tap one below to edit. Search matches the word “meeting”."
        form.addNoteEditor((application as HostApplication).notes)
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(form)
        })

        val inquiry = (application as HostApplication).inquiry
        fun showTask(id: String) {
            taskId = id
            submit.isEnabled = false
            find.isEnabled = false
            reply.text = ""
            result.text = ""
            progress.text = "Starting…"
            screen.launch {
                val task = inquiry.get(id)
                if (task == null) {
                    progress.text = "Task unavailable"
                    submit.isEnabled = true
                    find.isEnabled = true
                    return@launch
                }
                task.observe().collect { event ->
                    when (event) {
                        is TaskEvent.Snapshot -> {
                            if (event.step > 0) progress.text = "Step ${event.step}"
                            reply.text = event.text
                        }
                        is TaskEvent.Step -> progress.text = "Step ${event.number}"
                        is TaskEvent.Tool -> progress.text = "Step ${event.stepId}"
                        is TaskEvent.TextDelta -> reply.append(event.text)
                        is TaskEvent.Finished -> result.text = summary(event.result)
                    }
                }
                if (task.state.value.isInterrupted) result.text = "Interrupted"
                submit.isEnabled = true
                find.isEnabled = true
            }
        }

        savedInstanceState?.getString("taskId")?.let(::showTask)
        find.setOnClickListener {
            instruction.setText(FIND_MEETINGS)
            submit.performClick()
        }
        submit.setOnClickListener {
            val input = instruction.text.toString().trim()
            if (input.isEmpty()) {
                instruction.error = "Enter an instruction"
                return@setOnClickListener
            }
            showTask(inquiry.submit(TaskRequest(instruction = input, modelClientId = SCRIPTED)).id)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("taskId", taskId)
        super.onSaveInstanceState(outState)
    }

    private fun summary(result: TaskResult): String = when (result) {
        TaskResult.Cancelled -> "Cancelled"
        TaskResult.LimitReached -> "Step limit reached"
        is TaskResult.Completed -> "Completed · ${result.steps} ${if (result.steps == 1) "step" else "steps"} · " +
            "${result.usage.inputTokens} input tokens · ${result.usage.outputTokens} output tokens"
        is TaskResult.Failed -> "Failed · ${result.reason}"
    }

    override fun onDestroy() {
        screen.cancel()
        super.onDestroy()
    }
}
