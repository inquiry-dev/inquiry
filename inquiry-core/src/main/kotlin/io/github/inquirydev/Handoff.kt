package io.github.inquirydev

import android.content.Intent
import android.net.Uri
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.Serializable

internal const val OPEN_URL = "open_url"

internal enum class HandoffAction(
    val toolName: String,
    val title: String,
    private val androidAction: String,
    private val scheme: String? = null,
) {
    OpenUrl(OPEN_URL, "Open link", Intent.ACTION_VIEW),
    ShareText("share_text", "Share text", Intent.ACTION_SEND),
    ShareFile("share_file", "Share file", Intent.ACTION_SEND),
    ComposeEmail("compose_email", "Compose email", Intent.ACTION_SENDTO, "mailto"),
    ComposeSms("compose_sms", "Compose SMS", Intent.ACTION_SENDTO, "smsto"),
    Dial("dial", "Open dialer", Intent.ACTION_DIAL, "tel"),
    OpenMap("open_map", "Open map", Intent.ACTION_VIEW, "geo");

    fun intent(uri: Uri? = scheme?.let { Uri.parse("$it:") }) = Intent(androidAction, uri).apply {
        if (this@HandoffAction == OpenUrl) addCategory(Intent.CATEGORY_BROWSABLE)
        if (this@HandoffAction == ShareText) type = "text/plain"
    }
}

internal class Handoff(
    val name: String,
    val title: String,
    val intent: Intent,
    val fields: List<Pair<String, String>>,
    val proposal: HandoffProposal,
    val fixedUrl: Boolean = false,
    val candidatePackages: Set<String>? = null,
) {
    constructor(
        action: HandoffAction,
        intent: Intent,
        fields: List<Pair<String, String>>,
        proposal: HandoffProposal,
        fixedUrl: Boolean = false,
    ) : this(action.toolName, action.title, intent, fields, proposal, fixedUrl)

    val description get() = if (name == OPEN_URL) fields.single().second else title
}

internal interface HandoffProposal {
    val suggestedApp: String?
    val modelExplanation: String?
}

@Serializable
internal data class ShareFile(val fileId: String) : HandoffProposal {
    override val suggestedApp get() = null
    override val modelExplanation get() = null
}

@Serializable
internal data class OpenUrl(
    val url: String,
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal

@Serializable
internal data class ShareText(
    val text: String,
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal {
    fun handoff(): Handoff? {
        if (text.isBlank() || text.length > MAX_TRANSFER_LENGTH) return null
        val action = HandoffAction.ShareText
        val intent = action.intent().putExtra(Intent.EXTRA_TEXT, text)
        return Handoff(action, intent, listOf("Text" to text), this)
    }
}

@Serializable
internal data class ComposeEmail(
    val to: String,
    val subject: String = "",
    val body: String = "",
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal {
    fun handoff(): Handoff? {
        if (to.length > 254 || !emailAddress.matches(to) ||
            subject.length.toLong() + body.length > MAX_TRANSFER_LENGTH ||
            subject.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }
        ) return null
        val action = HandoffAction.ComposeEmail
        val uri = Uri.parse("mailto:${Uri.encode(to, "@")}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
        return Handoff(action, action.intent(uri), listOf("To" to to, "Subject" to subject, "Body" to body), this)
    }
}

@Serializable
internal data class ComposeSms(
    val to: String,
    val body: String = "",
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal {
    fun handoff(): Handoff? {
        if (!validPhoneNumber(to) || body.length > MAX_TRANSFER_LENGTH) return null
        val action = HandoffAction.ComposeSms
        val intent = action.intent(Uri.parse("smsto:${Uri.encode(to, "+")}")).putExtra("sms_body", body)
        return Handoff(action, intent, listOf("To" to to, "Message" to body), this)
    }
}

@Serializable
internal data class Dial(
    val number: String,
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal {
    fun handoff(): Handoff? {
        if (!validPhoneNumber(number)) return null
        val action = HandoffAction.Dial
        return Handoff(action, action.intent(Uri.parse("tel:${Uri.encode(number, "+")}")),
            listOf("Phone number" to number), this)
    }
}

@Serializable
internal data class OpenMap(
    val query: String,
    override val suggestedApp: String? = null,
    override val modelExplanation: String? = null,
) : HandoffProposal {
    fun handoff(): Handoff? {
        if (query.isBlank() || query.length > MAX_TRANSFER_LENGTH) return null
        val action = HandoffAction.OpenMap
        return Handoff(action, action.intent(Uri.parse("geo:0,0?q=${Uri.encode(query)}")),
            listOf("Map query" to query), this)
    }
}

internal fun webUrl(value: String): Uri? {
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.scheme !in setOf("https", "http") || uri.host == null || uri.rawUserInfo != null ||
        uri.port > 65535 || value.any { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
    ) return null
    return Uri.parse(value)
}

internal const val MAX_TRANSFER_LENGTH = 8_192
private val emailAddress = Regex("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+")
private val phoneNumber = Regex("\\+?[0-9(). -]{1,40}")
private fun validPhoneNumber(value: String) = phoneNumber.matches(value) && value.count(Char::isDigit) in 1..20
