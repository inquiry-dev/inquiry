package io.github.inquirydev

import android.content.Intent
import android.net.Uri
import java.net.URI
import java.util.Collections

/** A request to open a screen in a Target App. The SDK chooses and pins the receiving Activity. */
class ActivityRequest(
    val action: Action,
    val uri: Uri? = null,
    val mimeType: String? = null,
    extras: Map<String, Extra> = emptyMap(),
) {
    enum class Action(internal val intentAction: String) {
        View(Intent.ACTION_VIEW),
        Send(Intent.ACTION_SEND),
        SendTo(Intent.ACTION_SENDTO),
        Dial(Intent.ACTION_DIAL),
    }

    sealed interface Extra {
        data class Text(val value: String) : Extra
        data class Integer(val value: Int) : Extra
        data class LongInteger(val value: Long) : Extra
        data class Decimal(val value: Double) : Extra
        data class BooleanValue(val value: Boolean) : Extra
    }

    val extras: Map<String, Extra> = Collections.unmodifiableMap(extras.toMap())

    init {
        val address = uri?.let { URI.create(it.toString()) }
        val scheme = address?.scheme
        require(when (action) {
            Action.View -> address == null || (
                scheme != null && scheme == scheme.lowercase() && scheme !in localOrIntentSchemes &&
                    address.host != null && address.rawUserInfo == null
                )
            Action.Send -> address == null
            Action.SendTo -> scheme == "mailto" || scheme == "smsto"
            Action.Dial -> scheme == "tel"
        }) { "URI is not supported for this Activity action" }
        require(mimeType == null || mimePattern.matches(mimeType)) { "Invalid MIME type" }
        require(this.extras.keys.all { extraKey.matches(it) && it != Intent.EXTRA_STREAM }) {
            "Invalid Activity extra key"
        }
        require(this.extras.values.none { it is Extra.Decimal && !it.value.isFinite() }) {
            "Activity extra values must be finite"
        }
    }

    internal fun intent() = Intent(action.intentAction).apply {
        setDataAndType(uri, mimeType)
        if (this@ActivityRequest.action == Action.View && uri != null) addCategory(Intent.CATEGORY_BROWSABLE)
        for ((key, extra) in this@ActivityRequest.extras) {
            when (extra) {
                is Extra.Text -> putExtra(key, extra.value)
                is Extra.Integer -> putExtra(key, extra.value)
                is Extra.LongInteger -> putExtra(key, extra.value)
                is Extra.Decimal -> putExtra(key, extra.value)
                is Extra.BooleanValue -> putExtra(key, extra.value)
            }
        }
    }

    internal fun fields(): List<Pair<String, String>> = buildList {
        add("Activity action" to action.intentAction)
        uri?.let { add("URI" to it.toString()) }
        mimeType?.let { add("MIME type" to it) }
        for ((key, extra) in extras.toSortedMap()) {
            val (type, value) = when (extra) {
                is Extra.Text -> "text" to extra.value
                is Extra.Integer -> "int" to extra.value.toString()
                is Extra.LongInteger -> "long" to extra.value.toString()
                is Extra.Decimal -> "double" to extra.value.toString()
                is Extra.BooleanValue -> "boolean" to extra.value.toString()
            }
            add("Extra $key ($type)" to value)
        }
    }
}

/** The receiving screen does not provide a result the SDK can verify. */
enum class ActivityResultSemantics {
    Unconfirmed,
}

private val localOrIntentSchemes = setOf("file", "content", "android.resource", "intent")
private val mimePattern = Regex("[a-zA-Z0-9!#&^_.+*-]{1,127}/[a-zA-Z0-9!#&^_.+*-]{1,127}")
private val extraKey = Regex("[a-zA-Z0-9_.-]{1,127}")
