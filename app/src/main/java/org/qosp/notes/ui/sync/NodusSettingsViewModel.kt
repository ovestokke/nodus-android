package org.qosp.notes.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import org.qosp.notes.R
import org.qosp.notes.data.sync.nodus.integration.NodusConnectionView
import org.qosp.notes.data.sync.nodus.integration.NodusConflictView
import org.qosp.notes.data.sync.nodus.integration.NodusController
import org.qosp.notes.data.sync.nodus.integration.NodusStatus

data class NodusSettingsState(val status:NodusStatus=NodusStatus(),val busy:Boolean=false,val pairingBusy:Boolean=false,val message:Int?=null,
    val credentialVersion:Int=0,val conflicts:List<NodusConflictView> = emptyList(),val refreshing:Boolean=false,val recording:Set<String> = emptySet(),val connections:List<NodusConnectionView> = emptyList(),val showConnections:Boolean=false)

class NodusSettingsViewModel(private val controller:NodusController):ViewModel() {
    private val mutable=MutableStateFlow(NodusSettingsState())
    val state=mutable.asStateFlow()
    private fun pairingMessage(error:Exception,pending:Boolean)=when(error.message) {
        "invalid_pairing" -> R.string.nodus_pairing_invalid
        "pairing_key_reuse" -> R.string.nodus_pairing_reused
        "pairing_throttled" -> R.string.nodus_pairing_throttled
        "pairing_recovery_required" -> R.string.nodus_pairing_recovery
        "pairing_origin_changed" -> if(pending)R.string.nodus_pairing_origin_changed else R.string.nodus_pairing_failed
        "pairing_retry_required","pairing_target_changed" -> if(pending)R.string.nodus_pairing_retry_saved else R.string.nodus_pairing_failed
        else -> when(error) {
            is UnknownHostException -> R.string.nodus_pairing_dns_failed
            is SocketTimeoutException -> R.string.nodus_pairing_timeout
            is SSLException -> R.string.nodus_pairing_tls_failed
            is ConnectException -> R.string.nodus_pairing_network_failed
            is IllegalArgumentException -> R.string.nodus_pairing_input_invalid
            else -> if(pending)R.string.nodus_pairing_failed_pending else R.string.nodus_pairing_failed
        }
    }
    private fun actionMessage(error:Exception)=when(error.message) {
        "conflict_target_deleted" -> R.string.nodus_conflict_deleted
        "trash_date_differs" -> R.string.nodus_conflict_trash_date
        "conflict_note_trashed" -> R.string.nodus_conflict_note_trashed
        "conflict_invalid_state" -> R.string.nodus_conflict_invalid_state
        "conflict_target_already_exists" -> R.string.nodus_conflict_already_exists
        "resolution_already_pending" -> R.string.nodus_conflict_resolution_pending
        else -> when(error) {
            is UnknownHostException,is SocketTimeoutException,is SSLException,is ConnectException,is IOException -> R.string.nodus_network_failed
            is IllegalArgumentException -> R.string.nodus_action_invalid
            else -> R.string.nodus_action_failed
        }
    }
    private fun action(success:Int?=null,clearToken:Boolean=false,pairing:Boolean=false,block:suspend ()->Unit) {
        if(mutable.value.busy)return
        mutable.value=mutable.value.copy(busy=true,pairingBusy=pairing,message=null)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
                val status=controller.status()
                mutable.update { it.copy(status=status,busy=false,pairingBusy=false,message=success,
                    credentialVersion=it.credentialVersion+if(clearToken)1 else 0) }
            } catch(cancel:CancellationException) { throw cancel }
            catch(error:Exception) {
                if (pairing) android.util.Log.w("NodusPairing",error.javaClass.simpleName+" at "+error.stackTrace.firstOrNull { it.className.startsWith("org.qosp.notes.") })
                val status=try {controller.status()} catch(_:Exception) {NodusStatus(issues=listOf("status_unavailable"))}
                val message=if(pairing)pairingMessage(error,status.pairingPending) else actionMessage(error)
                mutable.update { it.copy(status=status,busy=false,pairingBusy=false,message=message) }
            }
        }
    }
    private var reviewObserver: kotlinx.coroutines.Job? = null
    fun observeLocalReview(withList:Boolean=false) {
        if (reviewObserver?.isActive == true) return
        reviewObserver=viewModelScope.launch(Dispatchers.IO) {
            try {
                if (withList) controller.observeReview().collect { (status,rows) -> mutable.update { it.copy(status=status,conflicts=rows) } }
                else controller.observeStatus().collect { status -> mutable.update { it.copy(status=status) } }
            } catch(cancel:CancellationException) { throw cancel }
            catch(_:Exception) { mutable.update { it.copy(message=R.string.nodus_conflicts_load_failed) } }
        }
    }
    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            try { val status=controller.status();mutable.update { it.copy(status=status) } }
            catch(cancel:CancellationException) { throw cancel }
            catch(_:Exception) { }
        }
    }
    fun connections()=action { mutable.value=mutable.value.copy(connections=controller.retainedConnections(),showConnections=true) }
    fun consumeConnections(){mutable.value=mutable.value.copy(showConnections=false)}
    fun reviewConnection(id:String)=action(clearToken=true){controller.reviewConnection(id)}
    fun pair(origin:String,code:String)=action(R.string.nodus_paired,true,true) {controller.pair(origin,code,true)}
    fun cancelPairing()=action(R.string.nodus_pairing_cancelled,true) {controller.cancelPairing()}
    fun activate()=action {controller.activate(true)}
    fun disconnect(clear:Boolean)=action {controller.disconnect(clear)}
    fun sync() {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true, pairingBusy = false, message = null)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                controller.syncIfSelected(force = true)
                val status = controller.status()
                val msg = when {
                    status.synchronized -> R.string.nodus_sync_done
                    "network_policy" in status.issues -> R.string.nodus_sync_wifi_only
                    status.conflicted > 0 -> R.string.nodus_sync_has_conflicts
                    status.blocked > 0 || status.unknown > 0 || status.pending > 0 -> R.string.nodus_sync_incomplete
                    else -> null
                }
                mutable.update { it.copy(status = status, busy = false, pairingBusy = false, message = msg) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val status = try { controller.status() } catch (_: Exception) { NodusStatus(issues = listOf("status_unavailable")) }
                mutable.update { it.copy(status = status, busy = false, pairingBusy = false, message = actionMessage(error)) }
            }
        }
    }
    fun conflicts() {
        observeLocalReview(withList=true)
        if (mutable.value.refreshing) return
        mutable.update { it.copy(refreshing=true,message=null) }
        viewModelScope.launch(Dispatchers.IO) {
            try { controller.refreshConflicts() }
            catch(cancel:CancellationException) { throw cancel }
            catch(error:Exception) { mutable.update { it.copy(message=actionMessage(error)) } }
            finally { mutable.update { it.copy(refreshing=false) } }
        }
    }
    fun resolve(id:String,apply:Boolean) {
        if(id in mutable.value.recording) return
        mutable.update { it.copy(recording=it.recording+id,message=null) }
        viewModelScope.launch(Dispatchers.IO) {
            try { controller.resolve(id,apply,true) }
            catch(cancel:CancellationException) { throw cancel }
            catch(error:Exception) {
                android.util.Log.w("NodusConflicts", "resolve_failed apply=$apply type=${error.javaClass.simpleName} code=${error.message}")
                mutable.update { it.copy(message=actionMessage(error)) }
            }
            finally { mutable.update { it.copy(recording=it.recording-id) } }
        }
    }
    fun resolveAllKeepServer() {
        val ids = mutable.value.conflicts.filterNot { it.resolutionPending }.map { it.id }.toSet()
        if (ids.isEmpty() || mutable.value.recording.isNotEmpty()) return
        mutable.update { it.copy(recording=it.recording+ids,message=null) }
        viewModelScope.launch(Dispatchers.IO) {
            try { controller.resolveAllKeepServer(true) }
            catch(cancel:CancellationException) { throw cancel }
            catch(error:Exception) {
                android.util.Log.w("NodusConflicts", "resolve_all_failed type=${error.javaClass.simpleName} code=${error.message}")
                mutable.update { it.copy(message=actionMessage(error)) }
            }
            finally { mutable.update { it.copy(recording=it.recording-ids) } }
        }
    }
}
