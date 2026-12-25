package org.qosp.notes.ui.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.qosp.notes.R
import org.qosp.notes.databinding.FragmentNodusConflictsBinding
import org.qosp.notes.databinding.ItemNodusConflictBinding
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
        binding.swipeRefresh.setOnRefreshListener { model.conflicts() }
        binding.refreshConflicts.setOnClickListener { model.conflicts() }
        binding.keepAllServer.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setMessage(R.string.nodus_conflicts_keep_all_server_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> model.resolveAllKeepServer() }
                .show()
        }
        val inflater = LayoutInflater.from(requireContext())
        model.state.collect(viewLifecycleOwner) { state ->
            val anySyncing = state.refreshing || state.recording.isNotEmpty() || state.conflicts.any { it.resolutionPending }
            binding.conflictsProgress.visibility = if (anySyncing) View.VISIBLE else View.INVISIBLE
            binding.swipeRefresh.isRefreshing = state.refreshing && binding.swipeRefresh.isRefreshing
            binding.refreshConflicts.isEnabled = !state.refreshing

            val resolvableCount = state.conflicts.count { !it.resolutionPending }
            binding.keepAllServer.isVisible = state.status.active && resolvableCount > 1
            binding.keepAllServer.isEnabled = state.recording.isEmpty() && !state.refreshing

            val allClear = state.message == null && !state.refreshing && state.conflicts.isEmpty() &&
                state.status.conflicted == 0 && !state.status.conflictsLoading
            binding.conflictEmptyState.isVisible = allClear
            binding.conflictStatus.isVisible = !allClear
            if (!allClear) {
                binding.conflictStatus.setText(when {
                    state.message != null -> state.message
                    state.refreshing && state.conflicts.isEmpty() -> R.string.nodus_conflicts_refreshing
                    state.conflicts.isNotEmpty() -> if (state.status.active) R.string.nodus_conflicts_help else R.string.nodus_conflict_paused
                    state.status.conflicted > 0 || state.status.conflictsLoading -> R.string.nodus_conflicts_loading
                    else -> R.string.nodus_no_conflicts
                })
            }

            binding.conflictList.removeAllViews()
            state.conflicts.forEach { conflict ->
                val context = requireContext()
                val card = ItemNodusConflictBinding.inflate(inflater, binding.conflictList, false)
                val recording = conflict.id in state.recording
                val syncing = conflict.resolutionPending || recording
                val available = state.status.active && !syncing

                fun choose(client: Boolean) {
                    if (client && conflict.permanentDelete) {
                        MaterialAlertDialogBuilder(context)
                            .setMessage(R.string.nodus_confirm_purge)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(android.R.string.ok) { _, _ -> model.resolve(conflict.id, true) }
                            .show()
                    } else {
                        model.resolve(conflict.id, client)
                    }
                }

                card.conflictTitle.text = conflict.title
                card.conflictDescription.text = conflict.description
                card.conflictDescription.isVisible = conflict.description.isNotBlank()

                val hasDiff = !conflict.proposed.isNullOrBlank() || !conflict.current.isNullOrBlank()
                card.conflictDiffContainer.isVisible = !syncing && hasDiff
                if (!syncing && hasDiff) {
                    val palette = conflictDiffPalette(context)
                    card.conflictLegendServer.text = "- ${getString(R.string.nodus_conflict_label_server)}"
                    card.conflictLegendServer.setTextColor(palette.removedMarker)
                    card.conflictLegendClient.text = "+ ${getString(R.string.nodus_conflict_label_client)}"
                    card.conflictLegendClient.setTextColor(palette.addedMarker)
                    val diffLines = computeConflictDiff(conflict.current, conflict.proposed, contextLines = 1)
                    val rendered = renderConflictDiff(context, diffLines, maxLines = 8)
                    card.conflictDiffView.text = rendered.text
                    card.conflictDiffMore.isVisible = rendered.omittedLines > 0
                    if (rendered.omittedLines > 0) {
                        card.conflictDiffMore.text = getString(R.string.nodus_conflict_diff_more, rendered.omittedLines)
                    }
                    card.conflictDiffContainer.setOnClickListener {
                        buildNodusConflictDialog(context, conflict, available, ::choose).show()
                    }
                }

                card.conflictSyncingRow.isVisible = syncing
                card.conflictSyncingText.setText(R.string.nodus_conflict_syncing_short)

                card.conflictActionsRow.isVisible = !syncing
                val canUseClient = !conflict.historical && !conflict.clientUnavailable
                card.actionUseClient.isVisible = canUseClient
                card.actionUseClient.isEnabled = available
                card.actionUseClient.setOnClickListener { choose(true) }

                card.actionKeepServer.isEnabled = available
                card.actionKeepServer.setOnClickListener { choose(false) }

                card.actionCompare.isVisible = hasDiff || conflict.description.isNotBlank()
                card.actionCompare.setOnClickListener {
                    buildNodusConflictDialog(context, conflict, available, ::choose).show()
                }

                binding.conflictList.addView(card.root)
            }
        }
        model.observeLocalReview(withList = true)
        model.conflicts()
    }
}
