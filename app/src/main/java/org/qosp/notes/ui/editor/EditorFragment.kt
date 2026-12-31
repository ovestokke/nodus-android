package org.qosp.notes.ui.editor

import android.app.AlarmManager
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withContext
import android.widget.Toast
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAsset
import org.qosp.notes.data.sync.nodus.integration.NodusController
import org.qosp.notes.data.sync.nodus.integration.NodusStatus
import org.qosp.notes.data.sync.nodus.integration.NodusLocalAssets
import org.qosp.notes.data.sync.nodus.integration.NodusMarkdownAttachments
import org.qosp.notes.data.sync.nodus.integration.NodusSourceRange
import org.qosp.notes.data.sync.nodus.integration.NodusMarkdownAttachment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.qosp.notes.ui.editor.markdown.MarkdownTaskLists
import org.qosp.notes.ui.editor.markdown.NoteMarkdownRenderer
import androidx.annotation.ColorInt
import androidx.appcompat.widget.Toolbar
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.marginBottom
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.clearFragmentResult
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavBackStackEntry
import androidx.lifecycle.LifecycleOwner
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_DRAG
import androidx.recyclerview.widget.ItemTouchHelper.ACTION_STATE_SWIPE
import androidx.recyclerview.widget.ItemTouchHelper.DOWN
import androidx.recyclerview.widget.ItemTouchHelper.LEFT
import androidx.recyclerview.widget.ItemTouchHelper.RIGHT
import androidx.recyclerview.widget.ItemTouchHelper.UP
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.transition.MaterialContainerTransform
import com.google.android.material.transition.MaterialSharedAxis
import io.noties.markwon.Markwon
import io.noties.markwon.editor.MarkwonEditor
import io.noties.markwon.editor.MarkwonEditorTextWatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.commonmark.node.Code
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.qosp.notes.R
import org.qosp.notes.data.export.SourceExports
import org.qosp.notes.data.export.SourceExportInput
import org.qosp.notes.data.export.SourceExportSession
import org.qosp.notes.data.export.SourceExportOutcome
import org.qosp.notes.data.export.SourceProvenance
import org.qosp.notes.data.model.Attachment
import org.qosp.notes.data.model.Note
import org.qosp.notes.data.model.NoteColor
import org.qosp.notes.data.model.NoteTask
import org.qosp.notes.databinding.FragmentEditorBinding
import org.qosp.notes.databinding.LayoutAttachmentBinding
import org.qosp.notes.preferences.DefaultEditorMode
import org.qosp.notes.ui.attachments.dialog.EditAttachmentDialog
import org.qosp.notes.ui.attachments.dialog.NodusAttachmentEditDialog
import org.qosp.notes.ui.attachments.dialog.NodusAttachmentDraftsDialog
import org.qosp.notes.ui.attachments.fromUri
import org.qosp.notes.ui.attachments.recycler.AttachmentRecyclerListener
import org.qosp.notes.ui.attachments.recycler.AttachmentsAdapter
import org.qosp.notes.ui.attachments.recycler.AttachmentsGridManager
import org.qosp.notes.ui.attachments.uri
import org.qosp.notes.ui.common.BaseDialog
import org.qosp.notes.ui.common.BaseFragment
import org.qosp.notes.ui.common.showMoveToNotebookDialog
import org.qosp.notes.ui.common.showPermanentDeleteDialog
import org.qosp.notes.ui.common.requestNoteLifecycleAction
import org.qosp.notes.ui.common.requestNoteArchiveAction
import org.qosp.notes.ui.common.requestNoteVisibilityAction
import org.qosp.notes.ui.common.requestNotePinAction
import org.qosp.notes.ui.common.requestNoteMarkdownAction
import org.qosp.notes.ui.common.requestNoteScreenAlwaysOnAction
import org.qosp.notes.ui.editor.dialog.InsertHyperlinkDialog
import org.qosp.notes.ui.editor.dialog.InsertImageDialog
import org.qosp.notes.ui.editor.dialog.InsertTableDialog
import org.qosp.notes.ui.editor.markdown.MarkdownSpan
import org.qosp.notes.ui.editor.markdown.applyTo
import org.qosp.notes.ui.editor.markdown.insertMarkdown
import org.qosp.notes.ui.editor.markdown.toggleCheckmarkCurrentLine
import org.qosp.notes.ui.media.MediaActivity
import org.qosp.notes.ui.recorder.RECORDED_ATTACHMENT
import org.qosp.notes.ui.recorder.RECORD_CODE
import org.qosp.notes.ui.recorder.RecordAudioDialog
import org.qosp.notes.ui.reminders.EditReminderDialog
import org.qosp.notes.ui.tasks.TaskRecyclerListener
import org.qosp.notes.ui.tasks.TaskViewHolder
import org.qosp.notes.ui.tasks.TasksAdapter
import org.qosp.notes.ui.utils.ChooseFilesContract
import org.qosp.notes.ui.utils.TakePictureContract
import org.qosp.notes.ui.utils.collect
import org.qosp.notes.ui.utils.dp
import org.qosp.notes.ui.utils.getDimensionAttribute
import org.qosp.notes.ui.utils.getDrawableCompat
import org.qosp.notes.ui.utils.hideKeyboard
import org.qosp.notes.ui.utils.handleEditorNextAction
import org.qosp.notes.ui.utils.liftAppBarOnScroll
import org.qosp.notes.ui.utils.navigateSafely
import org.qosp.notes.ui.utils.requestFocusAndKeyboard
import org.qosp.notes.ui.utils.resId
import org.qosp.notes.ui.utils.resolveAttribute
import org.qosp.notes.ui.utils.shareAttachment
import org.qosp.notes.ui.utils.formatNoteForShare
import org.qosp.notes.ui.utils.shareNote
import org.qosp.notes.ui.utils.setHttpLinkText
import org.qosp.notes.ui.utils.viewBinding
import org.qosp.notes.ui.utils.views.BottomSheet
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService

/** Finish the currently visible composing text; future/native IME delivery remains a separate boundary. */
internal fun finishLocalEditorInput(view: View?) {
    view?.onCreateInputConnection(EditorInfo())?.finishComposingText()
    view?.clearFocus()
    view?.hideKeyboard()
}

internal fun isEditorBackOriginCurrent(
    originView: View, originOwner: LifecycleOwner, originEntry: NavBackStackEntry?,
    currentView: View?, currentOwner: LifecycleOwner?, currentEntry: NavBackStackEntry?,
): Boolean = originEntry != null && originView === currentView && originOwner === currentOwner && originEntry === currentEntry

private typealias Data = EditorViewModel.Data

class EditorFragment : BaseFragment(R.layout.fragment_editor) {
    private val binding by viewBinding(FragmentEditorBinding::bind)
    private val model: EditorViewModel by viewModel()

    private val args: EditorFragmentArgs by navArgs()
    private var snackbar: Snackbar? = null
    private var mainMenu: Menu? = null
    private var contentHasFocus: Boolean = false
    private var isNoteDeleted: Boolean = false
    private var markwonTextWatcher: TextWatcher? = null
    private var markdownExecutor: ExecutorService? = null
    private var pendingPreviewNote: Note? = null
    private var pendingPreviewToggle: Pair<Long, String>? = null
    private var boundNoteId: Long = 0L
    private var boundTitle: String? = null
    private var boundContent: String? = null
    private var boundTasks: List<NoteTask>? = null
    private var onBackPressHandled: Boolean = false

    @ColorInt
    private var backgroundColor: Int = Color.TRANSPARENT
    private var data = Data()

    private var nextTaskId: Long = 0L
    private var isList: Boolean = false
    private var isFirstLoad: Boolean = true
    private var formatter: DateTimeFormatter? = null

    private lateinit var attachmentsAdapter: AttachmentsAdapter
    private lateinit var tasksAdapter: TasksAdapter

    val markwon: Markwon by inject()

