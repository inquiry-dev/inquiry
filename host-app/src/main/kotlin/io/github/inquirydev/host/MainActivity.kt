package io.github.inquirydev.host

import android.app.Activity
import android.app.AlertDialog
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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.UserQuestion
import io.github.inquirydev.showApprovals
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {
    private val screen = MainScope()
    private var taskId: String? = null
    private var resumed = false
    private var refreshQuestion: (() -> Unit)? = null
    private var browseSavedTasks: (() -> Unit)? = null
    private var taskObservation: Job? = null
    private var openReview: ((Intent) -> Unit)? = null
    private var inspectInHost: ((String) -> Unit)? = null
    private var refreshSavedApproval: (() -> Unit)? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val inspected = intent.getStringExtra(INSPECTOR_TASK_ID)
        when {
            intent.action == OPEN_SAVED_TASKS -> browseSavedTasks?.invoke()
            inspected != null -> inspectInHost?.invoke(inspected)
            else -> openReview?.invoke(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        (application as HostApplication).inquiry.tools.hostUi.attach(this)
        refreshQuestion?.invoke()
        refreshSavedApproval?.invoke()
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
            text = "Search or summarize the demo week (Dec 7–13, 2026), or run an offline echo."
        }
        // Explicit per-Task model choice; captured at submit and locked into that TaskRequest.
        val modelOptions = listOf(
            "Scripted" to ComparisonModelKind.SCRIPTED,
            "Live (OpenAI-compatible)" to ComparisonModelKind.LIVE_OPENAI,
            "Live (Anthropic)" to ComparisonModelKind.LIVE_ANTHROPIC,
        )
        val modelSelection = Spinner(this).apply {
            id = R.id.model_selection
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modelOptions.map { it.first })
            form.addView(this)
        }
        val modelAvailability = label(14f, R.id.model_availability)
        val host = application as HostApplication
        fun selectedModel(): LockedModelSelection =
            LiveModelRegistry.selection(modelOptions[modelSelection.selectedItemPosition.coerceAtLeast(0)].second)
        fun unavailableReason(selection: LockedModelSelection): String? =
            LiveModelRegistry.unavailableReason(selection) ?: if (selection.modelClientId !in host.modelClientIds) {
                "Live configuration unavailable. Register it before the Host starts."
            } else null
        fun refreshModelAvailability() {
            val selection = selectedModel()
            modelAvailability.text = unavailableReason(selection)
                ?: "Selected model: ${selection.modelId ?: selection.modelClientId} (locked for the next Task)"
        }
        modelSelection.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refreshModelAvailability()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        refreshModelAvailability()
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
        val export = if (PdfDemo.enabled) Button(this).apply {
            id = R.id.create_weekly_pdf
            text = CREATE_WEEKLY_PDF
            visibility = View.GONE
            form.addView(this)
        } else null
        val trackingRequest = OrderTrackingDemo.request()
        val trackOrder = trackingRequest?.let { request ->
            Button(this).apply {
                text = request.instruction
                form.addView(this)
            }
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
        val review = Button(this).apply {
            id = R.id.background_review
            text = "Start background review"
            form.addView(this)
        }
        val reviewHint = label(16f).apply {
            text = "Review meetings while you use other apps. Tap the notification to return."
        }
        val recoveryDemo = Button(this).apply {
            text = "Start process recovery demo"
            form.addView(this)
        }
        val savedTasks = Button(this).apply {
            text = "Review saved tasks"
            form.addView(this)
        }
        val shareSample = if (ShareDemo.enabled) Button(this).apply {
            text = "Share a sample PDF"
            form.addView(this)
        } else null
        val launchers = listOfNotNull(
            intro, find, summarize, trackOrder, instruction, submit, questionDemo, approvalDemo,
            review, reviewHint, recoveryDemo, savedTasks, shareSample,
        )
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
        val resumeTask = Button(this).apply {
            text = "Resume task"
            visibility = View.GONE
            form.addView(this)
        }
        val recoveryCount = label(14f).apply { visibility = View.GONE }
        val follow = Button(this).apply {
            id = R.id.follow_up
            text = LAST_MEETING
            visibility = View.GONE
            isEnabled = false
            form.addView(this)
        }
        lateinit var refreshNotes: () -> Unit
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
            refreshNotes = addNoteEditor((application as HostApplication).notes)
            form.addView(this)
        }
        val offlineReview = Button(this).apply {
            id = R.id.offline_review
            text = "Try offline recovery"
            form.addView(this)
        }
        val restoreNetwork = Button(this).apply {
            id = R.id.restore_network
            text = "Restore simulated connection"
            visibility = View.GONE
            form.addView(this)
        }
        val resumeReview = Button(this).apply {
            id = R.id.resume_review
            text = "Resume offline review"
            visibility = View.GONE
            form.addView(this)
        }
        val inspector = Button(this).apply {
            text = "Task Inspector"
            isAllCaps = false
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TaskInspectorActivity::class.java).apply {
                    putExtra(INSPECTOR_TASK_ID, taskId)
                })
            }
            form.addView(this)
        }
        val failureScenarios = Button(this).apply {
            text = DeveloperMenu.menuTitle()
            isAllCaps = false
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            form.addView(this)
        }
        val resetScenarios = Button(this).apply {
            text = DeveloperMenu.resetTitle()
            isAllCaps = false
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            form.addView(this)
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(form)
        })

        val inquiry = host.inquiry
        screen.launch { host.recovery.count.collect { recoveryCount.text = "Demo counter: $it" } }
        fun refreshApproval() {
            screen.launch {
                try {
                    val grant = inquiry.authorizations.list().firstOrNull { it.toolName == "edit_note" && it.taskId == null }
                    val reviewing = host.review.value.let { it == Review.Starting || it is Review.Running }
                    forgetEdit.visibility = if (grant == null || reviewing) View.GONE else View.VISIBLE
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
        refreshSavedApproval = ::refreshApproval

        fun enableSubmission(enabled: Boolean) {
            submit.isEnabled = enabled
            trackOrder?.isEnabled = enabled
            find.isEnabled = enabled
            summarize.isEnabled = enabled
            questionDemo.isEnabled = enabled
            approvalDemo.isEnabled = enabled
            review.isEnabled = enabled
            recoveryDemo.isEnabled = enabled
            offlineReview.isEnabled = enabled
            shareSample?.isEnabled = enabled
            failureScenarios.isEnabled = enabled
            resetScenarios.isEnabled = enabled
            modelSelection.isEnabled = enabled
        }
        // A menu-launched network wait has no ReviewService state.
        var waitingForNetwork = false
        fun renderRestoreControl() {
            val review = host.review.value
            val controlled = review is Review.Running && review.controlledNetwork
            restoreNetwork.visibility = if (controlled || waitingForNetwork) View.VISIBLE else View.GONE
        }
        fun showTask(id: String) {
            if (taskId == id && taskObservation?.isActive == true) return
            taskObservation?.cancel()
            waitingForNetwork = false
            renderRestoreControl()
            refreshQuestion = null
            taskId = id
            resumeTask.visibility = View.GONE
            recoveryCount.visibility = View.GONE
            questionViews.forEach { it.visibility = View.GONE }
            enableSubmission(false)
            follow.visibility = View.GONE
            follow.isEnabled = false
            export?.visibility = View.GONE
            previous.visibility = View.GONE
            reply.text = ""
            result.text = ""
            progress.text = "Starting…"
            taskObservation = screen.launch {
                val task = inquiry.get(id)
                if (task == null) {
                    progress.text = "Task unavailable"
                    enableSubmission(true)
                    return@launch
                }
                recoveryCount.visibility = if (task.instruction == RECOVERY_INSTRUCTION) View.VISIBLE else View.GONE
                launch { task.showApprovals(this@MainActivity) }
                var showingQuestionId: String? = null
                fun renderQuestion(pending: UserQuestion?) {
                    val state = task.state.value
                    val question = pending?.takeIf {
                        state.pendingQuestion?.id == it.id && state.pendingHostUi?.kind != HostUiKind.UiOperationQuestion
                    }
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
                task.previousTaskId?.let { parent ->
                    val summary = inquiry.record(parent)?.result as? TaskResult.Completed
                    previous.text = summary?.text
                    previous.visibility = View.VISIBLE
                    instruction.setText(task.instruction)
                }

                refreshQuestion = { renderQuestion(task.state.value.pendingQuestion) }
                task.observe().collect { event ->
                    val state = task.state.value
                    waitingForNetwork = state.pendingNetworkWait != null && !state.isInterrupted && !host.reviewOnline.value
                    renderRestoreControl()
                    when (event) {
                        is TaskEvent.Snapshot -> {
                            if (task.state.value.isQueued) {
                                progress.text = "Queued"
                            } else if (event.step > 0) {
                                progress.text = "Step ${event.step}"
                            }
                            reply.text = event.text
                            renderQuestion(event.pendingQuestion)
                            if (event.pendingApproval != null) progress.text = "Waiting for approval"
                            if (event.pendingNetworkWait != null) progress.text = "Waiting for a connection"
                            if (event.pauseReason == TaskPauseReason.NetworkTimeout) {
                                progress.text = "Review paused while offline"
                                enableSubmission(true)
                            }
                        }
                        is TaskEvent.NetworkWaiting -> progress.text = "Waiting for a connection"
                        is TaskEvent.NetworkRestored -> progress.text = "Connection restored"
                        is TaskEvent.Paused -> {
                            progress.text = "Review paused while offline"
                            enableSubmission(true)
                        }
                        is TaskEvent.Resumed -> {
                            progress.text = "Resuming review…"
                            enableSubmission(false)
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
                                export?.visibility = View.VISIBLE
                            }
                            refreshNotes()
                            refreshApproval()
                            val files = (event.result as? TaskResult.Completed)?.fileIds.orEmpty()
                            result.text = if (task.instruction == CREATE_WEEKLY_PDF && files.isNotEmpty()) {
                                summary(event.result) + "\nFile ID: " + files.single()
                            } else summary(event.result)
                        }
                    }
                }
                if (task.state.value.isInterrupted && task.state.value.pauseReason == null) {
                    val state = task.state.value
                    val unknown = state.steps.flatMap { it.exchanges }.filter { it.result.interrupted }
                    result.text = buildString {
                        append(if (state.isQueued) "Saved in queue" else "Interrupted")
                        unknown.forEach { append("\n${it.call.name}: Interrupted, outcome unknown") }
                    }
                    resumeTask.visibility = View.VISIBLE
                    resumeTask.setOnClickListener {
                        resumeTask.isEnabled = false
                        screen.launch {
                            try {
                                inquiry.resume(id)
                                taskId = null
                                showTask(id)
                                host.refreshRecoveryNotice()
                            } catch (_: IOException) {
                                result.text = "Could not save the task for resume. Try again."
                            } finally {
                                resumeTask.isEnabled = true
                            }
                        }
                    }
                }
                refreshQuestion = null
                enableSubmission(true)
            }
        }

        resetScenarios.setOnClickListener {
            screen.launch {
                withContext(Dispatchers.IO) { DeveloperMenu.reset(host) }
                progress.text = DeveloperMenu.resetDoneText()
                refreshNotes()
            }
        }
        failureScenarios.setOnClickListener {
            val options = DeveloperMenu.choices(host)
            AlertDialog.Builder(this@MainActivity)
                .setTitle(DeveloperMenu.menuTitle())
                .setItems(options.map { it.title }.toTypedArray()) { _, index ->
                    val scenario = options[index]
                    val launched = runCatching { DeveloperMenu.launch(host, scenario.title) }.getOrElse {
                        progress.text = it.message ?: "Scenario unavailable in this Host build"
                        return@setItems
                    }
                    if (launched != null) {
                        progress.text = scenario.guidance
                        showTask(launched.id)
                    } else {
                        progress.text = scenario.guidance
                        runCatching {
                            startActivity(
                                Intent().setClassName(
                                    packageName,
                                    "io.github.inquirydev.host.LogisticsObservationActivity",
                                ),
                            )
                        }
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }
        val active = when (val reviewState = host.review.value) {
            is Review.Running -> reviewState.id
            is Review.Paused -> reviewState.id
            else -> null
        }
        inspectInHost = ::showTask
        val inspected = intent.getStringExtra(INSPECTOR_TASK_ID)
        val restored = savedInstanceState?.getString("taskId")
        (if (inspected != null) restored ?: inspected else active ?: restored ?: host.lastPdfTaskId)?.let(::showTask)
        fun selectSavedTask() {
            screen.launch {
                val saved = inquiry.awaitingResume()
                if (saved.isEmpty()) {
                    AlertDialog.Builder(this@MainActivity).setMessage("No saved tasks awaiting resume.")
                        .setPositiveButton("OK", null).show()
                } else {
                    AlertDialog.Builder(this@MainActivity).setTitle("Saved tasks")
                        .setItems(saved.map { it.request.instruction }.toTypedArray()) { _, index ->
                            showTask(saved[index].id)
                        }.setNegativeButton("Close", null).show()
                }
            }
        }
        browseSavedTasks = ::selectSavedTask
        savedTasks.setOnClickListener { selectSavedTask() }
        if (intent.action == OPEN_SAVED_TASKS && savedInstanceState == null) selectSavedTask()
        recoveryDemo.setOnClickListener {
            showTask(inquiry.submit(TaskRequest(RECOVERY_INSTRUCTION, RECOVERY)).id)
        }
        trackOrder?.setOnClickListener {
            showTask(inquiry.submit(requireNotNull(trackingRequest)).id)
        }
        shareSample?.setOnClickListener {
            showTask(inquiry.submit(TaskRequest("Share the sample PDF", SHARE_DEMO_MODEL)).id)
        }
        fun restorePausedReview(id: String? = null) {
            if (host.review.value != Review.Idle) return
            screen.launch {
                val candidates = withContext(Dispatchers.IO) {
                    if (id == null) inquiry.unfinished() else listOfNotNull(inquiry.record(id))
                }
                val paused = candidates.firstOrNull {
                    it.pauseReason == TaskPauseReason.NetworkTimeout && it.request.modelClientId == NETWORK_REVIEW
                } ?: return@launch
                if (host.review.value == Review.Idle) {
                    host.review.value = Review.Paused(paused.id)
                    showTask(paused.id)
                }
            }
        }
        openReview = { open -> open.getStringExtra(REVIEW_TASK_ID)?.let { restorePausedReview(it) } }
        openReview?.invoke(intent)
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
                val parentModel = inquiry.record(parent)?.request?.modelClientId
                if (parentModel == null || parentModel !in host.modelClientIds) {
                    result.text = "The original Task or its model is unavailable."
                    enableSubmission(true)
                    return@launch
                }
                val request = TaskRequest(LAST_MEETING, parentModel, disabledHostTools = setOf("search_notes"))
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
        screen.launch {
            host.review.collect { reviewState ->
                val busy = reviewState == Review.Starting || reviewState is Review.Running
                reviewTitle.visibility = if (busy) View.VISIBLE else View.GONE
                notes.visibility = if (busy) View.GONE else View.VISIBLE
                val showInspector = !busy || reviewState is Review.Running &&
                    (reviewState.controlledNetwork || reviewState.pdf)
                inspector.visibility = if (showInspector) View.VISIBLE else View.GONE
                if (busy) forgetEdit.visibility = View.GONE else refreshApproval()
                cancel.visibility = if (reviewState is Review.Running || reviewState is Review.Paused) View.VISIBLE else View.GONE
                cancel.setOnClickListener(null)
                launchers.forEach { it.visibility = if (busy) View.GONE else View.VISIBLE }
                offlineReview.visibility = if (busy || reviewState is Review.Paused) View.GONE else View.VISIBLE
                renderRestoreControl()
                resumeReview.visibility = if (reviewState is Review.Paused) View.VISIBLE else View.GONE
                export?.isEnabled = !busy
                when (reviewState) {
                    Review.Starting -> progress.text = "Starting review…"
                    is Review.Running -> {
                        reviewTitle.text = if (reviewState.pdf) CREATE_WEEKLY_PDF else "Meeting summary"
                        cancel.text = if (reviewState.pdf) "Cancel PDF" else "Cancel review"
                        if (intent.getStringExtra(INSPECTOR_TASK_ID) == null) showTask(reviewState.id)
                        cancel.setOnClickListener { screen.launch { inquiry.cancel(reviewState.id) } }
                    }
                    is Review.Paused -> {
                        cancel.text = "Cancel review"
                        if (intent.getStringExtra(INSPECTOR_TASK_ID) == null) showTask(reviewState.id)
                        cancel.setOnClickListener {
                            screen.launch {
                                if (inquiry.cancel(reviewState.id)) {
                                    getSystemService(NotificationManager::class.java).cancel(PAUSED_NOTICE)
                                    host.review.value = Review.Idle
                                    result.text = "Cancelled"
                                }
                            }
                        }
                    }
                    Review.Blocked -> progress.text = "Android blocked the review. Try again while Inquiry is open."
                    Review.SummaryUnavailable -> progress.text = "This summary was already continued or is unavailable."
                    Review.Idle -> restorePausedReview()
                }
            }
        }
        fun startReview(serviceIntent: Intent) {
            if (!resumed || isFinishing || host.review.value is Review.Running || host.review.value == Review.Starting) {
                return
            }
            val notifications = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                val action = if (!serviceIntent.hasExtra(PDF_SUMMARY_TASK)) "Start background review" else CREATE_WEEKLY_PDF
                progress.text = "Allow notifications, then tap $action again."
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                return
            }
            if (!notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannel(REVIEW_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
            ) {
                progress.text = "Turn on Note reviews in Inquiry’s notification settings and try again."
                return
            }
            intent.removeExtra(INSPECTOR_TASK_ID)
            host.review.value = Review.Starting
            try {
                if (startForegroundService(serviceIntent) == null) {
                    host.review.value = Review.Blocked
                }
            } catch (_: RuntimeException) {
                host.review.value = Review.Blocked
            }
        }
        review.setOnClickListener { startReview(Intent(this, ReviewService::class.java)) }
        offlineReview.setOnClickListener {
            startReview(Intent(this, ReviewService::class.java).setAction(OFFLINE_REVIEW_ACTION))
        }
        restoreNetwork.setOnClickListener { host.reviewOnline.value = true }
        resumeReview.setOnClickListener {
            val paused = host.review.value as? Review.Paused ?: return@setOnClickListener
            host.reviewOnline.value = true
            startReview(Intent(this, ReviewService::class.java).putExtra(REVIEW_TASK_ID, paused.id))
        }
        export?.setOnClickListener {
            taskId?.let { parent ->
                startReview(Intent(this, ReviewService::class.java).putExtra(PDF_SUMMARY_TASK, parent))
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
            val locked = selectedModel()
            val unavailable = unavailableReason(locked)
            if (unavailable != null) {
                progress.text = unavailable
                return@setOnClickListener
            }
            showTask(inquiry.submit(TaskRequest(instruction = input, modelClientId = locked.modelClientId)).id)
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

private const val RECOVERY_INSTRUCTION = "Test recovery after a counter update"
