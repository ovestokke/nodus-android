package org.qosp.notes.data.sync.nodus.storage

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Keep canonical bases and drafts intact while retrying projection after resolution. */
object NodusMigration6To7 : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE nodus_tracking ADD COLUMN projectionPending INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE nodus_conflicts ADD COLUMN resolutionRevision TEXT")
        // Repair previously discarded local drafts, even if the server note did not change.
        db.execSQL("""
            UPDATE nodus_tracking SET projectionPending=1 WHERE EXISTS (
                SELECT 1 FROM nodus_mappings root
                JOIN nodus_mappings source ON source.connectionId=root.connectionId
                    AND ((source.resourceType=root.resourceType AND source.wireId=root.wireId AND source.parentId='')
                        OR (root.resourceType='NOTE' AND source.parentId=root.wireId))
                JOIN nodus_outbox o ON o.connectionId=source.connectionId AND o.mappingId=source.mappingId
                JOIN nodus_evidence e ON e.connectionId=o.connectionId AND e.operationId=o.operationId AND e.kind='CONFLICT'
                JOIN nodus_conflicts c ON c.connectionId=e.connectionId AND c.conflictId=e.conflictId AND c.state='discarded'
                WHERE root.connectionId=nodus_tracking.connectionId AND root.mappingId=nodus_tracking.mappingId AND root.parentId=''
            )
        """.trimIndent())
    }
}
