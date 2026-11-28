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
            binding.refreshConflicts.isEnabled = !state.busy
            binding.conflictStatus.setText(when {
                state.busy -> R.string.nodus_conflicts_refreshing
                state.message != null -> R.string.nodus_conflicts_load_failed
                state.conflicts.isNotEmpty() -> if (state.status.active) R.string.nodus_conflicts_help else R.string.nodus_conflict_paused
                state.status.conflicted > 0 || state.status.conflictsLoading -> R.string.nodus_conflicts_loading
                else -> R.string.nodus_no_conflicts
            })
            binding.conflictList.removeAllViews()
            state.conflicts.forEach { conflict ->
                val row = MaterialButton(requireContext(), null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    text = listOfNotNull(conflict.title, if (conflict.resolutionPending) getString(R.string.nodus_conflict_waiting) else conflict.proposed?.take(160)).joinToString("\n")
                    isAllCaps = false
                    gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    minHeight = (64 * resources.displayMetrics.density).toInt()
                    isEnabled = !state.busy
                    setOnClickListener {
                        buildNodusConflictDialog(requireContext(), conflict, state.status.active) { apply ->
                            MaterialAlertDialogBuilder(requireContext())
                                .setMessage(if (apply) R.string.nodus_apply_warning else R.string.nodus_discard_warning)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(android.R.string.ok) { _, _ -> model.resolve(conflict.id, apply) }
                                .show()
                        }.show()
                    }
                }
                binding.conflictList.addView(row)
            }
        }
        model.conflicts()
    }
}
