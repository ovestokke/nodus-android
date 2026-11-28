package org.qosp.notes.data.sync.nodus.engine

import org.qosp.notes.data.sync.nodus.storage.*

/** A discarded proposal has no resource acknowledgement. Never use its conflict revision
 * as a note/item revision or silently rebase later local edits onto the server version.
 */
internal data class NodusAcknowledgement(val revision: String?)

internal suspend fun conflictDiscarded(dao: NodusDao, connectionId: String, conflictId: String): Boolean =
    dao.conflict(connectionId, conflictId)?.state == "discarded" ||
        dao.resolutionReceipt(connectionId, "/api/v2/conflicts/$conflictId/discard") != null

internal suspend fun conflictAppliedRevision(dao: NodusDao, connectionId: String, conflictId: String): String? =
    dao.resolutionReceipt(connectionId, "/api/v2/conflicts/$conflictId/apply")?.resourceRevision
        ?: dao.conflict(connectionId, conflictId)?.takeIf { it.state == "applied" }?.resolutionRevision

internal suspend fun operationAcknowledgement(dao: NodusDao, connectionId: String, operationId: String): NodusAcknowledgement? {
    val operation = dao.outbox(connectionId, operationId) ?: return null
    if (operation.state != NodusOutboxState.RETIRED) return null
    val conflicts = dao.operationConflicts(connectionId, operationId)
    if (conflicts.isEmpty()) {
        val latest = dao.latestEvidence(connectionId, operationId)
        if (latest?.kind == NodusEvidenceKind.RECEIPT && operation.path.startsWith("/api/v2/conflicts/") && operation.path.endsWith("/discard"))
            return NodusAcknowledgement(null)
        return latest?.resourceRevision?.let(::NodusAcknowledgement)
    }
    if (conflicts.size > 100) return null
    var revision: String? = null
    for (evidence in conflicts) {
        val id = evidence.conflictId ?: return null
        val applied = dao.resolutionReceipt(connectionId, "/api/v2/conflicts/$id/apply")?.resourceRevision
        if (applied != null) {
            if (revision == null || decimalCompare(applied, revision) > 0) revision = applied
        } else if (!conflictDiscarded(dao, connectionId, id) && conflictAppliedRevision(dao, connectionId, id) == null) return null
    }
    return NodusAcknowledgement(revision)
}
