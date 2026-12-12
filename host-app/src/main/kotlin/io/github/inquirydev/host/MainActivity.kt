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
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.UserQuestion
import io.github.inquirydev.showApprovals
import java.io.IOException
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
        val questionDemo = Button(this).apply {
            id = R.id.question_demo
            text = "Run question demo"
            form.addView(this)
        }
        val previous = label(16f, R.id.previous_reply).apply { visibility = View.GONE }
        val approvalDemo = Button(this).apply {
            id = R.id.approval_demo
            text = "Edit the December 10 note"
            form.addView(this)
        }
        val forgetEdit = Button(this).apply {
            id = R.id.forget_edit
            text = "Forget saved note approval"
            visibility = View.GONE
            form.addView(this)
        }
        val progress = label(14f, R.id.progress)
        val reply = label(20f, R.id.reply)
        val questionLabel = label(18f, R.id.question)
        val answerInput = EditText(this).apply {
            id = R.id.answer
            hint = "Your answer"
            isSaveEnabled = false
            form.addView(this)
        }
        val sendAnswer = Button(this).apply {
            id = R.id.send_answer
            text = "Send answer"
            form.addView(this)
        }
        val questionViews = listOf(questionLabel, answerInput, sendAnswer)
        questionViews.forEach { it.visibility = View.GONE }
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
        val refreshNotes = form.addNoteEditor((application as HostApplication).notes)
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(form)
        })

        val inquiry = (application as HostApplication).inquiry
        fun refreshApproval() {
            screen.launch {
                try {
                    val grant = inquiry.authorizations.list().firstOrNull { it.toolName == "edit_note" && it.taskId == null }
                    forgetEdit.visibility = if (grant == null) View.GONE else View.VISIBLE
                    forgetEdit.setOnClickListener {
                        if (grant != null) screen.launch {
                            try {
                                inquiry.authorizations.revoke(grant.id)
                                refreshApproval()
                            } catch (_: IOException) {
                                progress.text = "Could not forget the saved approval"
                            }
                        }
                    }
                } catch (_: IOException) {
                    progress.text = "Could not read saved approvals"
                }
            }
        }
        refreshApproval()

        fun enableSubmission(enabled: Boolean) {
            submit.isEnabled = enabled
            find.isEnabled = enabled
            summarize.isEnabled = enabled
            questionDemo.isEnabled = enabled
            approvalDemo.isEnabled = enabled
        }
        fun showTask(id: String) {
            taskId = id
            enableSubmission(false)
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
                    enableSubmission(true)
                    return@launch
                }
                launch { task.showApprovals(this@MainActivity) }
                var showingQuestionId: String? = null
                fun renderQuestion(question: UserQuestion?) {
                    if (showingQuestionId != question?.id) {
                        answerInput.text.clear()
                        answerInput.error = null
                    }
                    showingQuestionId = question?.id
                    questionLabel.text = question?.prompt.orEmpty()
                    questionViews.forEach { it.visibility = if (question == null) View.GONE else View.VISIBLE }
                    if (question == null) {
                        sendAnswer.setOnClickListener(null)
                        return
                    }
                    progress.text = "Waiting for answer"
                    val canAnswer = !task.state.value.isInterrupted
                    answerInput.isEnabled = canAnswer
                    sendAnswer.isEnabled = canAnswer
                    sendAnswer.setOnClickListener {
                        val answer = answerInput.text.toString().trim()
                        if (answer.isEmpty()) {
                            answerInput.error = "Enter an answer"
                            return@setOnClickListener
                        }
                        sendAnswer.isEnabled = false
                        screen.launch {
                            try {
                                if (task.answer(question.id, answer) == AnswerResult.NoLongerPending) {
                                    renderQuestion(task.state.value.pendingQuestion?.takeUnless { it.id == question.id })
                                }
                            } catch (_: IOException) {
                                if (showingQuestionId == question.id) {
                                    answerInput.error = "Could not save the answer"
                                    sendAnswer.isEnabled = true
                                }
                            }
                        }
                    }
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
                            renderQuestion(event.pendingQuestion)
                            if (event.pendingApproval != null) progress.text = "Waiting for approval"
                        }
                        is TaskEvent.Step -> progress.text = "Step ${event.number}"
                        is TaskEvent.ApprovalRequested -> progress.text = "Waiting for approval"
                        is TaskEvent.QuestionAsked -> renderQuestion(event.question)
                        is TaskEvent.QuestionAnswered -> {
                            renderQuestion(null)
                            progress.text = "Step ${event.stepId}"
                        }
                        is TaskEvent.Tool -> progress.text = "Step ${event.stepId}"
                        is TaskEvent.TextDelta -> reply.append(event.text)
                        is TaskEvent.Finished -> {
                            renderQuestion(null)
                            if (event.stepId > 0) progress.text = "Step ${event.stepId}"
                            if (event.result is TaskResult.Completed &&
                                task.instruction.equals(SUMMARIZE_MEETINGS, ignoreCase = true)
                            ) {
                                follow.visibility = View.VISIBLE
                                follow.isEnabled = true
                            }
                            refreshNotes()
                            refreshApproval()
                            result.text = summary(event.result)
                        }
                    }
                }
                if (task.state.value.isInterrupted) result.text = "Interrupted"
                enableSubmission(true)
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
            enableSubmission(false)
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
                if (outcome !is FollowUpResult.Started) enableSubmission(true)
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
        approvalDemo.setOnClickListener {
            showTask(inquiry.submit(TaskRequest("Toggle the pickup time on the December 10 note", EDIT_DEMO)).id)
        }
        questionDemo.setOnClickListener {
            showTask(inquiry.submit(TaskRequest(QUESTION_DEMO_INSTRUCTION, SCRIPTED_QUESTION)).id)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("taskId", taskId)
        super.onSaveInstanceState(outState)
    }

    private fun summary(result: TaskResult): String = when (result) {
        TaskResult.LimitReached -> "Task limit reached"
        is TaskResult.Completed -> "Completed · ${result.steps} ${if (result.steps == 1) "step" else "steps"} · " +
            "${result.usage.inputTokens} input tokens · ${result.usage.outputTokens} output tokens"
        is TaskResult.Failed -> "Failed · ${result.reason}"
        TaskResult.Cancelled -> "Cancelled"
    }

    override fun onDestroy() {
        screen.cancel()
        super.onDestroy()
    }
}