    val markwonEditor: MarkwonEditor by inject()
    private val noteMarkdown: NoteMarkdownRenderer by inject()
    private val localAssets: NodusLocalAssets by inject()
    private val nodusController: NodusController by inject()
    private var pendingNodusAsset: NodusLocalAsset? = null
    private var preparingNodusAsset = false
    private val markdownAttachments:NodusMarkdownAttachments by inject()
    private var preparingNodusInsertion=false
    private var localSourceWrite: Job? = null
    private var localSourceWriteFailed = false
    private var localSourceSubmission: Pair<Long, Deferred<String>>? = null
    private val sourceExports:SourceExports by inject()
    private val sourceExportSession by lazy{SourceExportSession(sourceExports)}
    private var preparingSourceExport=false
    private fun exportSourceSnapshot() {
        val note=data.note ?: return
        if(note.isList || !data.nodusSelected || preparingSourceExport || sourceExportSession.pendingId!=null)return
        // Capture NOW, before either confirmation/picker or any suspension. Never call save/update/sync.
        val editor=if(model.inEditMode)binding.editTextTitle.text.toString() to binding.editTextContent.text.toString() else null
        val input=SourceExportInput.select(note.id,note.title,note.content,editor)
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.nodus_source_export)
            .setMessage(if(input.provenance==SourceProvenance.EDITOR)R.string.nodus_source_editor_provenance else R.string.nodus_source_room_provenance)
            .setNegativeButton(android.R.string.cancel,null).setPositiveButton(R.string.nodus_source_export_confirm){_,_->
                if(preparingSourceExport || sourceExportSession.pendingId!=null)return@setPositiveButton
                preparingSourceExport=true
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val snapshot=sourceExports.capture(input)
                        sourceExportSession.bind(snapshot.id)
                        exportSource.launch(snapshot.suggestedName)
                    } catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){
                        sourceExportSession.complete(null) // Release only the picker binding; retained snapshot/input are untouched.
                        context?.let{Toast.makeText(it,R.string.nodus_source_capture_failed,Toast.LENGTH_LONG).show()}
                    }
                    finally {preparingSourceExport=false}
                }
            }.show()
    }

    private val saveNodusAsset = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val asset = pendingNodusAsset
        pendingNodusAsset = null
        if (uri != null) lifecycleScope.launch {
            val result = try {
                requireNotNull(asset)
                val resolver = requireContext().contentResolver
                withContext(Dispatchers.IO) {
                    localAssets.open(asset).use { input ->
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { output -> input.copyTo(output) }
                    }
                }
                R.string.nodus_asset_exported
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { R.string.nodus_asset_export_failed }
            if (isAdded) Toast.makeText(requireContext(), result, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveInlineAsset(noteId: Long, destination: String) {
        if (pendingNodusAsset != null || preparingNodusAsset) return
        preparingNodusAsset = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val asset = localAssets.resolve(noteId, destination, inlineImage = false)
                pendingNodusAsset = asset
                val name = asset.fileName.substringAfterLast('/').substringAfterLast('\\')
                    .filterNot { it.isISOControl() }.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "attachment"
                saveNodusAsset.launch(name)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                pendingNodusAsset = null
                if (isAdded) Toast.makeText(requireContext(), R.string.nodus_asset_unavailable, Toast.LENGTH_LONG).show()
            } finally { preparingNodusAsset = false }
        }
    }

    override val hasDefaultAnimation = false
    override val toolbar: Toolbar
        get() = binding.toolbar

    private val requestMediaLauncher = registerForActivityResult(ChooseFilesContract) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult

        val attachments = uris.map {
            requireContext().contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Attachment.fromUri(requireContext(), it)
        }

        model.insertAttachments(*attachments.toTypedArray())
    }

    private val takePhotoLauncher = registerForActivityResult(TakePictureContract) { saved ->
        if (!saved) return@registerForActivityResult
        val uri = activityModel.tempPhotoUri ?: return@registerForActivityResult

        model.insertAttachments(Attachment.fromUri(requireContext(), uri))
        activityModel.tempPhotoUri = null
    }

    // Append after existing launchers so their ActivityResult registration order stays stable.
    private val exportSource=registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")){uri->
        val destinationContext=context?.applicationContext
        lifecycleScope.launch {
            val result=sourceExportSession.complete(if(uri==null)null else {
                {
                    requireNotNull(destinationContext)
                    require(uri.scheme=="content" && android.provider.DocumentsContract.isDocumentUri(destinationContext,uri))
                    requireNotNull(destinationContext.contentResolver.openOutputStream(uri,"wt"))
                }
            })
            val message=when(result.outcome) {
                SourceExportOutcome.EXPORTED->R.string.nodus_source_exported
                SourceExportOutcome.CANCELLED->R.string.nodus_source_cancelled
                SourceExportOutcome.UNAVAILABLE->R.string.nodus_source_unavailable
                SourceExportOutcome.WRITE_FAILED->R.string.nodus_source_write_failed
            }
            context?.let{Toast.makeText(it,message,Toast.LENGTH_LONG).show()}
        }
    }

    private val itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(UP or DOWN, LEFT or RIGHT) {
        override fun isLongPressDragEnabled() = false

        override fun isItemViewSwipeEnabled() = model.inEditMode

        override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder) = 0.5F

        override fun getSwipeEscapeVelocity(defaultValue: Float) = 3 * defaultValue

        override fun getSwipeVelocityThreshold(defaultValue: Float) = defaultValue / 3

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            binding.scrollView.findFocus()?.clearFocus()
            tasksAdapter.tasks.removeAt(viewHolder.bindingAdapterPosition)
            model.updateTaskList(tasksAdapter.tasks)
            tasksAdapter.notifyItemRemoved(viewHolder.bindingAdapterPosition)
            tasksAdapter.notifyItemRangeChanged(viewHolder.bindingAdapterPosition, tasksAdapter.tasks.size - 1)
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            tasksAdapter.moveItem(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
            return true
        }

        override fun onChildDraw(
            c: Canvas,
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            actionState: Int,
            isCurrentlyActive: Boolean,
        ) {
            when (actionState) {
                ACTION_STATE_DRAG -> {
                    val top = viewHolder.itemView.top + dY
                    val bottom = top + viewHolder.itemView.height
                    if (top > 0 && bottom < recyclerView.height) {
                        super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
                    }
                }

                ACTION_STATE_SWIPE -> {
                    val newDx = dX / 3
                    val p = Paint().apply { color = context?.resolveAttribute(R.attr.colorTaskSwipe) ?: Color.RED }
                    val itemView = viewHolder.itemView
                    val icon = context?.getDrawableCompat(R.drawable.ic_indicator_delete_task)?.toBitmap()
                    val height = itemView.bottom - itemView.top
                    val size = (24).dp(requireContext())

                    if (dX < 0) {
                        val background = RectF(
                            itemView.right.toFloat() + newDx,
                            itemView.top.toFloat(),
                            itemView.right.toFloat(),
                            itemView.bottom.toFloat()
                        )
                        c.drawRect(background, p)

                        val iconRect = RectF(
                            background.right - size - 16.dp(requireContext()),
                            background.top + (height - size) / 2,
                            background.right - 16.dp(requireContext()),
                            background.bottom - (height - size) / 2,
                        )
                        if (icon != null) c.drawBitmap(icon, null, iconRect, p)
                    } else if (dX > 0) {
                        val background = RectF(
                            itemView.left.toFloat(),
                            itemView.top.toFloat(),
                            newDx,
                            itemView.bottom.toFloat()
                        )
                        c.drawRect(background, p)
                        val iconRect = RectF(
                            background.left + 16.dp(requireContext()),
                            background.top + (height - size) / 2,
                            background.left + size + 16.dp(requireContext()),
                            background.bottom - (height - size) / 2,
                        )
                        if (icon != null) c.drawBitmap(icon, null, iconRect, p)
                    }
                    return super.onChildDraw(c, recyclerView, viewHolder, newDx, dY, actionState, isCurrentlyActive)
                }
            }
        }

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)

            (viewHolder as TaskViewHolder?)?.let { vh ->
                vh.taskBackgroundColor = backgroundColor
                vh.isBeingMoved = true
            }
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            (viewHolder as TaskViewHolder?)?.let {
                if (it.isBeingMoved) it.isBeingMoved = false
            }
            model.updateTaskList(tasksAdapter.tasks)
        }
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sourceExportSession.restore(savedInstanceState?.getString("SOURCE_EXPORT_REQUEST"))
        sharedElementEnterTransition = MaterialContainerTransform().apply {
            drawingViewId = R.id.nav_host_fragment
            duration = 180L
            scrimColor = Color.TRANSPARENT

            requireContext().resolveAttribute(R.attr.colorBackground)?.let { setAllContainerColors(it) }
        }
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.Z, true).apply { duration = 180L }

        postponeEnterTransition()
    }

    override fun onSaveInstanceState(outState:Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("SOURCE_EXPORT_REQUEST",sourceExportSession.pendingId)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        data = Data()
        isFirstLoad = true
        pendingPreviewNote = null
        pendingPreviewToggle = null
        boundNoteId = 0L
        boundTitle = null
        boundContent = null
        boundTasks = null

        if (model.isNotInitialized) {
            model.initialize(
                noteId = args.noteId,
                newNoteTitle = args.newNoteTitle,
                newNoteContent = args.newNoteContent,
                newNoteAttachments = args.newNoteAttachments?.toList() ?: emptyList(),
                newNoteIsList = args.newNoteIsList,
                newNoteNotebookId = args.newNoteNotebookId.takeIf { it > 0L }
            )
        }

        setupAttachmentsRecycler()
        setupTasksRecycler()
        observeData()
        observeSaveStatus()
        setupEditTexts()
        setupMarkdown()
        setupListeners()

        toolbar.setTitleTextColor(requireContext().resolveAttribute(R.attr.colorNoteText) ?: Color.BLACK)
        ViewCompat.setTransitionName(binding.root, args.transitionName)
        binding.scrollView.liftAppBarOnScroll(
            binding.layoutAppBar,
            requireContext().resources.getDimension(R.dimen.app_bar_elevation)
        )

        setFragmentResultListener(RECORD_CODE) { _, bundle ->
            val attachment = bundle.getParcelable<Attachment>(RECORDED_ATTACHMENT) ?: return@setFragmentResultListener
            model.insertAttachments(attachment)
        }

        setFragmentResultListener(MARKDOWN_DIALOG_RESULT) { _, bundle ->
            val markdown = bundle.getString(MARKDOWN_DIALOG_RESULT) ?: return@setFragmentResultListener
            binding.editTextContent.apply {
                if (selectedText?.isNotEmpty() == true) {
                    text?.replace(selectionStart, selectionEnd, "")
                }
                text?.insert(selectionStart, markdown)
            }
        }

        binding.fabChangeMode.setOnClickListener {
            updateEditMode(!model.inEditMode)
            if (model.inEditMode) requestFocusForFields(true) else view.hideKeyboard()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        inflater.inflate(R.menu.editor_top, menu)
        this.mainMenu = menu

        lifecycleScope.launch {
            model.data.first().note?.let { setupMenuItems(it, it.reminders.isNotEmpty()) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        data.note?.let { note ->
            when (item.itemId) {
                R.id.action_convert_note -> {
                    if (note.isList) model.toTextNote() else model.toList()
                }

                R.id.action_archive_note -> {
                    requestArchiveAfterLocalWrites(note,!note.isArchived)
                }

                R.id.action_delete_note -> requestLifecycleAfterLocalWrites(note,true)

                R.id.action_restore_note -> requestLifecycleAfterLocalWrites(note,false)

                R.id.action_delete_permanently_note -> showPermanentDeleteAfterLocalWrites(note)

                R.id.action_view_tags -> {
                    findNavController().navigateSafely(
                        EditorFragmentDirections.actionEditorToTags().setNoteId(note.id)
                    )
                }

                R.id.action_view_reminders -> {
                    showRemindersDialog(note)
                }

                R.id.action_pin_note -> {
                    requestPinAfterLocalWrites(note)
                }

                R.id.action_change_mode -> {
                    updateEditMode(!model.inEditMode)
                    if (model.inEditMode) requestFocusForFields(true) else view?.hideKeyboard()
                    setupMenuItems(note, note.reminders.isNotEmpty())
                }

                R.id.action_hide_note -> {
                    requestVisibilityAfterLocalWrites(note,!note.isHidden)
                }

                R.id.action_do_not_sync -> {
                    if (note.isLocalOnly) activityModel.makeNotesSyncable(note) else activityModel.makeNotesLocal(note)
                }

                R.id.action_change_color -> {
                    showColorChangeDialog()
                }

                R.id.action_export_source -> exportSourceSnapshot()

                R.id.action_export_note -> {
                    activityModel.notesToBackup = setOf(note)
                    exportNotesLauncher.launch(null)
                }

                R.id.action_share -> {
                    shareNote(requireContext(), currentNoteForShare(note))
                }

                R.id.action_nodus_attachment_order -> NodusAttachmentEditDialog.order(note.id).show(parentFragmentManager,"attachment-order")
                R.id.action_nodus_attachment_drafts -> NodusAttachmentDraftsDialog.build(note.id).show(parentFragmentManager,"attachment-drafts")
                R.id.action_nodus_attachment_insert -> showNodusAttachmentPicker()

                R.id.action_attach_file -> {
                    requestMediaLauncher.launch(null)
                }

                R.id.action_take_photo -> {
                    lifecycleScope.launch {
                        runCatching {
                            takePhotoLauncher.launch(activityModel.createImageFile())
                        }.getOrElse { Log.e(TAG, "Cannot launch camera app", it) }
                    }
                }

                R.id.action_record_audio -> {
                    clearFragmentResult(RECORD_CODE)
                    RecordAudioDialog().show(parentFragmentManager, null)
                }

                R.id.action_enable_disable_markdown -> requestMarkdownAfterLocalWrites(note,!note.isMarkdownEnabled)

                R.id.action_screen_always_on -> requestScreenAlwaysOnAfterLocalWrites(note,!note.screenAlwaysOn)

                R.id.action_uncheck_all_tasks -> {
                    uncheckAllTasks()
                    true
                }

                R.id.action_remove_all_checked_tasks -> {
                    removeAllCheckedTasks()
                    true
                }

                else -> false
            }
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onStart() {
        super.onStart()
        nodusController.onEditorStarted()
    }

    override fun onStop() {
        nodusController.onEditorStopped()
        super.onStop()
    }

    override fun onPause() {
        model.selectedRange = with(binding.editTextContent) { selectionStart to selectionEnd }
        super.onPause()
    }

    override fun onDestroyView() {
        snackbar?.dismiss()
        snackbar = null
        mainMenu = null
        view?.findViewById<TextView>(R.id.edit_text_content)?.removeTextChangedListener(markwonTextWatcher)
        markwonTextWatcher = null
        markdownExecutor?.shutdownNow()
        markdownExecutor = null
        pendingPreviewNote = null
        pendingPreviewToggle = null
        itemTouchHelper.attachToRecyclerView(null)
        attachmentsAdapter.listener = null
        tasksAdapter.listener = null
        setupScreenAlwaysOn(false)
        super.onDestroyView()
    }

    private fun jumpToNextTaskOrAdd(fromPosition: Int) {
        val next = tasksAdapter.tasks.getOrNull(fromPosition + 1)
        if (next == null || next.content.isNotEmpty()) {
            addTask(fromPosition + 1)
            return
        }
        (binding.recyclerTasks.findViewHolderForAdapterPosition(fromPosition + 1) as TaskViewHolder).requestFocus()
    }

    private fun setupTasksRecycler() {
        tasksAdapter = TasksAdapter(
            false,
            object : TaskRecyclerListener {
                override fun onDrag(viewHolder: TaskViewHolder) {
                    itemTouchHelper.startDrag(viewHolder)
                }

                override fun onTaskStatusChanged(position: Int, isDone: Boolean) {
                    updateTask(position = position, isDone = isDone)
                }

                override fun onTaskContentChanged(position: Int, content: String) {
                    updateTask(position = position, content = content)
                }

                override fun onNext(position: Int) {
                    jumpToNextTaskOrAdd(position)
                }
            },
        )

        binding.recyclerTasks.apply {
            isVisible = true
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            adapter = tasksAdapter
            itemTouchHelper.attachToRecyclerView(this)
        }
    }

    private fun setupAttachmentsRecycler() = with(binding) {
        // Create the adapter
        val listener = object : AttachmentRecyclerListener {
            override fun onItemClick(position: Int, viewBinding: LayoutAttachmentBinding) {
                if ((data.note?.id ?: 0L) <= 0L) return
                val attachment = attachmentsAdapter.getItemAtPosition(position)

                if (data.openMediaInternally) {
                    startActivity(
                        Intent(requireContext(), MediaActivity::class.java).apply {
                            putExtra(MediaActivity.ATTACHMENT, attachment)
                        }
                    )
                } else {
                    Intent(Intent.ACTION_VIEW).apply {
                        data = attachment.uri(requireContext()) ?: return@apply
                        flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        startActivity(this)
                    }
                }
            }

            override fun onLongClick(position: Int, viewBinding: LayoutAttachmentBinding): Boolean {
                if (data.note?.isDeleted == true || (data.note?.id ?: 0L) <= 0L) return false

                data.note?.id?.let { noteId ->
                    val attachment = attachmentsAdapter.getItemAtPosition(position)

                    BottomSheet.show(attachment.description, parentFragmentManager) {
                        val expectedNodus=data.nodusSelected
                        val sharedNodus=expectedNodus && data.note?.isLocalOnly==false
                        action(if(sharedNodus)R.string.nodus_attachment_details else R.string.attachments_edit_description, R.drawable.ic_pencil) {
                            if(sharedNodus)attachment.localKey?.let{NodusAttachmentEditDialog.metadata(noteId,it).show(parentFragmentManager,"attachment-details")}
                                ?: Toast.makeText(requireContext(),R.string.nodus_asset_unavailable,Toast.LENGTH_LONG).show()
                            else EditAttachmentDialog.build(noteId, attachment,expectedNodus).show(parentFragmentManager, null)
                        }
                        action(R.string.action_delete, R.drawable.ic_bin) {
                            model.deleteAttachment(attachment)
                        }
                        action(R.string.action_share, R.drawable.ic_share) {
                            shareAttachment(requireContext(), attachment)
                        }
                    }
                }
                return true
            }
        }

        attachmentsAdapter = AttachmentsAdapter(listener)
        // Configure the recycler view
        recyclerAttachments.apply {
            layoutManager = AttachmentsGridManager(requireContext())
            adapter = attachmentsAdapter
        }
    }

    private fun setMarkdownToolbarVisibility(note: Note? = data.note) = with(binding) {
        if (note == null) return@with

        containerBottomToolbar.isVisible = !isList && note.isMarkdownEnabled && model.inEditMode && contentHasFocus

        scrollView.updateLayoutParams<ConstraintLayout.LayoutParams> {
            val actionBarSize = requireContext().getDimensionAttribute(R.attr.actionBarSize) ?: 0
            bottomMargin = when {
                containerBottomToolbar.isVisible -> actionBarSize
                else -> 0
            }
        }
    }

    private fun setupEditTexts() = with(binding) {
        editTextTitle.apply {
            imeOptions = EditorInfo.IME_ACTION_NEXT
            setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)

            setOnEditorActionListener { field, actionId, event ->
                handleEditorNextAction(field, actionId, event) {
                    if (data.note?.isList == true) jumpToNextTaskOrAdd(-1)
                    else editTextContent.requestFocusAndKeyboard()
                }
            }

            doOnTextChanged { text, _, _, _ ->
                // Only listen for meaningful changes
                if (data.note == null) {
                    return@doOnTextChanged
                }

                model.setNoteTitle(if (data.nodusSelected || model.hasNodusExitWork) text.toString() else text.toString().trim())
            }
        }

        editTextContent.apply {
            enableUndoRedo(this@EditorFragment)
            setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
            doOnTextChanged { text, _, _, _ ->
                // Only listen for meaningful changes, we do not care about empty text
                if (data.note == null) {
                    return@doOnTextChanged
                }

                model.setNoteContent(if (data.nodusSelected || model.hasNodusExitWork) text.toString() else text.toString().trim())
            }
            setOnFocusChangeListener { _, hasFocus ->
                contentHasFocus = hasFocus
                setMarkdownToolbarVisibility()
            }


            addTextChangedListener(object : TextWatcher {
                var changedText = ""
                private val listRegex = Regex("^((\\s*)([\\-+*] +)).*")
                private val checkRegex = Regex("^((\\s*)[-+*] *\\[([ xX])] +).*")
                private val numListRegex = Regex("((\\s*)([1-9][0-9]*)[.] +).*")
                private val indentedLine = Regex("((\\s+)).*")

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    changedText = s?.substring(start, start + count).toString()
                }

                override fun afterTextChanged(s: Editable?) {
                    if (changedText.endsWith('\n')) {
                        val txt = text ?: return
                        val prevLine = txt.lines().getOrNull(currentLineIndex - 1) ?: return
                        when {
                            prevLine.matches(checkRegex) -> nextListLine(checkRegex, prevLine, txt, "- [ ] ")
                            prevLine.matches(listRegex) -> nextListLine(listRegex, prevLine, txt)
                            prevLine.matches(numListRegex) -> {
                                val nextNum = numListRegex.find(prevLine)?.groupValues?.get(3)?.toInt()?.inc() ?: 1
                                nextListLine(numListRegex, prevLine, txt, "$nextNum. ")
                            }

                            prevLine.matches(indentedLine) -> nextListLine(indentedLine, prevLine, txt)
                        }
                    }
                }

                private fun nextListLine(regex: Regex, line: String, text: Editable, suffix: String? = null) {
                    val groups = regex.find(line)?.groupValues
                    val matchedLine = groups?.getOrNull(1) ?: ""
                    if (matchedLine == line) {
                        text.delete(currentLineStartPos - line.length - 1, currentLineStartPos - 1)
                    } else {
                        val indent = groups?.getOrNull(2) ?: ""
                        text.insert(currentLineStartPos, "$indent${suffix ?: groups?.getOrNull(3) ?: ""}")
                    }
                }
            })

            setOnCanUndoRedoListener { canUndo, canRedo ->
                binding.bottomToolbar.menu?.run {
                    findItem(R.id.action_undo).isEnabled = canUndo
                    findItem(R.id.action_redo).isEnabled = canRedo
                }
            }
        }

        // Used to clear focus and hide the keyboard when touching outside of the edit texts
        linearLayout.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) root.hideKeyboard()
        }
    }

    private fun setupMenuItems(note: Note, hasReminders: Boolean) = mainMenu?.run {
        // Row-dependent commands cannot create an empty note as a side effect.
        for (index in 0 until size()) {
            val item = getItem(index)
            item.isEnabled = note.id > 0L || when (item.itemId) {
                R.id.action_change_color, R.id.action_attach_file, R.id.action_take_photo, R.id.action_record_audio -> true
                R.id.action_convert_note -> !model.isCreatingDraft
                R.id.action_share -> formatNoteForShare(currentNoteForShare(note)) != null
                else -> false
            }
        }
        findItem(R.id.action_restore_note)?.isVisible = note.isDeleted
        findItem(R.id.action_delete_permanently_note)?.isVisible = note.isDeleted
        findItem(R.id.action_delete_note)?.isVisible = !note.isDeleted
        findItem(R.id.action_view_tags)?.isVisible = !note.isDeleted
        findItem(R.id.action_change_color)?.isVisible = !note.isDeleted
        findItem(R.id.action_export_source)?.isVisible=data.nodusSelected && data.isInitialized && !note.isList
        findItem(R.id.action_attach_file)?.isVisible = !note.isDeleted
        findItem(R.id.action_nodus_attachment_order)?.isVisible=data.nodusSelected && !note.isLocalOnly && !note.isDeleted && note.attachments.isNotEmpty()
        findItem(R.id.action_nodus_attachment_drafts)?.isVisible=data.nodusSelected
        findItem(R.id.action_nodus_attachment_insert)?.isVisible=data.nodusSelected && !note.isLocalOnly && !note.isDeleted && !note.isList && note.isMarkdownEnabled && model.inEditMode
        findItem(R.id.action_record_audio)?.isVisible = !note.isDeleted
        findItem(R.id.action_take_photo)?.isVisible = !note.isDeleted
        findItem(R.id.action_convert_note)?.apply {
            title =
                if (note.isList) getString(R.string.action_convert_to_note) else getString(R.string.action_convert_to_list)
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_change_mode)?.apply {
            icon = null
            setTitle(if (model.inEditMode) R.string.nodus_preview else R.string.nodus_edit)
            isVisible = !data.showFabChangeMode && !note.isDeleted && !hasNoteEmptyContent(note)
        }

        findItem(R.id.action_pin_note)?.apply {
            setIcon(if (note.isPinned) R.drawable.ic_pin_filled else R.drawable.ic_pin)
            setTitle(if (note.isPinned) R.string.action_unpin else R.string.action_pin)
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_view_reminders)?.apply {
            setIcon(if (hasReminders) R.drawable.ic_bell_filled else R.drawable.ic_bell)
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_archive_note)?.apply {
            title = if (note.isArchived) getString(R.string.action_unarchive) else getString(R.string.action_archive)
            setIcon(if (note.isArchived) R.drawable.ic_unarchive else R.drawable.ic_archive_action)
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_enable_disable_markdown)?.apply {
            title =
                if (note.isMarkdownEnabled) getString(R.string.action_disable_markdown) else getString(R.string.action_enable_markdown)
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_hide_note)?.apply {
            isChecked = note.isHidden
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_do_not_sync)?.apply {
            isChecked = note.isLocalOnly
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_screen_always_on)?.apply {
            isChecked = note.screenAlwaysOn
            isVisible = !note.isDeleted
        }

        findItem(R.id.action_uncheck_all_tasks)?.apply {
            isVisible = note.isList && !note.isDeleted
        }

        findItem(R.id.action_remove_all_checked_tasks)?.apply {
            isVisible = note.isList && !note.isDeleted
        }
    }

    private fun observeSaveStatus() {
        val sync = model.data.map { it.nodusSelected }.distinctUntilChanged().flatMapLatest { selected ->
            if (!selected) flowOf(null)
            else nodusController.observeStatus().map<NodusStatus, NodusStatus?> { it }.catch { error ->
                Log.w(TAG, "editor_sync_status_unavailable (${error.javaClass.simpleName})")
                emit(null)
            }
        }
        combine(model.localSaveState, model.data, sync) { local, editor, remote ->
            editor.note?.let { editorSaveStatus(local, !editor.nodusSelected || it.isLocalOnly, remote) }
        }.collect(viewLifecycleOwner) { message ->
            data.note?.takeIf { it.id == 0L }?.let { setupMenuItems(it, false) }
            binding.saveStatus.isVisible = message != null
            message?.let {
                binding.saveStatus.setText(it)
                requireContext().resolveAttribute(if (it == R.string.nodus_editor_save_failed) R.attr.colorError else android.R.attr.textColorSecondary)
                    ?.let(binding.saveStatus::setTextColor)
            }
        }
    }

    private fun observeData() = with(binding) {
        model.data.collect(viewLifecycleOwner) { data ->
            if (data.note == null && data.isInitialized) {
                return@collect run { findNavController().navigateUp() }
            }

            if (!data.isInitialized || data.note == null) return@collect

            this@EditorFragment.data = data

            val isConverted = data.note.isList != isList
            val isMarkdownEnabled = data.note.isMarkdownEnabled
            val (dateFormat, timeFormat) = data.dateTimeFormats
            val screenAlwaysOn = data.note.screenAlwaysOn

            isList = data.note.isList
            isNoteDeleted = data.note.isDeleted
            toolbar.setTitle(if (isList) R.string.nodus_note_checklist else R.string.nodus_note_text)

            if (isMarkdownEnabled) {
                enableMarkdownTextWatcher()
            } else {
                disableMarkdownTextWatcher()
            }

            setupScreenAlwaysOn(screenAlwaysOn)

            // Update Title and Content only the first the since they are EditTexts
            if (isFirstLoad) {

                if (data.defaultEditorMode == DefaultEditorMode.EDIT) {
                    model.inEditMode = true
                }

                // apply font size preference
                if (data.editorFontSize != -1) { // is customised
                    val fontSizeFloat = data.editorFontSize.toFloat()

                    textViewTitlePreview.textSize = fontSizeFloat
                    textViewContentPreview.textSize = fontSizeFloat

                    editTextTitle.textSize = fontSizeFloat
                    editTextContent.textSize = fontSizeFloat

                    if (isList) {
                        tasksAdapter.setFontSize(fontSizeFloat)
                    }
                }

                val initialTitle = model.localTitleInput(data.note.id) ?: data.note.title
                val initialContent = model.localContentInput(data.note.id) ?: data.note.content
                val initialTasks = model.localTaskInput(data.note.id) ?: data.note.taskList
                boundNoteId = data.note.id
                boundTitle = initialTitle
                boundContent = initialContent
                boundTasks = initialTasks

                editTextTitle.withoutTextWatchers {
                    setText(initialTitle)
                }

                when {
                    isList -> tasksAdapter.submitList(initialTasks)
                    else -> {
                        // Populate before focus/keyboard; a deferred initial bind could replace early typing.
                        editTextContent.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
                            setText(initialContent)
                        }
                        val (selStart, selEnd) = model.selectedRange
                        if (selStart in 0..editTextContent.length() && selEnd in 0..editTextContent.length()) {
                            editTextContent.setSelection(selStart, selEnd)
                        }
                    }
                }

                nextTaskId = data.note.taskList.maxOfOrNull { it.id }?.plus(1) ?: 0L
            } else if (!isConverted) {
                if (boundNoteId == 0L && data.note.id > 0L) boundNoteId = data.note.id
                if (data.note.id == boundNoteId) {
                    // Reflect synced remote updates in Edit mode when the user has not typed over them locally.
                    val visibleTitle = editTextTitle.text?.toString().orEmpty()
                    if (visibleTitle == data.note.title) {
                        boundTitle = data.note.title
                    } else if (data.note.title != boundTitle && !model.hasActiveTitleWrite(data.note.id) && visibleTitle == boundTitle) {
                        val sel = editTextTitle.selectionStart.coerceIn(0, data.note.title.length)
                        editTextTitle.withoutTextWatchers {
                            setText(data.note.title)
                            setSelection(sel)
                        }
                        boundTitle = data.note.title
                    }
                    if (!isList) {
                        val visibleContent = editTextContent.text?.toString().orEmpty()
                        if (visibleContent == data.note.content) {
                            boundContent = data.note.content
                        } else if (data.note.content != boundContent && !model.hasActiveContentWrite(data.note.id) && visibleContent == boundContent) {
                            val sel = editTextContent.selectionStart.coerceIn(0, data.note.content.length)
                            editTextContent.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
                                setText(data.note.content)
                                setSelection(sel)
                            }
                            boundContent = data.note.content
                        }
                    } else if (data.note.taskList != boundTasks && !model.hasActiveTaskWrite(data.note.id) && tasksAdapter.tasks == boundTasks) {
                        tasksAdapter.submitList(data.note.taskList)
                        boundTasks = data.note.taskList
                    }
                }
            }

            // We only want to update the task list when the user converts the note from text to list
            if (isConverted) {

                if (data.editorFontSize != -1) {
                    tasksAdapter.setFontSize(data.editorFontSize.toFloat())
                }

                val convertedTasks = model.localTaskInput(data.note.id) ?: data.note.taskList
                val convertedContent = model.localContentInput(data.note.id) ?: data.note.content
                boundNoteId = data.note.id
                boundContent = convertedContent
                boundTasks = convertedTasks
                tasksAdapter.tasks.clear()
                tasksAdapter.notifyDataSetChanged()
                tasksAdapter.submitList(convertedTasks)
                editTextContent.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
                    setText(convertedContent)
                }
            }
            recyclerTasks.isVisible = isList

            updateEditMode(note = data.note)

            // Must be called after updateEditMode since that method changes the visibility of the inputs
            if (isFirstLoad) requestFocusForFields()

            // Also set text of preview textviews
            textViewTitlePreview.text = data.note.title.ifEmpty { getString(R.string.indicator_untitled) }

            renderPreview(data.note)

            setupMenuItems(data.note, data.note.reminders.isNotEmpty())

            // Update notebook indicator
            val notebookIcon = requireContext().getDrawableCompat(R.drawable.ic_notebook)?.apply {
                val size = 16.dp(requireContext())
                setBounds(0, 0, size, size)
            }
            val notebookChevron = requireContext().getDrawableCompat(R.drawable.ic_down)?.apply {
                val size = 14.dp(requireContext())
                setBounds(0, 0, size, size)
            }
            notebookView.setCompoundDrawablesRelative(notebookIcon, null, notebookChevron, null)
            notebookView.text = data.notebook?.name ?: getString(R.string.nodus_add_notebook)
            notebookView.isEnabled = data.note.id > 0L

            // Update fragment background colour
            data.note.color.resId(requireContext())?.let { resId ->
                backgroundColor = resId
                root.setBackgroundColor(resId)
                containerBottomToolbar.setBackgroundColor(resId)
                toolbar.setBackgroundColor(resId)
            }

            // Update date
            val offset = ZoneId.systemDefault().rules.getOffset(Instant.now())
            val creationDate = LocalDateTime.ofEpochSecond(data.note.creationDate, 0, offset)
            val modifiedDate = LocalDateTime.ofEpochSecond(data.note.modifiedDate, 0, offset)

            formatter =
                DateTimeFormatter.ofPattern("${getString(dateFormat.patternResource)}, ${getString(timeFormat.patternResource)}")

            textViewDate.isVisible = data.showDates
            if (formatter != null && data.showDates) {
                textViewDate.text =
                    getString(
                        R.string.indicator_note_date,
                        creationDate.format(formatter),
                        modifiedDate.format(formatter)
                    )
            }

            // We want to start the transition only when everything is loaded
            binding.root.doOnPreDraw {
                startPostponedEnterTransition()
            }

            if (isNoteDeleted) {
                snackbar = Snackbar.make(binding.root, "", Snackbar.LENGTH_INDEFINITE)
                    .setText(getString(R.string.indicator_deleted_note_cannot_be_edited))
                    .setAction(getString(R.string.action_restore)) { _ ->
                        requestLifecycleAfterLocalWrites(data.note,false)
                    }
                snackbar?.show()
                snackbar?.addCallback(object : BaseTransientBottomBar.BaseCallback<Snackbar>() {
                    override fun onShown(transientBottomBar: Snackbar?) {
                        super.onShown(transientBottomBar)
                        scrollView.apply {
                            setPadding(paddingLeft, paddingTop, paddingRight, snackbar?.view?.height ?: paddingBottom)
                        }
                    }
                })
            }

            // Update attachments
            attachmentsAdapter.submitList(data.note.attachments)

            // Update tags
            containerTags.removeAllViews()
            data.note.tags.forEach { tag ->
                containerTags.addView(
                    TextView(ContextThemeWrapper(requireContext(), R.style.TagChip)).apply {
                        text = "# ${tag.name}"
                    }
                )
            }

            isFirstLoad = false
        }
    }

    private fun showNodusAttachmentPicker() {
        val note=data.note ?: return
        if(preparingNodusInsertion || !data.nodusSelected || note.isLocalOnly || note.isList || !model.inEditMode)return
        val editor=binding.editTextContent
        val range=NodusSourceRange(note.id,editor.text.toString(),editor.selectionStart,editor.selectionEnd)
        if(range.start<0 || range.end<range.start)return
        preparingNodusInsertion=true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val choices=withContext(Dispatchers.IO){markdownAttachments.choices(note.id)}
                if(choices.isEmpty())Toast.makeText(requireContext(),R.string.nodus_attachment_no_ready,Toast.LENGTH_LONG).show()
                else MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.nodus_attachment_insert)
                    .setItems(choices.mapIndexed{index,item->"${index+1}. ${item.label}"+if(item.description.isNotEmpty())"\n${item.description}" else ""}.toTypedArray()){_,index->
                        val choice=choices[index]
                        if(choice.image)MaterialAlertDialogBuilder(requireContext()).setItems(arrayOf(getString(R.string.nodus_attachment_image),getString(R.string.nodus_attachment_link))){_,mode->
                            insertNodusAttachment(range,choice,mode==0)
                        }.show() else insertNodusAttachment(range,choice,false)
                    }.show()
            } catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){Toast.makeText(requireContext(),R.string.nodus_asset_unavailable,Toast.LENGTH_LONG).show()}
            finally {preparingNodusInsertion=false}
        }
    }

    private fun insertNodusAttachment(range:NodusSourceRange,choice:NodusMarkdownAttachment,image:Boolean) {
        val editor=binding.editTextContent
        if(preparingNodusInsertion || data.note?.id!=range.noteId || !data.nodusSelected || editor.text.toString()!=range.source || editor.selectionStart!=range.start || editor.selectionEnd!=range.end) {
            Toast.makeText(requireContext(),R.string.nodus_attachment_insert_changed,Toast.LENGTH_LONG).show();return
        }
        preparingNodusInsertion=true
        editor.isEnabled=false // Keep the checked UI range stable through the atomic source-only Room edit.
        localSourceWriteFailed=false
        val submitted=model.submitLocalSource(range.noteId,range.source) {
            markdownAttachments.insert(range,choice,image)
        }
        localSourceSubmission=range.noteId to submitted
        localSourceWrite=viewLifecycleOwner.lifecycleScope.launch {
            try {
                val source=submitted.await()
                if(model.isCurrentSource(range.noteId,submitted) && editor.text.toString()==range.source) {
                    val caret=source.length-(range.source.length-range.end)
                    editor.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
                        editableText.replace(range.start,range.end,source.substring(range.start,caret))
                        setSelection(caret)
                    }
                }
            } catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){localSourceWriteFailed=true;Toast.makeText(requireContext(),R.string.nodus_attachment_insert_changed,Toast.LENGTH_LONG).show()}
            finally {editor.isEnabled=true;preparingNodusInsertion=false}
        }
    }

    private fun setupListeners() = with(binding) {
        bottomToolbar.setOnMenuItemClickListener {

            val span = when (it.itemId) {
                R.id.action_insert_bold -> MarkdownSpan.BOLD
                R.id.action_insert_italics -> MarkdownSpan.ITALICS
                R.id.action_insert_strikethrough -> MarkdownSpan.STRIKETHROUGH
                R.id.action_insert_code -> MarkdownSpan.CODE
                R.id.action_insert_quote -> MarkdownSpan.QUOTE
                R.id.action_insert_heading -> MarkdownSpan.HEADING
                R.id.action_insert_highlight -> MarkdownSpan.HIGHLIGHT
                R.id.action_insert_link -> {
                    clearFragmentResult(MARKDOWN_DIALOG_RESULT)
                    InsertHyperlinkDialog
                        .build(editTextContent.selectedText ?: "")
                        .show(parentFragmentManager, null)
                    null
                }

                R.id.action_insert_image -> {
                    clearFragmentResult(MARKDOWN_DIALOG_RESULT)
                    if(data.nodusSelected && data.note?.isLocalOnly==false) {
                        MaterialAlertDialogBuilder(requireContext()).setItems(arrayOf(getString(R.string.nodus_attachment_insert),getString(R.string.nodus_attachment_url))){_,which->
                            if(which==0)showNodusAttachmentPicker()
                            else InsertImageDialog.build(editTextContent.selectedText ?: "").show(parentFragmentManager,null)
                        }.show()
                    } else InsertImageDialog.build(editTextContent.selectedText ?: "").show(parentFragmentManager,null)
                    null
                }

                R.id.action_insert_table -> {
                    clearFragmentResult(MARKDOWN_DIALOG_RESULT)
                    InsertTableDialog().show(parentFragmentManager, null)
                    null
                }

                R.id.action_toggle_check_line -> {
                    editTextContent.toggleCheckmarkCurrentLine()
                    null
                }

                R.id.action_scroll_to_top -> {
                    scrollView.smoothScrollTo(0, 0)
                    editTextContent.setSelection(0)
                    null
                }

                R.id.action_scroll_to_bottom -> {
                    scrollView.smoothScrollTo(
                        0,
                        editTextContent.bottom + editTextContent.paddingBottom + editTextContent.marginBottom
                    )
                    editTextContent.setSelection(editTextContent.length())
                    null
                }

                R.id.action_undo -> {
                    editTextContent.undo()
                    null
                }

                R.id.action_redo -> {
                    editTextContent.redo()
                    null
                }

                else -> return@setOnMenuItemClickListener false
            }
            editTextContent.insertMarkdown(span ?: return@setOnMenuItemClickListener false)
            true
        }

        notebookView.setOnClickListener {
            data.note?.let { showMoveToNotebookDialog(it) }
        }

        actionAddTask.setOnClickListener {
            // Always add new tasks at the top (position 0)
            addTask(0)
        }

        MarkdownTaskLists.attachPreviewTouchListener(
            textView = textViewContentPreview,
            onToggleTask = ::togglePreviewMarkdownTask,
            onDoubleTap = { enterEditModeFromPreview(focusTitle = false) },
        )
        attachDoubleTapToEdit(textViewTitlePreview) { enterEditModeFromPreview(focusTitle = true) }
        attachDoubleTapToEdit(linearLayout) { enterEditModeFromPreview(focusTitle = false) }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachDoubleTapToEdit(target: View, onDoubleTap: () -> Unit) {
        var doubleTapped = false
        val detector = android.view.GestureDetector(
            target.context,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    if (model.inEditMode || isNoteDeleted) return false
                    doubleTapped = true
                    ((target as? TextView)?.text as? android.text.Spannable)?.let(android.text.Selection::removeSelection)
                    onDoubleTap()
                    return true
                }
            },
        )
        target.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            if (doubleTapped) {
                if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                    doubleTapped = false
                }
                true
            } else {
                false
            }
        }
    }

    private fun enterEditModeFromPreview(focusTitle: Boolean) {
        if (model.inEditMode || isNoteDeleted) return
        updateEditMode(true)
        if (focusTitle) {
            binding.editTextTitle.requestFocusAndKeyboard()
        } else {
            requestFocusForFields(forceFocus = true)
        }
        data.note?.let { setupMenuItems(it, it.reminders.isNotEmpty()) }
    }

    private fun samePreviewInput(previous: Note?, note: Note): Boolean = previous != null &&
        previous.id == note.id && previous.content == note.content &&
        previous.isMarkdownEnabled == note.isMarkdownEnabled && previous.attachments == note.attachments

    private fun applyPreviewMarkdown(note: Note, content: String = note.content) {
        val preview = binding.textViewContentPreview
        if (note.isMarkdownEnabled) {
            noteMarkdown.forNote(
                noteId = note.id,
                renderContext = preview.context,
                interactiveTasks = !note.isDeleted,
            ) { destination -> saveInlineAsset(note.id, destination) }
                .applyTo(preview, content) {
                    tableReplacement = { Code(getString(R.string.message_cannot_preview_table)) }
                    maximumTableColumns = 15
                }
        } else {
            preview.setHttpLinkText(content)
        }
    }

    private fun togglePreviewMarkdownTask(taskIndex: Int) {
        val note = data.note ?: return
        if (model.inEditMode || note.isList || note.isDeleted || !note.isMarkdownEnabled) return
        val currentContent = pendingPreviewToggle?.takeIf { it.first == note.id }?.second ?: note.content
        val updated = MarkdownTaskLists.toggleTask(currentContent, taskIndex) ?: return
        val persisted = if (data.nodusSelected || model.hasNodusExitWork) updated else updated.trim()
        pendingPreviewToggle = note.id to persisted
        pendingPreviewNote = null
        binding.editTextContent.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
            setText(persisted)
        }
        boundContent = persisted
        model.setNoteContent(persisted)
        applyPreviewMarkdown(note, persisted)
    }

    /** Coalesce visible preview work without caching attachment-resolution results. */
    private fun renderPreview(note: Note) {
        val pending = pendingPreviewToggle?.takeIf { it.first == note.id }?.second
        if (pending != null) {
            if (note.content == pending) {
                pendingPreviewToggle = null
                return
            }
            if (model.hasActiveContentWrite(note.id)) return
            pendingPreviewToggle = null
        }
        if (model.inEditMode || note.isList || samePreviewInput(pendingPreviewNote, note)) return
        val origin = view ?: return
        val preview = binding.textViewContentPreview
        pendingPreviewNote = note
        preview.post {
            if (view !== origin || model.inEditMode || pendingPreviewNote !== note) return@post
            if (!samePreviewInput(data.note, note)) { pendingPreviewNote = null; return@post }
            applyPreviewMarkdown(note)
            pendingPreviewNote = null
        }
    }

    private fun setupMarkdown() {
        val executor = Executors.newSingleThreadExecutor().also { markdownExecutor = it }
        markwonTextWatcher = MarkwonEditorTextWatcher.withPreRender(markwonEditor, executor, binding.editTextContent)
    }

    private fun enableMarkdownTextWatcher() = with(binding) {
        if (markwonTextWatcher != null && !editTextContent.isMarkdownEnabled) {
            // TextWatcher is created and currently not attached to the EditText, we attach it
            editTextContent.addTextChangedListener(markwonTextWatcher)

            // Re-set text to notify the listener
            editTextContent.withOnlyTextWatcher<MarkwonEditorTextWatcher> {
                setText(text)
            }

            editTextContent.isMarkdownEnabled = true
            setMarkdownToolbarVisibility()
        }
    }

    private fun disableMarkdownTextWatcher() = with(binding) {
        if (markwonTextWatcher != null && editTextContent.isMarkdownEnabled) {
            // TextWatcher is created and currently attached to the EditText, we detach it
            editTextContent.removeTextChangedListener(markwonTextWatcher)
            val text = editTextContent.text.toString()

            editTextContent.text?.clearSpans()
            editTextContent.withoutTextWatchers {
                setText(text)
            }

            editTextContent.isMarkdownEnabled = false
            setMarkdownToolbarVisibility()
        }
    }

    private fun setupScreenAlwaysOn(enable: Boolean) {
        if (enable) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun setupToolbar(): Unit = with(binding) {
        super.setupToolbar()
        val onBackPressedHandler = back@{
            val originView = view ?: return@back
            val originOwner = viewLifecycleOwner
            val controller = findNavController()
            val originEntry = controller.currentBackStackEntry
            if (originEntry?.destination?.id != R.id.fragment_editor) return@back
            fun sameOrigin(): Boolean {
                val currentOwner = if (view != null && isAdded) viewLifecycleOwner else null
                return isAdded && isEditorBackOriginCurrent(originView, originOwner, originEntry, view, currentOwner, controller.currentBackStackEntry) &&
                    originOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
            model.onBackRequested(
                prepareLocalInput = { prepareLocalBackInput(::sameOrigin) },
                onLocalFailure = {
                    if (sameOrigin()) {
                        onBackPressHandled = false
                        Toast.makeText(requireContext(), R.string.nodus_editor_local_save_failed, Toast.LENGTH_LONG).show()
                    }
                },
            ) {
                if (!sameOrigin()) return@onBackRequested false
                val navigated = controller.navigateUp()
                if (navigated) {
                    // This is needed because "Notes" label briefly appears
                    // during the shared element transition when returning.
                    // Todo: Needs a better fix
                    toolbar.setTitleTextColor(Color.TRANSPARENT)

                    // This is needed because the view jumps around
                    // during the shared element transition when returning.
                    // Todo: Needs a better fix
                    notebookView.isVisible = false
                }
                if (navigated || (!data.nodusSelected && !model.hasNodusExitWork)) onBackPressHandled = true
                navigated
            }
        }

        toolbar.setNavigationOnClickListener { onBackPressedHandler() }
        activity?.onBackPressedDispatcher?.addCallback(viewLifecycleOwner) {
            if (!onBackPressHandled) onBackPressedHandler()
        }
    }

    private fun requestLifecycleAfterLocalWrites(observed: Note, deleted: Boolean) = requestAfterLocalWrites(observed) { note, nodus, committed ->
        requestNoteLifecycleAction(listOf(note),deleted,expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestArchiveAfterLocalWrites(observed: Note, archived: Boolean) = requestAfterLocalWrites(observed) { note, nodus, committed ->
        requestNoteArchiveAction(listOf(note),archived,expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestVisibilityAfterLocalWrites(observed: Note, hidden: Boolean) = requestAfterLocalWrites(observed,navigateAfterCommit=false) { note, nodus, committed ->
        requestNoteVisibilityAction(listOf(note),hidden,expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestMarkdownAfterLocalWrites(observed: Note, enabled: Boolean) = requestAfterLocalWrites(observed,navigateAfterCommit=false) { note, nodus, committed ->
        requestNoteMarkdownAction(listOf(note),enabled,expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestScreenAlwaysOnAfterLocalWrites(observed: Note, enabled: Boolean) = requestAfterLocalWrites(observed,navigateAfterCommit=false) { note, nodus, committed ->
        // The current editor's existing Room observer owns its window; never a postcommit app callback.
        requestNoteScreenAlwaysOnAction(listOf(note),enabled,expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestPinAfterLocalWrites(observed: Note) = requestAfterLocalWrites(observed,navigateAfterCommit=false) { note, nodus, committed ->
        // The click's observed inverse is intent, even if pin state changes during input preparation.
        requestNotePinAction(listOf(note.copy(isPinned=observed.isPinned)),expectedNodus=nodus) { if (note.id in it.committedIds) committed() }
    }

    private fun requestAfterLocalWrites(observed: Note, navigateAfterCommit: Boolean = true, submit: (Note,Boolean,() -> Unit) -> Unit) {
        val originView = view ?: return
        val owner = viewLifecycleOwner
        val controller = findNavController()
        val entry = controller.currentBackStackEntry
        val expectedNodus = data.nodusSelected || model.hasNodusExitWork
        fun current() = isAdded && isEditorBackOriginCurrent(originView,owner,entry,view,
            if (view != null && isAdded) viewLifecycleOwner else null,controller.currentBackStackEntry) &&
            owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        model.onBackRequested(
            prepareLocalInput = { prepareLocalBackInput(::current) },
            onLocalFailure = { if (current()) Toast.makeText(requireContext(),R.string.nodus_editor_local_save_failed,Toast.LENGTH_LONG).show() },
        ) {
            if (current()) data.note?.takeIf { it.id == observed.id && it.creationDate == observed.creationDate }?.let { note ->
                submit(note,expectedNodus) {
                    if (navigateAfterCommit && current()) activity?.onBackPressedDispatcher?.onBackPressed()
                }
            }
            false // Input preparation itself does not navigate; only the committed action may request Back.
        }
    }

    private fun showPermanentDeleteAfterLocalWrites(observed: Note) {
        val originView = view ?: return
        val owner = viewLifecycleOwner
        val controller = findNavController()
        val entry = controller.currentBackStackEntry
        val nodusOwned = data.nodusSelected || model.hasNodusExitWork
        fun current() = isAdded && isEditorBackOriginCurrent(originView,owner,entry,view,
            if (view != null && isAdded) viewLifecycleOwner else null,controller.currentBackStackEntry) &&
            owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        fun prepared(action: () -> Unit) {
            model.onBackRequested(
                prepareLocalInput = { prepareLocalBackInput(::current) },
                onLocalFailure = { if (current()) Toast.makeText(requireContext(),R.string.nodus_editor_local_save_failed,Toast.LENGTH_LONG).show() },
            ) {
                if (current()) action()
                false // Reuse local preparation, but confirmation itself is not navigation.
            }
        }
        prepared {
            data.note?.takeIf { it.id == observed.id && it.creationDate == observed.creationDate }?.let { note ->
                showPermanentDeleteDialog(listOf(note),expectedNodus=if (nodusOwned) true else null,beforeDelete=::prepared) {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
            }
        }
    }

    private suspend fun prepareLocalBackInput(sameOrigin: () -> Boolean): Boolean {
        if (!sameOrigin()) return false
        while (true) {
            val source = localSourceWrite
            source?.join()
            val current = localSourceSubmission?.let { model.isCurrentSource(it.first, it.second) } == true
            if (current && (localSourceWriteFailed || (source?.isCancelled == true && localSourceSubmission?.second?.isCancelled == true))) return false
            if (source === localSourceWrite) break
        }
        if (!sameOrigin()) return false
        if (isFirstLoad) return true // Initialization owns its input until the first widgets are loaded.
        val note = data.note ?: return false
        finishLocalEditorInput(binding.root.findFocus())
        val title = binding.editTextTitle.text.toString()
        val content = if (isList) null else binding.editTextContent.text.toString()
        val tasks = if (isList) tasksAdapter.tasks.map { it.copy() } else null
        model.flushVisibleInput(note.id, title, content, tasks)
        return model.visibleInputIsRegistered(note.id, title, content, tasks)
    }

    private fun addTask(position: Int = 0) {
        tasksAdapter.tasks.add(position, NoteTask(nextTaskId, "", false))
        tasksAdapter.notifyItemInserted(position)

        if (position < tasksAdapter.tasks.size - 1) {
            tasksAdapter.notifyItemRangeChanged(position, tasksAdapter.tasks.size - position)
        }

        binding.recyclerTasks.doOnNextLayout {
            (binding.recyclerTasks.findViewHolderForAdapterPosition(position) as TaskViewHolder).requestFocus()
        }

        nextTaskId += 1
        model.updateTaskList(tasksAdapter.tasks)
    }

    private fun updateTask(position: Int, content: String? = null, isDone: Boolean? = null) {
        val tasks = tasksAdapter.tasks
        val oldTask = tasks[position]
        val newTask = tasks[position].copy(
            content = content ?: oldTask.content,
            isDone = isDone ?: oldTask.isDone
        )
        tasks[position] = newTask

        if (oldTask.isDone != newTask.isDone && model.moveCheckedItems) {
            binding.scrollView.findFocus()?.clearFocus()
            if (newTask.isDone) {
                // Move to very end
                tasks.removeAt(position)
                tasks.add(newTask)

                tasksAdapter.notifyItemMoved(position, tasks.indexOf(newTask))
                tasksAdapter.notifyItemRangeChanged(position, tasks.size - position)
            } else {
                // Move to after last open task or to very beginning if all tasks are done
                val newPosition = tasks.indexOfLast { it.id != newTask.id && !it.isDone } + 1

                // Only move upwards; don't move further down
                if (newPosition < position) {
                    tasks.removeAt(position)
                    tasks.add(newPosition, newTask)

                    tasksAdapter.notifyItemMoved(position, newPosition)
                    tasksAdapter.notifyItemRangeChanged(newPosition, position - newPosition + 1)
                }
            }
        }

        model.updateTaskList(tasksAdapter.tasks)
    }

    private fun showColorChangeDialog() {
        val selected = NoteColor.entries.indexOf(data.note?.color).coerceAtLeast(0)
        val dialog = BaseDialog.build(requireContext()) {
            setTitle(getString(R.string.action_change_color))
            setSingleChoiceItems(
                NoteColor.entries.map { it.localizedName }.toTypedArray(),
                selected
            ) { _, which ->
                model.setColor(NoteColor.entries[which])
            }
            setPositiveButton(getString(R.string.action_done)) { _, _ -> }
        }

        dialog.show()
    }

    private fun showRemindersDialog(note: Note) {
        BottomSheet.show(getString(R.string.reminders), parentFragmentManager) {
            data.note?.reminders?.forEach { reminder ->
                val offset = ZoneId.systemDefault().rules.getOffset(Instant.now())
                val reminderDate = LocalDateTime.ofEpochSecond(reminder.date, 0, offset)

                action(reminder.name + " (${reminderDate.format(formatter)})", R.drawable.ic_bell) {
                    checkSchedulePermission {
                        EditReminderDialog.build(note.id, reminder).show(parentFragmentManager, null)
                    }
                }
            }
            action(R.string.action_new_reminder, R.drawable.ic_add) {
                checkSchedulePermission {
                    EditReminderDialog.build(note.id, null).show(parentFragmentManager, null)
                }
            }
        }
    }

    private fun checkSchedulePermission(onPermissionGranted: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val alarmManager = context?.getSystemService(AlarmManager::class.java)
            if (alarmManager?.canScheduleExactAlarms() != true) {
                val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                    data = Uri.fromParts("package", context?.packageName, null)
                }
                context?.startActivity(intent)
                return
            }
        }
        onPermissionGranted()
    }

    /** Gives the focus to the note body if it is empty */
    private fun requestFocusForFields(forceFocus: Boolean = false) = with(binding) {
        if (data.note?.isEmpty() == true || forceFocus) {
            if (isList) {
                if (tasksAdapter.tasks.isEmpty()) addTask()
                else recyclerTasks.doOnNextLayout {
                    (recyclerTasks.findViewHolderForAdapterPosition(0) as? TaskViewHolder)?.requestFocus()
                }
            } else editTextContent.requestFocusAndKeyboard()
        }
    }

    private fun updateEditMode(inEditMode: Boolean = model.inEditMode, note: Note? = data.note) = with(binding) {
        // If the note is empty the fragment should open in edit mode by default
        val noteHasEmptyContent = hasNoteEmptyContent(note)

        model.inEditMode = (inEditMode || noteHasEmptyContent) && !isNoteDeleted

        textViewTitlePreview.isVisible = !model.inEditMode
        editTextTitle.isVisible = model.inEditMode

        actionAddTask.isVisible = isList && model.inEditMode
        recyclerTasks.doOnPreDraw {
            for (pos in 0 until tasksAdapter.tasks.size) {
                (recyclerTasks.findViewHolderForAdapterPosition(pos) as? TaskViewHolder)?.isEnabled = model.inEditMode
            }
        }

        textViewContentPreview.isVisible = !model.inEditMode && !isList
        editTextContent.isVisible = model.inEditMode && !isList

        val shouldDisplayFAB = (note?.id ?: 0L) > 0L && data.showFabChangeMode && !isNoteDeleted && !noteHasEmptyContent
        when {
            fabChangeMode.isVisible == shouldDisplayFAB -> { /* FAB is already like it should be, no reason to animate */
            }

            fabChangeMode.isVisible && !shouldDisplayFAB -> fabChangeMode.hide()
            else -> fabChangeMode.show()
        }

        fabChangeMode.setImageResource(if (model.inEditMode) R.drawable.ic_show else R.drawable.ic_pencil)
        fabChangeMode.contentDescription = getString(if (model.inEditMode) R.string.nodus_preview else R.string.nodus_edit)
        if (model.inEditMode) {
            pendingPreviewNote = null
            pendingPreviewToggle = null
        } else {
            note?.let(::renderPreview)
        }
        setMarkdownToolbarVisibility(note)
    }

    private fun currentNoteForShare(note: Note): Note {
        if (isFirstLoad) return note
        return note.copy(
            title = if (model.inEditMode) binding.editTextTitle.text?.toString() ?: note.title else note.title,
            content = if (!isList) {
                if (model.inEditMode) binding.editTextContent.text?.toString() ?: note.content
                else pendingPreviewToggle?.takeIf { it.first == note.id }?.second ?: note.content
            } else note.content,
            taskList = if (isList) tasksAdapter.tasks.map { it.copy() } else note.taskList,
        )
    }

    private fun hasNoteEmptyContent(note: Note? = data.note): Boolean {
        return note?.content?.isBlank() == true || (note?.isList == true && note.taskList.isEmpty())
    }

    private fun uncheckAllTasks() {
        binding.scrollView.findFocus()?.clearFocus()
        val updatedTasks = tasksAdapter.tasks.map { task ->
            task.copy(isDone = false)
        }
        tasksAdapter.submitList(updatedTasks)

        model.updateTaskList(updatedTasks)
    }

    private fun removeAllCheckedTasks() {
        binding.scrollView.findFocus()?.clearFocus()
        val updatedTasks = tasksAdapter.tasks.filter { task ->
            !task.isDone
        }
        tasksAdapter.submitList(updatedTasks)

        model.updateTaskList(updatedTasks)
    }

    private val NoteColor.localizedName
        get() = getString(
            when (this) {
                NoteColor.Default -> R.string.default_string
                NoteColor.Red -> R.string.preferences_color_scheme_red
                NoteColor.Orange -> R.string.preferences_color_scheme_orange
                NoteColor.Yellow -> R.string.preferences_color_scheme_yellow
                NoteColor.Green -> R.string.preferences_color_scheme_green
                NoteColor.Teal -> R.string.preferences_color_scheme_teal
                NoteColor.Cyan -> R.string.preferences_color_scheme_cyan
                NoteColor.Blue -> R.string.preferences_color_scheme_blue
                NoteColor.Purple -> R.string.preferences_color_scheme_purple
                NoteColor.Pink -> R.string.preferences_color_scheme_pink
                NoteColor.Brown -> R.string.preferences_color_scheme_brown
                NoteColor.Gray -> R.string.preferences_color_scheme_gray
            }
        )

    companion object {
        const val MARKDOWN_DIALOG_RESULT = "MARKDOWN_DIALOG_RESULT"
    }
}
