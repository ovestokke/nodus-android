package org.qosp.notes.data.sync.nodus.integration

import androidx.room.withTransaction
import androidx.work.ListenableWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import org.qosp.notes.data.AppDatabase
import org.qosp.notes.data.sync.core.BaseResult
import org.qosp.notes.data.sync.core.GenericError
import org.qosp.notes.data.sync.core.Success
import org.qosp.notes.data.sync.nodus.*
import org.qosp.notes.data.sync.nodus.engine.*
import org.qosp.notes.data.sync.nodus.storage.*
import org.qosp.notes.preferences.CloudService
import org.qosp.notes.preferences.PreferenceRepository

data class NodusStatus(
    val connectionId:String?=null,
    val origin:String="",
    val tokenSaved:Boolean=false,
    val pairingPending:Boolean=false,
    val pairingCancelable:Boolean=false,
    val active:Boolean=false,
    val pending:Int=0,
    val conflicted:Int=0,
    val blocked:Int=0,
    val unknown:Int=0,
    val issues:List<String> = emptyList(),
    val conflictsLoading:Boolean=false,
    val retryAtMillis:Long?=null,
    val pendingSummary:String="",
    val recentLog:List<String> = emptyList(),
) {
    val synchronized:Boolean get()=active && pending==0 && conflicted==0 && blocked==0 && unknown==0
}
data class NodusConnectionView(val id:String,val origin:String,val realmId:String?)
data class NodusConflictView(
    val id:String,
    val state:String,
    val title:String,
    val description:String,
    val proposed:String?=null,
    val current:String?=null,
    val historical:Boolean=false,
    val resolutionPending:Boolean=false,
    val clientUnavailable:Boolean=false,
    val permanentDelete:Boolean=false
)

/** Account identity is intentionally NOT inferred from token/origin. Each fresh setup has
 * a random local owner scope. A future authenticated server identity can be added explicitly. */
