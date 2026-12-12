package io.github.inquirydev.host

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.FollowUpResult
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
        label(16f).text = "Search or summarize the demo week (Dec 7–13, 2026), or run an offline echo."
        val find = Button(this).apply {
            id = R.id.find_meetings
            text = FIND_MEETINGS
            form.addView(this)
        }
        val summarize = Button(this).apply {
            id = R.id.summarize_meetings
            text = SUMMARIZE_MEETINGS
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
        val previous = label(16f, R.id.previous_reply).apply { visibility = View.GONE }
        val progress = label(14f, R.id.progress)
        val reply = label(20f, R.id.reply)
        val result = label(14f, R.id.result)
        val follow = Button(this).apply {
            id = R.id.follow_up
            text = LAST_MEETING
            visibility = View.GONE
            isEnabled = false
            form.addView(this)
        }
        label(22f).text = "Notes"
        label(16f).text = "Add a note or tap one below to edit. Search matches the word “meeting”."
        form.addNoteEditor((application as HostApplication).notes)
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(form)
        })

        val inquiry = (application as HostApplication).inquiry
        fun allowSubmission(allow: Boolean) {
            submit.isEnabled = allow
            find.isEnabled = allow
            summarize.isEnabled = allow
        }
        fun showTask(id: String) {
            taskId = id
            allowSubmission(false)
            follow.visibility = View.GONE
            follow.isEnabled = false
            previous.visibility = View.GONE
            reply.text = ""
            result.text = ""
            progress.text = "Starting…"
            screen.launch {
                val task = inquiry.get(id)
                if (task == null) {
                    progress.text = "Task unavailable"
                    allowSubmission(true)
                    return@launch
                }
                task.previousTaskId?.let { parent ->
                    val summary = inquiry.record(parent)?.result as? TaskResult.Completed
                    previous.text = summary?.text
                    previous.visibility = View.VISIBLE
                    instruction.setText(task.instruction)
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
                        is TaskEvent.Finished -> {
                            if (event.result is TaskResult.Completed &&
                                task.instruction.equals(SUMMARIZE_MEETINGS, ignoreCase = true)
                            ) {
                                follow.visibility = View.VISIBLE
                                follow.isEnabled = true
                            }
                            result.text = summary(event.result)
                        }
                    }
                }
                if (task.state.value.isInterrupted) result.text = "Interrupted"
                allowSubmission(true)
            }
        }

        savedInstanceState?.getString("taskId")?.let(::showTask)
        summarize.setOnClickListener {
            instruction.setText(SUMMARIZE_MEETINGS)
            submit.performClick()
        }
        follow.setOnClickListener {
            val parent = taskId ?: return@setOnClickListener
            follow.isEnabled = false
            allowSubmission(false)
            result.text = ""
            screen.launch {
                val request = TaskRequest(LAST_MEETING, SCRIPTED, disabledHostTools = setOf("search_notes"))
                val outcome = inquiry.followUp(parent, request)
                when (outcome) {
                    is FollowUpResult.Started -> showTask(outcome.task.id)
                    is FollowUpResult.NotLatest -> result.text = "Already continued. Latest Task ${outcome.latestTaskId}"
                    FollowUpResult.Unfinished -> result.text = "Wait for this Task to finish."
                    FollowUpResult.Unavailable -> result.text = "Task unavailable"
                }
                if (outcome !is FollowUpResult.Started) allowSubmission(true)
            }
        }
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
