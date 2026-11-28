package org.qosp.notes.data.sync.nodus.storage

import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Local SQLite metadata only, never a wire model or user-authored SQL. */
data class NodusTextSchemaObject(val catalog:String,val type:String,val name:String,val tableName:String,val sql:String?)
internal data class NodusEncodedNoteText(val title:ByteArray,val content:ByteArray)

/** Shared binding rules. Generated whole-row writers must be enclosed by a transaction,
 * validated BEFORE writing, then rebound from these ORIGINAL bytes before any graph read.
 */
internal object NodusNoteText {
    const val UPDATE_SQL="UPDATE notes SET title = COALESCE(CAST(:title AS TEXT), title), content = COALESCE(CAST(:content AS TEXT), content), modifiedDate = :modified WHERE id = :noteId"
    const val SCHEMA_SQL="SELECT 'main' AS catalog,type,name,tbl_name AS tableName,sql FROM sqlite_master WHERE (type='trigger' AND lower(tbl_name) IN ('notes','room_table_modification_log')) OR (type IN ('table','view') AND lower(name) IN ('notes','room_table_modification_log')) UNION ALL SELECT 'temp' AS catalog,type,name,tbl_name AS tableName,sql FROM sqlite_temp_master WHERE (type='trigger' AND lower(tbl_name) IN ('notes','room_table_modification_log')) OR (type IN ('table','view') AND lower(name) IN ('notes','room_table_modification_log'))"
    fun utf8(value:String?):ByteArray?=value?.let {
        val encoded=Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(it))
        ByteArray(encoded.remaining()).also{bytes->encoded.get(bytes)}
    }
    fun encode(title:String,content:String)=NodusEncodedNoteText(requireNotNull(utf8(title)),requireNotNull(utf8(content)))
    fun requireUtf8(encoding:String){check(encoding=="UTF-8"){"editor_database_encoding_unsupported"}}
    private fun normalized(sql:String)=sql.replace(Regex("\\s+")," ").trim().removeSuffix(";")
    fun requireSafeWholeRowWrite(encoding:String,objects:List<NodusTextSchemaObject>) {
        requireUtf8(encoding)
        fun safe(condition:Boolean){check(condition){"nodus_note_trigger_unsupported"}}
        safe(objects.any{it.catalog=="main" && it.name=="notes" && it.type=="table"})
        safe(objects.none{it.catalog=="temp" && it.name.equals("notes",true)})
        val noteTriggers=objects.filter{it.type=="trigger" && it.tableName.equals("notes",true)}
        // Pinned Room2.7.2 default TEMP invalidation only. A matching NAME is not enough:
        // full event/table/body must match, with no OLD/NEW/content access or other work.
        for(trigger in noteTriggers) {
            safe(trigger.catalog=="temp")
            val event=listOf("INSERT","UPDATE","DELETE").firstOrNull{trigger.name=="room_table_modification_trigger_notes_$it"}
            safe(event!=null)
            val expected="CREATE TRIGGER `room_table_modification_trigger_notes_$event` AFTER $event ON `notes` BEGIN UPDATE room_table_modification_log SET invalidated = 1 WHERE table_id = 0 AND invalidated = 0; END"
            safe(trigger.sql?.let(::normalized)==expected)
        }
        // A view/trigger substituted for the flag table could turn a harmless-looking
        // invalidation UPDATE into a content-dependent side effect. Never allow that.
        val tracking=objects.filter{it.name.equals("room_table_modification_log",true)}
        for(table in tracking) {
            safe(table.catalog=="temp" && table.type=="table")
            safe(table.sql?.let(::normalized)=="CREATE TABLE room_table_modification_log (table_id INTEGER PRIMARY KEY, invalidated INTEGER NOT NULL DEFAULT 0)")
        }
        safe(objects.none{it.type=="trigger" && it.tableName.equals("room_table_modification_log",true)})
        if(noteTriggers.isNotEmpty())safe(tracking.size==1)
    }
}
