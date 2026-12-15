package io.github.inquirydev

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow

/** Android result relay. Each launch belongs to one live request, including across Activity recreation. */
internal class DocumentPickerActivity : Activity() {
    private var pending: PendingDocumentPicker? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent.getStringExtra(DocumentPickerRequest)
        pending = request?.let { PendingDocumentPicker.find(it) }
        val owner = pending
        if (owner == null) finish() else owner.receiver = this
    }

    override fun onResume() {
        super.onResume()
        val request = pending ?: return
        resumed = true
        if (PendingDocumentPicker.find(request.id) !== request || request.receiver !== this) {
            finish()
        } else {
            request.activity.value = this
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        pending?.let { request ->
            request.activity.compareAndSet(this, null)
            if (request.receiver === this) {
                request.receiver = null
                if (!isChangingConfigurations) request.result.complete(PickerReply(RESULT_FIRST_USER, null))
            }
        }
        super.onDestroy()
    }

    fun canDispatch(): Boolean = resumed && !isFinishing && !isDestroyed

    @Suppress("DEPRECATION")
    fun dispatch(intent: Intent) {
        val request = checkNotNull(pending)
        check(!request.dispatched && request.receiver === this)
        startActivityForResult(intent, PickerResult)
        request.dispatched = true
    }

    @Deprecated("Framework callback", level = DeprecationLevel.HIDDEN)
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PickerResult) return
        val request = pending ?: return
        if (request.dispatched && request.receiver === this && PendingDocumentPicker.find(request.id) === request) {
            request.result.complete(PickerReply(resultCode, data))
        }
    }

    internal companion object {
        const val DocumentPickerRequest = "io.github.inquirydev.DOCUMENT_PICKER_REQUEST"
        private const val PickerResult = 1
    }
}

internal class PendingDocumentPicker(val id: String) : AutoCloseable {
    val activity = MutableStateFlow<DocumentPickerActivity?>(null)
    val result = CompletableDeferred<PickerReply>()
    var receiver: DocumentPickerActivity? = null
    var dispatched = false

    init {
        check(active.put(id, this) == null)
    }

    override fun close() {
        active.remove(id)
        receiver?.finish()
    }

    companion object {
        // Created, consumed, and removed on Main. No Activity result is restored into a new process.
        private val active = mutableMapOf<String, PendingDocumentPicker>()

        fun find(id: String): PendingDocumentPicker? = active[id]
    }
}

internal data class PickerReply(val code: Int, val data: Intent?)
