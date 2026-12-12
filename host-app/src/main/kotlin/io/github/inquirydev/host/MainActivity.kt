package io.github.inquirydev.host

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.UserQuestion
import java.io.IOException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val screen = MainScope()
    private var taskId: String? = null
    private var resumed = false
    private var refreshQuestion: (() -> Unit)? = null

    override fun onResume() {
        super.onResume()
        resumed = true
        (application as HostApplication).inquiry.tools.hostUi.attach(this)
        refreshQuestion?.invoke()
    }

    override fun onPause() {
        resumed = false
        (application as HostApplication).inquiry.tools.hostUi.detach(this)
        refreshQuestion?.invoke()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gap = (24 * resources.displayMetrics.density).toInt()
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gap, gap, gap, gap)
        }
        fun label(size: Float, viewId: Int = TextView.NO_ID) = TextView(this).apply {
            id = viewId
            setTextColor(Color.rgb(30, 47, 66))
            textSize = size
            setPadding(0, gap / 2, 0, 0)
            form.addView(this)
        }

        label(28f).apply {
            text = "Inquiry"
            setTypeface(typeface, Typeface.BOLD)
        }
        val intro = label(16f).apply {
            text = "Search the demo week (Dec 7–13, 2026) or run an offline echo."
        }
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
        val questionDemo = Button(this).apply {
            id = R.id.question_demo
            text = "Run question demo"
            form.addView(this)
        }
        val review = Button(this).apply {
            id = R.id.background_review
            text = "Start background review"
            form.addView(this)
        }
        val reviewHint = label(16f).apply {
            text = "Review meetings while you use other apps. Tap the notification to return."
        }
        val launchers = listOf(intro, find, instruction, submit, questionDemo, review, reviewHint)
        val reviewTitle = label(24f).apply {
            text = "Meeting summary"
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
        }
        val progress = label(14f, R.id.progress).apply {
            setTextColor(Color.rgb(17, 97, 93))
            setTypeface(typeface, Typeface.BOLD)
        }
        val reply = label(20f, R.id.reply)
        val questionLabel = label(18f, R.id.question)
        val answerInput = EditText(this).apply {
            id = R.id.answer
            hint = "Your answer"
            setHintTextColor(Color.rgb(86, 101, 113))
            setTextColor(Color.rgb(30, 47, 66))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(13, 97, 96))
            isSaveEnabled = false
            form.addView(this)
        }
        val sendAnswer = Button(this).apply {
            id = R.id.send_answer
            text = "Send answer"
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(13, 97, 96))
            setTextColor(Color.WHITE)
            form.addView(this)
        }
        val cancel = Button(this).apply {
            id = R.id.cancel_review
            text = "Cancel review"
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(231, 238, 240))
            setTextColor(Color.rgb(30, 47, 66))
            isAllCaps = false
            visibility = View.GONE
            form.addView(this)
        }
        val questionViews = listOf(questionLabel, answerInput, sendAnswer)
        questionViews.forEach { it.visibility = View.GONE }
        val result = label(14f, R.id.result)
        val notes = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                textSize = 22f
                text = "Notes"
                setPadding(0, gap / 2, 0, 0)
            })
            addView(TextView(context).apply {
                textSize = 16f
                text = "Add a note or tap one below to edit. Search matches the word “meeting”."
            })
            addNoteEditor((application as HostApplication).notes)
            form.addView(this)
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(form)
        })

        val host = application as HostApplication
        val inquiry = host.inquiry
        fun enableSubmission(enabled: Boolean) {
            submit.isEnabled = enabled
            find.isEnabled = enabled
            questionDemo.isEnabled = enabled
            review.isEnabled = enabled
        }

        fun showTask(id: String) {
            if (taskId == id) return
            taskId = id
            enableSubmission(false)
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
                var showingQuestionId: String? = null
                fun renderQuestion(question: UserQuestion?) {
                    if (showingQuestionId != question?.id) {
                        answerInput.text.clear()
                        answerInput.error = null
                    }
                    showingQuestionId = question?.id
                    questionLabel.text = question?.prompt.takeIf { resumed }.orEmpty()
                    questionViews.forEach { it.visibility = if (resumed && question != null) View.VISIBLE else View.GONE }
                    if (question == null || !resumed) {
                        sendAnswer.setOnClickListener(null)
                        return
                    }
                    progress.text = if (host.review.value is Review.Running) {
                        "Paused · Add a title to continue"
                    } else "Waiting for answer"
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
                refreshQuestion = { renderQuestion(task.state.value.pendingQuestion) }
                task.observe().collect { event ->
                    when (event) {
                        is TaskEvent.Snapshot -> {
                            if (event.step > 0) progress.text = "Step ${event.step}"
                            reply.text = event.text
                            renderQuestion(event.pendingQuestion)
                        }
                        is TaskEvent.Step -> progress.text = "Step ${event.number}"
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
                            result.text = summary(event.result)
                        }
                    }
                }
                if (task.state.value.isInterrupted) result.text = "Interrupted"
                refreshQuestion = null
                enableSubmission(true)
            }
        }

        val active = (host.review.value as? Review.Running)?.id
        (active ?: savedInstanceState?.getString("taskId"))?.let(::showTask)
        screen.launch {
            host.review.collect { reviewState ->
                val busy = reviewState == Review.Starting || reviewState is Review.Running
                reviewTitle.visibility = if (busy) View.VISIBLE else View.GONE
                notes.visibility = if (busy) View.GONE else View.VISIBLE
                cancel.visibility = if (reviewState is Review.Running) View.VISIBLE else View.GONE
                cancel.setOnClickListener(null)
                launchers.forEach { it.visibility = if (busy) View.GONE else View.VISIBLE }
                when (reviewState) {
                    Review.Starting -> progress.text = "Starting review…"
                    is Review.Running -> {
                        showTask(reviewState.id)
                        cancel.setOnClickListener { screen.launch { inquiry.cancel(reviewState.id) } }
                    }
                    Review.Blocked -> progress.text = "Android blocked the review. Try again while Inquiry is open."
                    Review.Idle -> Unit
                }
            }
        }
        review.setOnClickListener {
            if (!resumed || isFinishing || host.review.value is Review.Running || host.review.value == Review.Starting) {
                return@setOnClickListener
            }
            val notifications = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                progress.text = "Allow notifications, then tap Start background review again."
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                return@setOnClickListener
            }
            if (!notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannel(REVIEW_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
            ) {
                progress.text = "Turn on Note reviews in Inquiry’s notification settings and try again."
                return@setOnClickListener
            }
            host.review.value = Review.Starting
            try {
                if (startForegroundService(Intent(this, ReviewService::class.java)) == null) {
                    host.review.value = Review.Blocked
                }
            } catch (_: RuntimeException) {
                host.review.value = Review.Blocked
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
