package org.qosp.notes.data.sync.nodus.integration

import kotlinx.serialization.json.*
import org.qosp.notes.data.sync.nodus.*

internal data class NodusConflictDetails(val fieldCount: Int, val proposed: String, val current: String, val sameNoteFields: Boolean)

/** Show every submitted content field, not just the first title/text in a multi-field patch.
 * Request identities and wire bookkeeping are never part of the user-facing comparison.
 */
internal fun conflictDetails(conflict: V2Conflict): NodusConflictDetails {
    val proposal = conflict.operation as V2Proposal.Native
    val ignored = setOf("deviceId", "requestId", "expectedRevision", "id", "itemId", "blobId", "revision", "created", "updated", "authoredAt", "editedAt", "position")
    fun fields(value: JsonObject) = value.filterKeys { it !in ignored }
    fun label(key: String) = key.replace(Regex("([a-z])([A-Z])"), "$1 $2").replaceFirstChar { it.uppercase() }
    fun render(value: JsonElement): String = when (value) {
        JsonNull -> "Not set"
        is JsonPrimitive -> value.content
        is JsonArray -> value.joinToString("\n", transform = ::render).ifEmpty { "None" }
        is JsonObject -> fields(value).entries.joinToString("\n") { (key, child) -> "${label(key)}: ${render(child)}" }
    }
    val input = NodusJson.format.parseToJsonElement(NodusJson.encode(V2Proposal.serializer(), proposal)).jsonObject.getValue("input").jsonObject
    val notePatch = proposal.input is V2EditNote
    val submitted = if (notePatch) input.filterKeys { it !in setOf("deviceId", "requestId", "expectedRevision") } else fields(input)
    val snapshot = when (val value = conflict.snapshot) {
        is V2Note -> NodusJson.format.encodeToJsonElement(V2Note.serializer(), value)
        is V2Tag -> NodusJson.format.encodeToJsonElement(V2Tag.serializer(), value)
        is V2Notebook -> NodusJson.format.encodeToJsonElement(V2Notebook.serializer(), value)
        is V2Blob -> NodusJson.format.encodeToJsonElement(V2Blob.serializer(), value)
        else -> JsonNull
    }
    val parts = proposal.path.split('/')
    val collection = parts.getOrNull(5)
    val childId = parts.getOrNull(6) ?: input[if (collection == "items") "itemId" else "id"]?.jsonPrimitive?.content
    val current = if (collection in setOf("items", "reminders", "attachments") && childId != "order") {
        (snapshot as? JsonObject)?.get(collection)?.jsonArray?.firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.content == childId } ?: JsonNull
    } else if ("order" in submitted && snapshot is JsonObject) {
        val children = snapshot[if (collection == "attachments") "attachments" else "items"]?.jsonArray
        JsonObject(mapOf("order" to JsonArray(children.orEmpty().filter { it.jsonObject["deleted"] != JsonPrimitive(true) }.map { it.jsonObject.getValue("id") })))
    } else snapshot
    val action = when {
        proposal.method == "DELETE" -> "Delete this resource"
        parts.last() == "purge" -> "Permanently delete this note"
        parts.last() == "trash" -> "Move this note to trash"
        parts.last() == "restore" -> "Restore this note"
        else -> "Apply the saved change"
    }
    val values = submitted.entries.joinToString("\n\n") { (key, value) -> "${label(key)}: ${render(value)}" }
    val proposed = if (submitted.isEmpty() || proposal.method == "DELETE" || parts.last() in setOf("purge", "trash", "restore"))
        listOf(action, values).filter { it.isNotEmpty() }.joinToString("\n\n") else values
    val compared = if (current is JsonObject && submitted.isNotEmpty()) JsonObject(current.filterKeys { it in submitted }) else current
    val displayedCurrent = if (notePatch && compared is JsonObject) compared.entries.joinToString("\n\n") { (key, value) -> "${label(key)}: ${render(value)}" } else render(compared)
    return NodusConflictDetails(submitted.size, proposed, if (compared == JsonNull) "Not present" else displayedCurrent.ifEmpty { "Not present" },
        notePatch && submitted.isNotEmpty() && snapshot is JsonObject && submitted.all { (key, value) -> snapshot[key] == value })
}
