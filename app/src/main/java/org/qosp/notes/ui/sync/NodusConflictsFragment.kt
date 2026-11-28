package org.qosp.notes.ui.sync

import android.os.Bundle
import android.view.View
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.qosp.notes.R
import org.qosp.notes.databinding.FragmentNodusConflictsBinding
import org.qosp.notes.ui.common.BaseFragment
import org.qosp.notes.ui.utils.collect
import org.qosp.notes.ui.utils.viewBinding

/** A direct destination over the same retained conflicts and resolution commands as sync settings. */
class NodusConflictsFragment : BaseFragment(R.layout.fragment_nodus_conflicts) {
    private val binding by viewBinding(FragmentNodusConflictsBinding::bind)
    private val model: NodusSettingsViewModel by viewModel()
    override val hasMenu = false
    override val toolbar get() = binding.layoutAppBar.toolbar
    override val toolbarTitle get() = getString(R.string.nodus_nav_conflicts)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.refreshConflicts.setOnClickListener { model.conflicts() }
        model.state.collect(viewLifecycleOwner) { state ->
            binding.refreshConflicts.isEnabled = !state.refreshing
            binding.conflictStatus.setText(when {
                state.message != null -> state.message
                state.refreshing && state.conflicts.isEmpty() -> R.string.nodus_conflicts_refreshing
                state.conflicts.isNotEmpty() -> if (state.status.active) R.string.nodus_conflicts_help else R.string.nodus_conflict_paused
                state.status.conflicted > 0 || state.status.conflictsLoading -> R.string.nodus_conflicts_loading
                else -> R.string.nodus_no_conflicts
            })
            binding.conflictList.removeAllViews()
            state.conflicts.forEach { conflict ->
                val context=requireContext()
                val row=android.widget.LinearLayout(context).apply { orientation=android.widget.LinearLayout.VERTICAL }
                val available=state.status.active && !conflict.resolutionPending && conflict.id !in state.recording
                fun choose(client:Boolean) {
                    if(client && conflict.permanentDelete) MaterialAlertDialogBuilder(context)
                        .setMessage(R.string.nodus_confirm_purge).setNegativeButton(android.R.string.cancel,null)
                        .setPositiveButton(android.R.string.ok){_,_->model.resolve(conflict.id,true)}.show()
                    else model.resolve(conflict.id,client)
                }
                row.addView(android.widget.TextView(context).apply { text=conflict.title })
                if(conflict.resolutionPending || conflict.clientUnavailable || conflict.historical) row.addView(android.widget.TextView(context).apply {
                    text=if(conflict.resolutionPending) getString(R.string.nodus_conflict_waiting) else conflict.description
                })
                fun button(label:Int,enabled:Boolean,click:()->Unit) = MaterialButton(context,null,com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    setText(label); isAllCaps=false; isEnabled=enabled; setOnClickListener { click() }
                }
                if(!conflict.resolutionPending) {
                    if(!conflict.historical && !conflict.clientUnavailable) row.addView(button(R.string.nodus_apply,available){choose(true)})
                    row.addView(button(R.string.nodus_discard,available){choose(false)})
                    row.addView(button(R.string.nodus_compare_versions,true){buildNodusConflictDialog(context,conflict,available,::choose).show()})
                }
                binding.conflictList.addView(row)
            }
        }
        model.observeLocalReview(withList=true)
        model.conflicts()
    }
}
