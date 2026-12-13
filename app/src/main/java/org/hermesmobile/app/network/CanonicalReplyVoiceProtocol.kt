package org.hermesmobile.app.network

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hermesmobile.app.data.CanonicalCompletionMedia
import org.hermesmobile.app.data.CanonicalFeedOwner

internal enum class CanonicalReplyVoiceStatus(val wire: String, val sequence: Int) {
    Absent("absent", 0),
    Generating("generating", 1),
    Ready("ready", 2),
    Unavailable("unavailable", 2)
}

internal class CanonicalReplyVoice internal constructor(
    val admission: SharedAdmissionReference,
    val status: CanonicalReplyVoiceStatus,
    val offer: CanonicalCompletionMedia?
) {
    override fun toString() = "CanonicalReplyVoice(redacted)"
}

/** An owner-requested voice note for one completed admission on the active attachment. */
internal object CanonicalReplyVoiceProtocol {
    const val Capability = "reply-voice-v1"
    const val Request = "prompt.reply_voice.request"
    const val Status = "prompt.reply_voice.status"
    const val Read = "session.reply_voice.read"
    val methods = setOf(Request, Status, Read)

    private val admissionId = Regex("[0-9a-f]{32}")
    private val envelope = setOf("ref", "admission_id", "sequence", "status", "delivery")

    fun supports(admission: SharedAdmissionReference): Boolean = admissionId.matches(admission.id)

    fun params(owner: CanonicalFeedOwner, admission: SharedAdmissionReference): JsonObject {
        require(supports(admission))
        return buildJsonObject {
            put("session_id", owner.sessionId)
            put("admission_id", admission.id)
        }
    }

    fun parse(owner: CanonicalFeedOwner, admission: SharedAdmissionReference, result: JsonObject): CanonicalReplyVoice {
        val expectedRef = buildJsonObject {
            put("session_id", owner.sessionId)
            put("profile_id", owner.profileId)
        }
        if (!supports(admission) || result.keys != envelope || result["ref"] != expectedRef ||
            result["admission_id"] != JsonPrimitive(admission.id)
        ) throw GatewayProtocolException()

        val status = CanonicalReplyVoiceStatus.entries.singleOrNull {
            result["status"] == JsonPrimitive(it.wire) && result["sequence"] == JsonPrimitive(it.sequence)
        } ?: throw GatewayProtocolException()
        val delivery = result["delivery"]
        val offer = if (status == CanonicalReplyVoiceStatus.Ready) {
            val deliveryObject = delivery as? JsonObject ?: throw GatewayProtocolException()
            CanonicalCompletionMedia.replyVoiceOffer(owner, admission, deliveryObject) ?: throw GatewayProtocolException()
        } else {
            if (delivery != JsonNull) throw GatewayProtocolException()
            null
        }
        return CanonicalReplyVoice(admission, status, offer)
    }
}