class NodusController internal constructor(private val db:AppDatabase,private val bridge:NodusAppBridge,
    private val credentials:NodusConfigurationStore,private val bytes:NodusByteStore,private val service:NodusSyncService,
    private val http:NodusEngineTransport,private val pairing:NodusPairingTransport,private val preferences:PreferenceRepository,
    private val networkAllowed:suspend () -> Boolean = {true},private val schedule:() -> Unit = {}, private val scheduleResolution:() -> Unit = schedule
) {
    private val dao get()=db.nodusDao
    private val lifecycle get()=bridge.lifecycle
    private val openEditors = java.util.concurrent.atomic.AtomicInteger(0)
    private val deferredSyncPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val syncLog = ArrayDeque<String>()

    private fun logSync(trigger: String, detail: String) {
        val stamp = java.time.LocalTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
        synchronized(syncLog) {
            if (syncLog.size >= 25) syncLog.removeFirst()
            syncLog.addLast("$stamp  $trigger: $detail")
        }
    }

    fun recentSyncLog(): List<String> = synchronized(syncLog) { syncLog.toList().asReversed() }

    fun onEditorStarted() { openEditors.incrementAndGet() }

    fun onEditorStopped() {
        val remaining = openEditors.updateAndGet { if (it > 0) it - 1 else 0 }
        if (remaining == 0 && deferredSyncPending.getAndSet(false)) {
            scheduleResolution()
        }
    }

    fun onLocalChangeRecorded() {
        if (openEditors.get() > 0) deferredSyncPending.set(true)
        else scheduleResolution()
    }
    private suspend fun <T> lifecycleChange(block:suspend () -> T):T = lifecycle.withLock {
        bridge.invalidatePurgeScope()
        block()
    }
    suspend fun selected()=preferences.get<CloudService>().first()==CloudService.NODUS
    suspend fun select(provider:CloudService) = lifecycleChange {
        if(provider!=CloudService.NODUS) bridge.deactivate()
        preferences.set(provider)
    }
    private suspend fun storageGate() {
        check(db.openHelper.writableDatabase.version==7)
        dao.integration();dao.hasAnyCaptures();dao.allAttachmentTransfers()
        bytes.checkAvailable()
    }
    private suspend fun verifyRealm(candidate: NodusConfiguration): String {
        val caps = http.get(candidate, "/api/v2/capabilities")
        require(caps.status == 200)
        return NodusJson.decode(V2Capabilities.serializer(), wireString(caps.body)).realmId
    }
    private suspend fun testConfiguration(candidate:NodusConfiguration):String {
        val realmId = verifyRealm(candidate)
        // Also validate bounded feed readability before saving any credentials.
        val authenticated=http.get(candidate,"/api/v2/changes",mapOf("after" to "0","limit" to "1"))
        require(authenticated.status==200)
        NodusJson.decode(V2Changes.serializer(),wireString(authenticated.body))
        return realmId
    }
    suspend fun testConnection(origin:String,token:String):String {
        storageGate()
        return testConfiguration(NodusConfiguration(NodusOrigin.parse(origin),token,newNodusId(),credentials.deviceId()))
    }
    suspend fun pair(origin:String,code:String,confirmed:Boolean) {
        require(confirmed)
        storageGate()
        val target=dao.integration()?.configuredConnectionId
        val pending=credentials.beginPairing(NodusOrigin.parse(origin),code,target)
        val result=pairing.redeem(NodusOrigin.parse(pending.origin),pending.input())
        if(result.status in setOf(401,409)) {
            credentials.clearPendingPairing(pending.requestId)
            error(if(result.status==401)"invalid_pairing" else "pairing_key_reuse")
        }
        if(result.status==429) error("pairing_throttled")
        if(result.status==503) error("pairing_recovery_required")
        if(result.status!=200) throw java.io.IOException("pairing_http_${result.status}")
        val redeemed=NodusJson.decode(PairingRedeem.serializer(),wireString(result.body))
        val config=lifecycleChange { credentials.acceptPairing(pending,redeemed) }
        val accepted=requireNotNull(credentials.pendingPairing())
        val realmId=testConfiguration(config)
        lifecycleChange {
            bridge.deactivate()
            val state=dao.integration()
            val alreadyConfigured=state?.configuredConnectionId?.let { configuredId ->
                val connection=dao.connection(configuredId)
                state.credentialEpoch==config.credentialEpoch && state.installationDeviceId==config.deviceId &&
                    state.origin==config.origin.toString() && connection?.realmId==realmId
            }==true
            if(!alreadyConfigured) {
                val retained=accepted.targetConnectionId?.let { dao.connection(it) }
                if(retained?.realmId==realmId) {
                    db.withTransaction {
                        dao.rotateCredentialEpoch(retained.connectionId,retained.credentialEpoch,config.credentialEpoch)
                        dao.updateConnectionOrigin(retained.connectionId,config.origin.toString())
                        val latest=requireNotNull(dao.integration())
                        require(latest.configuredConnectionId==retained.connectionId)
                        dao.putIntegration(latest.copy(activeConnectionId=null,installationDeviceId=config.deviceId,
                            credentialEpoch=config.credentialEpoch,origin=config.origin.toString(),retryAtMillis=null,
                            intentRow=0,operationRow=0,intentEnded=false,operationEnded=false,lastError=null))
                    }
                } else {
                    val connection=NodusConnection(newNodusId(),config.origin.toString(),newNodusId(),config.deviceId,config.credentialEpoch,realmId=realmId)
                    db.withTransaction {
                        dao.createConnection(connection)
                        dao.putIntegration(NodusIntegrationState(configuredConnectionId=connection.connectionId,
                            installationDeviceId=config.deviceId,credentialEpoch=config.credentialEpoch,origin=config.origin.toString(),
                            generation=state?.generation ?: 0))
                    }
                }
            }
        }
        credentials.completePairing(accepted.requestId)
    }
    suspend fun cancelPairing()=lifecycleChange { credentials.cancelPendingPairing() }
    suspend fun configureFresh(origin:String,token:String,confirmed:Boolean) {
        require(confirmed)
        val realmId=testConnection(origin,token)
        lifecycleChange {
        bridge.deactivate()
        val config=credentials.configure(NodusOrigin.parse(origin),token)
        val connection=NodusConnection(newNodusId(),config.origin.toString(),newNodusId(),config.deviceId,config.credentialEpoch,realmId=realmId)
        db.withTransaction {
            dao.createConnection(connection)
            dao.putIntegration(NodusIntegrationState(configuredConnectionId=connection.connectionId,installationDeviceId=config.deviceId,credentialEpoch=config.credentialEpoch,origin=config.origin.toString(),generation=dao.integration()?.generation ?: 0))
        }
        }
    }
    private suspend fun requireRealm(id:String,realm:String) {
        if(dao.connection(id)?.realmId==realm) return
        lifecycleChange {
            db.withTransaction {
                if(dao.integration()?.activeConnectionId==id) bridge.deactivate()
                dao.integration()?.takeIf { it.configuredConnectionId==id }?.let {
                    dao.putIntegration(it.copy(credentialEpoch=null,lastError="realm_changed_fresh_connection_required"))
                }
            }
        }
        error("realm_changed_fresh_connection_required")
    }
    suspend fun replaceCredential(token:String,confirmed:Boolean,origin:String?=null) {
        require(confirmed)
        val state=requireNotNull(dao.integration())
        val id=requireNotNull(state.configuredConnectionId)
        val connection=requireNotNull(dao.connection(id))
        val targetOrigin=origin ?: connection.origin
        requireRealm(id,testConnection(targetOrigin,token))
        lifecycleChange {
        require(dao.integration()?.configuredConnectionId==id && dao.connection(id)?.credentialEpoch==connection.credentialEpoch)
        bridge.deactivate()
        val config=credentials.configure(NodusOrigin.parse(targetOrigin),token)
        db.withTransaction {
            dao.rotateCredentialEpoch(id,connection.credentialEpoch,config.credentialEpoch)
            dao.updateConnectionOrigin(id,config.origin.toString())
            val latest=requireNotNull(dao.integration())
            require(latest.configuredConnectionId==id)
            dao.putIntegration(latest.copy(activeConnectionId=null,installationDeviceId=config.deviceId,credentialEpoch=config.credentialEpoch,origin=config.origin.toString(),retryAtMillis=null,intentRow=0,operationRow=0,intentEnded=false,operationEnded=false))
        }
        }
    }
    suspend fun activate(confirmed:Boolean) {
        require(confirmed && selected())
        storageGate()
        val state=requireNotNull(dao.integration())
        val id=requireNotNull(state.configuredConnectionId)
        val config=requireNotNull(credentials.configuration())
        require(state.credentialEpoch==config.credentialEpoch && state.installationDeviceId==config.deviceId)
        requireRealm(id,testConnection(config.origin.toString(),config.bearerToken))
        lifecycleChange {
            val current=requireNotNull(credentials.configuration())
            require(current.credentialEpoch==config.credentialEpoch && selected())
        db.withTransaction {
            bridge.activate(id)
            if(!dao.hasCaptures(id) && !dao.hasMappings(id)) bridge.seedFreshConnection()
        }
        }
        schedule()
    }
    suspend fun disconnect(clear:Boolean=false) = lifecycleChange {
        bridge.deactivate()
        if(clear) credentials.clearCredential()
    }
    suspend fun retainedConnections():List<NodusConnectionView> = dao.connections().map { NodusConnectionView(it.connectionId,it.origin,it.realmId) }
    suspend fun reviewConnection(id:String) = lifecycleChange {
        bridge.deactivate()
        db.withTransaction {
            val connection=requireNotNull(dao.connection(id))
            dao.putIntegration(NodusIntegrationState(configuredConnectionId=id,origin=connection.origin,generation=dao.integration()?.generation ?: 0))
        }
    }

    /** Local journal status only: observing it does not start a network request. */
    private fun statusInvalidations() = db.invalidationTracker.createFlow(
        "nodus_integration", "nodus_connections", "nodus_mappings", "nodus_tracking",
        "nodus_captures", "nodus_intents", "nodus_outbox", "nodus_cursors",
        "nodus_evidence", "nodus_conflicts", "nodus_blobs", "nodus_attachments", "reminders",
    )
    fun observeStatus(): Flow<NodusStatus> = statusInvalidations().map { status() }.distinctUntilChanged().flowOn(Dispatchers.IO)
    fun observeReview() = statusInvalidations().map { db.withTransaction { status() to conflictList() } }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun status():NodusStatus {
        val state=dao.integration()
        val config=runCatching { credentials.configuration() }.getOrNull()
        val retainedPairing=runCatching { credentials.pendingPairing() }.getOrNull()
        val pairingPending=retainedPairing!=null
        val pairingCancelable=retainedPairing!=null
        val id=state?.configuredConnectionId ?: return NodusStatus(pairingPending=pairingPending,pairingCancelable=pairingCancelable)
        val alarmBacklog=db.reminderDao.alarmBacklog()
        val issues=((if(alarmBacklog>0)listOf("alarm_reconciliation_pending")else emptyList())+dao.latestOperationErrorCodes(id)+listOfNotNull(state.lastError)+dao.blockedCaptureErrorCodes(id)+dao.attachmentErrorCodes(id)+dao.blobErrorCodes(id)).distinct()
        val active=bridge.active()!=null
        val changesCursor=dao.cursor(id,"v2",NodusStream.CHANGES)
        val conflictsLoading=dao.cursor(id,"v2",NodusStream.CONFLICTS)?.until!=null
        val projectionBacklog=dao.projectionBacklog(id)
        val nonRetiredOperations=dao.nonRetiredOperationCount(id)
        val unpreparedIntents=dao.unpreparedIntentCount(id)
        val pendingCaptures=dao.pendingCaptureCount(id)
        val pendingAttachments=dao.pendingAttachmentCount(id)
        val changesPending=if(changesCursor==null || changesCursor.until!=null) 1 else 0
        val pending=alarmBacklog+changesPending+(if(conflictsLoading)1 else 0)+projectionBacklog+nonRetiredOperations+unpreparedIntents+pendingCaptures+pendingAttachments
        val pendingParts=buildList {
            if(pendingCaptures>0) add("local edits=$pendingCaptures")
            if(unpreparedIntents>0) add("queued=$unpreparedIntents")
            if(nonRetiredOperations>0) add("in-flight=$nonRetiredOperations")
            if(projectionBacklog>0) add("applying=$projectionBacklog")
            if(pendingAttachments>0) add("attachments=$pendingAttachments")
            if(changesPending>0) add("pulling changes")
            if(conflictsLoading) add("loading conflicts")
            if(alarmBacklog>0) add("reminders=$alarmBacklog")
        }.joinToString(", ")
        val conflicted=dao.activeConflictCount(id)
        val blocked=(if(state.lastError!=null)1 else 0)+dao.blockedCaptureCount(id)+dao.errorAttachmentCount(id)+dao.errorBlobCount(id)+dao.retainedConflictDraftCount(id)
        val unknown=dao.unknownOperationCount(id)
        val retryAt=state.retryAtMillis?.takeIf { it>System.currentTimeMillis() }
        return NodusStatus(id,state.origin.orEmpty(),config!=null && config.credentialEpoch==state.credentialEpoch && config.deviceId==state.installationDeviceId && config.origin.toString()==state.origin,pairingPending,pairingCancelable,active,
            pending,conflicted,blocked,unknown,issues+if(!active)listOf("inactive_or_reconnect_required") else emptyList(),conflictsLoading,
            retryAtMillis=retryAt,pendingSummary=pendingParts,recentLog=recentSyncLog())
    }
    private fun engine(id:String)=NodusCoordinator(db,id,{credentials.configuration()},http,bytes)
    suspend fun refreshConflicts():List<NodusConflictView> {
        val id=bridge.active()?.activeConnectionId ?: return conflictList()
        val result=engine(id).discoverConflicts(refresh=dao.cursor(id,"v2",NodusStream.CONFLICTS)?.until==null,maxPages=20)
        require(result.blocked.isEmpty())
        if(result.hasMore) schedule()
        return conflictList()
    }
    suspend fun conflictList():List<NodusConflictView> {
        val id=dao.integration()?.configuredConnectionId ?: return emptyList()
        val resolving=dao.resolvingPaths(id).map { it.split('/')[4] }.toSet()
        return dao.pendingConflicts(id).map { record ->
            val view=if(isStoredHistoricalConflict(record.body)) NodusConflictView(record.conflictId,record.state,
                "Older sync conflict","This change was saved by an older Nodus version. Keep the current server version to close it.",historical=true)
            else conflictView(record.conflictId,record.state,NodusJson.decode(V2Conflict.serializer(),wireString(record.body)))
            view.copy(resolutionPending=record.conflictId in resolving)
        }
    }
    private fun conflictView(id:String,state:String,conflict:V2Conflict):NodusConflictView {
        if(conflict.operation is V2Proposal.Historical) return NodusConflictView(id,state,
            "Older sync conflict","This change was saved by an older Nodus version. Keep the current server version to close it.",historical=true)
        val proposal=conflict.operation as V2Proposal.Native
        val note=conflict.snapshot as? V2Note
        val noteName=note?.title?.takeIf(String::isNotBlank)?.let { "“$it”" } ?: "an untitled note"
        val itemId=proposal.path.substringAfter("/items/","").substringBefore('/')
        val item=note?.items?.firstOrNull { it.id==itemId }
        fun <T> value(field:WireField<T>):T?=(field as? WireField.Present<T>)?.value
        if (proposal.input is V2Trash || (proposal.input is V2Lifecycle && proposal.path.endsWith("/restore"))) {
            val trash = proposal.input is V2Trash
            val already = note?.let { proposal.alreadySatisfied(it) } == true
            val location = when (note?.state) {
                NoteState.LIVE -> "In your notes"
                NoteState.TRASH -> "In Trash"
                NoteState.PURGED, null -> "No longer available"
            }
            if (trash && note?.state==NoteState.TRASH && !already) return NodusConflictView(id,state,"Trash date in $noteName",
                "The note is already in Trash. Its deletion date differs. Keeping the server version leaves the note and its date unchanged.",clientUnavailable=true)
            return if (already) NodusConflictView(id,state,if (trash) "Already in Trash" else "Already restored",
                "The note was already there. Sync will check again and close this request if nothing has changed.")
            else NodusConflictView(id,state,if (trash) "Move $noteName to Trash?" else "Restore $noteName?",
                "Location when the change was recorded: $location.",if (trash) "Move to Trash" else "Restore to notes",location)
        }
        if (proposal.path.endsWith("/purge")) return NodusConflictView(id,state,"Permanently delete $noteName?",
            "The client requested permanent deletion. Keeping the server version leaves the note unchanged.",permanentDelete=true)
        if (note != null && note.state == NoteState.PURGED) return NodusConflictView(id,state,"Deleted note $noteName",
            "This note was permanently deleted on the server. Keep the server version to close this conflict.",clientUnavailable=true)
        val details=conflictDetails(conflict)
        if(details.sameNoteFields) return NodusConflictView(id,state,"Matching changes in $noteName",
            "The note revision changed, but the proposed values already matched when this conflict was recorded. Keep the current version to close the proposal without reapplying it.",details.proposed,details.current)
        if(details.fieldCount>1 && (proposal.input is V2EditNote || proposal.input is V2ItemEdit))
            return NodusConflictView(id,state,"Changes in $noteName","Review all fields changed by this proposal.",details.proposed,details.current)
        return when(val input=proposal.input) {
            is V2ItemEdit -> {
                val text=value(input.text)
                val checked=value(input.checked)
                when {
                    text!=null -> NodusConflictView(id,state,"Checklist item in $noteName",
                        "The item was changed in two places. Choose which text to keep.",text,item?.text)
                    checked!=null -> NodusConflictView(id,state,"Checklist item in $noteName",
                        "The item status was changed in two places. Choose which status to keep.",
                        if(checked)"Completed" else "Not completed",item?.let { if(it.checked)"Completed" else "Not completed" })
                    else -> NodusConflictView(id,state,"Checklist change in $noteName","Choose which version to keep.",details.proposed,details.current)
                }
            }
            is V2Toggle -> NodusConflictView(id,state,"Checklist item in $noteName",
                "The item status was changed in two places. Choose which status to keep.",
                if(input.checked)"Completed" else "Not completed",item?.let { if(it.checked)"Completed" else "Not completed" })
            is V2EditNote -> {
                val title=value(input.title)
                val text=value(input.text)
                when {
                    title!=null -> NodusConflictView(id,state,"Note title in $noteName",
                        "The title was changed in two places. Choose which title to keep.",title,note?.title)
                    text!=null -> NodusConflictView(id,state,"Note text in $noteName",
                        "The note was changed in two places. Choose which text to keep.",text,note?.text)
                    else -> NodusConflictView(id,state,"Note settings in $noteName","Choose which version to keep.",details.proposed,details.current)
                }
            }
            is V2OrganizationEdit -> {
                val currentName=when(val snapshot=conflict.snapshot) { is V2Tag -> snapshot.name; is V2Notebook -> snapshot.name; else -> null }
                NodusConflictView(id,state,"Name changed in two places","Choose which name to keep.",input.name,currentName)
            }
            else -> NodusConflictView(id,state,"Sync conflict in $noteName",
                "A saved change conflicts with a newer server version. Choose which version to keep.",details.proposed,details.current)
        }
    }
    private fun rootConflictId(startId: String, parents: Map<String, String>): String {
        var current = startId
        val seen = mutableSetOf(current)
        while (true) {
            val parent = parents[current].orEmpty()
            if (parent.isEmpty() || !seen.add(parent)) return current
            current = parent
        }
    }

    private suspend fun ensureConflictMapping(id: String, record: NodusConflictRecord, historical: Boolean): NodusMapping {
        if (historical) {
            val key = "historical-conflict:${record.conflictId}"
            return dao.mappingByLocalKey(id, NodusResourceType.BLOB, key)
                ?: NodusMapping(id, newNodusId(), NodusResourceType.BLOB, "", newNodusId(), key, null).also { dao.addMappings(id, listOf(it)) }
        }
        val conflict = NodusJson.decode(V2Conflict.serializer(), wireString(record.body))
        val parts = (conflict.operation as V2Proposal.Native).path.split('/')
        val type = NodusResourceType.valueOf(parts[3].dropLast(1).uppercase())
        return dao.mappingByWire(id, type, parts[4])
            ?: NodusMapping(id, newNodusId(), type, "", parts[4], newNodusId(), null).also { dao.addMappings(id, listOf(it)) }
    }

    private suspend fun discardRelatedPendingConflicts(id: String, conflictId: String) {
        val all = dao.conflicts(id)
        val parents = all.associate { it.conflictId to it.parentId }
        val root = rootConflictId(conflictId, parents)
        for (other in all) {
            if (other.conflictId == conflictId || other.state != "pending") continue
            if (rootConflictId(other.conflictId, parents) != root) continue
            val otherPrefix = "/api/v2/conflicts/${other.conflictId}/"
            val otherPending = dao.pendingResolutions(id, otherPrefix + "apply", otherPrefix + "discard")
            if (otherPending.isNotEmpty()) continue
            val otherHistorical = isStoredHistoricalConflict(other.body)
            val otherMapping = ensureConflictMapping(id, other, otherHistorical)
            engine(id).discardConflict(otherMapping.mappingId, other.conflictId, otherHistorical)
        }
    }

    suspend fun resolveAllKeepServer(confirmed: Boolean) {
        require(confirmed)
        val active = requireNotNull(bridge.active())
        val id = requireNotNull(active.activeConnectionId)
        lifecycle.withLock {
            db.withTransaction {
                val current = bridge.active()
                require(current?.activeConnectionId == id && current.credentialEpoch == active.credentialEpoch)
                for (record in dao.pendingConflicts(id)) {
                    val prefix = "/api/v2/conflicts/${record.conflictId}/"
                    val pending = dao.pendingResolutions(id, prefix + "apply", prefix + "discard")
                    if (pending.any { it.path.endsWith("/discard") }) continue
                    val historical = isStoredHistoricalConflict(record.body)
                    if (pending.isNotEmpty()) {
                        if (historical && pending.all { it.path.endsWith("/apply") }) {
                            pending.forEach { dao.quarantineHistoricalApply(id, it.operationId, newNodusId()) }
                        } else continue
                    }
                    val mapping = ensureConflictMapping(id, record, historical)
                    engine(id).discardConflict(mapping.mappingId, record.conflictId, historical)
                }
                dao.integration()?.takeIf { it.activeConnectionId == id }?.let {
                    dao.putIntegration(it.copy(retryAtMillis = null))
                }
            }
        }
        scheduleResolution()
    }

    suspend fun resolve(conflictId:String,apply:Boolean,confirmed:Boolean) {
        require(confirmed)
        val active=requireNotNull(bridge.active())
        val id=requireNotNull(active.activeConnectionId)
        val prefix="/api/v2/conflicts/$conflictId/"
        suspend fun commit(revision:String?) = lifecycle.withLock {
            db.withTransaction {
                val current=bridge.active()
                require(current?.activeConnectionId==id && current.credentialEpoch==active.credentialEpoch)
                val record=requireNotNull(dao.conflict(id,conflictId))
                require(record.state=="pending")
                val historical=isStoredHistoricalConflict(record.body)
                val pending=dao.pendingResolutions(id,prefix+"apply",prefix+"discard")
                if(pending.any { it.path.endsWith(if(revision==null) "/discard" else "/apply") }) return@withTransaction
                if(pending.isNotEmpty()) {
                    require(historical && revision==null && pending.all { it.path.endsWith("/apply") }) { "resolution_already_pending" }
                    pending.forEach { dao.quarantineHistoricalApply(id,it.operationId,newNodusId()) }
                }
                if (historical) require(revision == null)
                val mapping = ensureConflictMapping(id, record, historical)
                if (revision != null) require(!dao.hasPendingResourceApply(id, mapping.mappingId)) { "resolution_already_pending" }
                if(revision==null) engine(id).discardConflict(mapping.mappingId,conflictId,historical) else engine(id).applyConflict(mapping.mappingId,conflictId,revision)
                discardRelatedPendingConflicts(id, conflictId)
                dao.integration()?.takeIf { it.activeConnectionId == id }?.let {
                    dao.putIntegration(it.copy(retryAtMillis = null))
                }
            }
        }
        if (!apply) { commit(null); scheduleResolution(); return }
        NodusConnectionLocks.get(id).withLock {
            val record=requireNotNull(dao.conflict(id,conflictId))
            val historical=isStoredHistoricalConflict(record.body)
            require(record.state=="pending")
            if(historical && apply) error("historical_operation")
            val pending=dao.pendingResolutions(id,prefix+"apply",prefix+"discard")
            if(pending.any { it.path.endsWith("/apply") }) return@withLock
            require(pending.isEmpty()) { "resolution_already_pending" }
            val conflict=NodusJson.decode(V2Conflict.serializer(),wireString(record.body))
            require(conflict.state==ConflictState.PENDING)
            val operation=conflict.operation as? V2Proposal.Native ?: error("historical_operation")
            val parts=operation.path.split('/')
            val type=when(parts[3]) { "notes" -> NodusResourceType.NOTE;"tags" -> NodusResourceType.TAG;"notebooks" -> NodusResourceType.NOTEBOOK;"blobs" -> NodusResourceType.BLOB;else -> error("unsupported_target") }
            dao.mappingByWire(id, type, parts[4])?.let { existing ->
                require(!dao.hasPendingResourceApply(id, existing.mappingId)) { "resolution_already_pending" }
            }
            val config=requireNotNull(credentials.configuration())
            requireRealm(id,verifyRealm(config))
            val isCreate=operation.method=="PUT" && parts.size==5
            run {
                val response=http.get(config,"/api/v2/${parts[3]}/${parts[4]}")
                val revision=if(isCreate && response.status==404) "0" else {
                    if (isCreate && response.status == 200) throw IllegalArgumentException("conflict_target_already_exists")
                    require(response.status!=404) { "conflict_target_deleted" }
                    require(response.status==200)
                    when(type) {
                        NodusResourceType.NOTE -> NodusJson.decode(V2Note.serializer(),wireString(response.body)).let { note ->
                            require(note.id==parts[4])
                            require(note.state!=NoteState.PURGED) { "conflict_target_deleted" }
                            if ((operation.input is V2Trash || operation.input is V2Lifecycle || operation.input is V2Toggle || operation.input is V2ChildDelete) && operation.alreadySatisfied(note)) {
                                commit(null)
                                return@withLock
                            }
                            require(operation.input !is V2Trash || note.state!=NoteState.TRASH) { "trash_date_differs" }
                            if (operation.path.endsWith("/purge")) {
                                require(note.state == NoteState.TRASH) { "conflict_invalid_state" }
                            }
                            if (operation.input is V2Append || operation.input is V2ItemEdit || operation.input is V2Toggle || operation.input is V2Order) {
                                require(note.kind == NoteKind.CHECKLIST) { "conflict_invalid_state" }
                            }
                            when (val input = operation.input) {
                                is V2Append -> {
                                    val existing = note.items.firstOrNull { it.id == input.itemId }
                                    if (existing != null) {
                                        val checkedMatches = input.checked == WireField.Absent || input.checked == WireField.Present(existing.checked)
                                        if (!existing.deleted && existing.text == input.text && checkedMatches) {
                                            commit(null)
                                            return@withLock
                                        }
                                        throw IllegalArgumentException("conflict_target_already_exists")
                                    }
                                    note.revision
                                }
                                is V2Order -> {
                                    val order = (input.order as? WireField.Present)?.value.orEmpty()
                                    val liveItemIds = note.items.filterNot { it.deleted }.map { it.id }.toSet()
                                    require(order.all { it in liveItemIds }) { "conflict_target_deleted" }
                                    note.revision
                                }
                                else -> when {
                                    parts.getOrNull(5) == "items" && parts.getOrNull(6) != null && operation.method in setOf("PATCH", "DELETE") ->
                                        requireNotNull(note.items.singleOrNull { it.id == parts[6] && !it.deleted }) { "conflict_target_deleted" }.revision
                                    parts.getOrNull(5) == "reminders" && parts.getOrNull(6) != null && operation.method in setOf("PATCH", "DELETE") -> {
                                        requireNotNull(note.reminders.singleOrNull { it.id == parts[6] && !it.deleted }) { "conflict_target_deleted" }
                                        note.revision
                                    }
                                    parts.getOrNull(5) == "attachments" && parts.getOrNull(6) != null && operation.method in setOf("PATCH", "DELETE") -> {
                                        requireNotNull(note.attachments.singleOrNull { it.id == parts[6] && !it.deleted }) { "conflict_target_deleted" }
                                        note.revision
                                    }
                                    else -> note.revision
                                }
                            }
                        }
                        NodusResourceType.TAG -> NodusJson.decode(V2Tag.serializer(),wireString(response.body)).let { tag ->
                            require(tag.id == parts[4])
                            if (tag.deleted) {
                                if (operation.input is V2OrganizationDelete) {
                                    commit(null)
                                    return@withLock
                                }
                                throw IllegalArgumentException("conflict_target_deleted")
                            }
                            tag.revision
                        }
                        NodusResourceType.NOTEBOOK -> NodusJson.decode(V2Notebook.serializer(),wireString(response.body)).let { book ->
                            require(book.id == parts[4])
                            if (book.deleted) {
                                if (operation.input is V2OrganizationDelete) {
                                    commit(null)
                                    return@withLock
                                }
                                throw IllegalArgumentException("conflict_target_deleted")
                            }
                            book.revision
                        }
                        else -> NodusJson.decode(V2Blob.serializer(),wireString(response.body)).also{require(it.id==parts[4])}.revision
                    }
                }
                commit(revision)
            }
        }
        scheduleResolution()
    }
    internal suspend fun execute():NodusExecution = execute(ignoreRetryBackoff=false)
    private suspend fun execute(ignoreRetryBackoff:Boolean):NodusExecution {
        if(!selected() || bridge.active()==null) return NodusExecution(false,listOf("inactive"))
        if(!networkAllowed()) {
            db.withTransaction { dao.integration()?.let { dao.putIntegration(it.copy(lastError="network_policy")) } }
            return NodusExecution(true,listOf("network_policy"))
        }
        return service.run(includeConflicts=true,ignoreRetryBackoff=ignoreRetryBackoff)
    }
    internal suspend fun drainUntilSettled(force:Boolean=false,maxPasses:Int=20,trigger:String=if(force) "Sync now" else "Auto sync"):NodusExecution {
        var result=execute(ignoreRetryBackoff=force)
        var passes=1
        var totalSent=result.completedRequests
        var pulledAny=result.pulledChanges
        while(passes<maxPasses && result.pending && result.retryAtMillis==null && (result.madeProgress || !result.queueScanComplete)) {
            result=execute(ignoreRetryBackoff=false)
            passes++
            totalSent+=result.completedRequests
            if(result.pulledChanges) pulledAny=true
        }
        val summary=buildList {
            if(totalSent>0) add("sent $totalSent")
            if(pulledAny) add("pulled updates")
            if(result.blocked.isNotEmpty()) add("issues: ${result.blocked.distinct().take(3).joinToString(", ")}")
            if(result.retryAtMillis!=null) add("retry scheduled")
            if(result.pending && result.blocked.isEmpty() && result.retryAtMillis==null) add("more pending")
            if(isEmpty()) add("up to date")
        }.joinToString(" | ")
        logSync(trigger, if(passes>1) "$summary ($passes passes)" else summary)
        return result
    }
    suspend fun syncIfSelected():BaseResult? = syncIfSelected(force=false)
    suspend fun syncIfSelected(force:Boolean):BaseResult? {
        if(!selected()) return null
        val result=drainUntilSettled(force=force,trigger=if(force) "Sync now" else "Sync")
        if(result.pending || result.retryAtMillis!=null) schedule()
        val state=status()
        return if(!result.pending && result.blocked.isEmpty() && state.synchronized) Success else GenericError("Nodus: pending, blocked or inactive; see synchronization settings")
    }
    suspend fun workerIfSelected():ListenableWorker.Result? = if(selected()) drainUntilSettled(force=false,trigger="Background").workerResult() else null
}
