package com.coursework.unifiedmail.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.coursework.unifiedmail.data.local.AccountEntity
import com.coursework.unifiedmail.data.local.ConversationSummary
import com.coursework.unifiedmail.data.local.FolderEntity
import com.coursework.unifiedmail.data.local.MessageEntity
import com.coursework.unifiedmail.data.repository.AccountRepository
import com.coursework.unifiedmail.data.repository.MailRepository
import com.coursework.unifiedmail.data.repository.MoveOutcome
import com.coursework.unifiedmail.data.repository.SyncOutcome
import com.coursework.unifiedmail.data.settings.AppSettings
import com.coursework.unifiedmail.data.settings.SettingsRepository
import com.coursework.unifiedmail.ui.message.MessageKey
import com.coursework.unifiedmail.ui.message.ReadingOrder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UnifiedInboxViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val mailRepository: MailRepository,
    private val settingsRepository: SettingsRepository,
    private val readingOrder: ReadingOrder,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    fun setListPaneWidthDp(widthDp: Int) {
        viewModelScope.launch { settingsRepository.setListPaneWidthDp(widthDp) }
    }

    // Keyed by accountId, populated lazily as the drawer expands an account's folder list — most
    // sessions never expand every account, so there's no point loading all of them up front.
    private val _accountFolders = MutableStateFlow<Map<String, List<FolderEntity>>>(emptyMap())
    val accountFolders: StateFlow<Map<String, List<FolderEntity>>> = _accountFolders.asStateFlow()

    fun loadFoldersIfNeeded(accountId: String) {
        if (accountId in _accountFolders.value) return
        viewModelScope.launch {
            val folders = mailRepository.getFolders(accountId)
            _accountFolders.update { it + (accountId to folders) }
        }
    }

    /** Feeds the drawer's "Recent" folder shortcuts — see SettingsRepository.recordFolderVisit. */
    fun recordFolderVisit(accountId: String, folderFullName: String) {
        viewModelScope.launch { settingsRepository.recordFolderVisit(accountId, folderFullName) }
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _hasAttachmentFilter = MutableStateFlow(false)
    val hasAttachmentFilter: StateFlow<Boolean> = _hasAttachmentFilter.asStateFlow()

    private val _unreadOnlyFilter = MutableStateFlow(false)
    val unreadOnlyFilter: StateFlow<Boolean> = _unreadOnlyFilter.asStateFlow()

    private val _flaggedOnlyFilter = MutableStateFlow(false)
    val flaggedOnlyFilter: StateFlow<Boolean> = _flaggedOnlyFilter.asStateFlow()

    private data class Filters(val hasAttachmentOnly: Boolean, val unreadOnly: Boolean, val flaggedOnly: Boolean) {
        val isAnyActive: Boolean get() = hasAttachmentOnly || unreadOnly || flaggedOnly
    }

    private val filters = combine(_hasAttachmentFilter, _unreadOnlyFilter, _flaggedOnlyFilter, ::Filters)

    // Read directly off the repository rather than the `settings` StateFlow above to avoid any
    // dependency on property initialization order between the two.
    private val threadedConversations = settingsRepository.settings.map { it.threadedConversations }.distinctUntilChanged()

    val messages: StateFlow<List<ConversationSummary>> = _searchQuery
        // Debounced only for the query that actually hits the database — searchQuery itself
        // (bound directly to the text field) stays undebounced so typing never feels laggy.
        .debounce(SEARCH_DEBOUNCE_MS)
        .combine(filters) { query, filterState -> query to filterState }
        .combine(threadedConversations) { (query, filterState), threaded -> Triple(query, filterState, threaded) }
        .flatMapLatest { (query, filterState, threaded) ->
            if (query.isBlank() && !filterState.isAnyActive) {
                mailRepository.observeUnifiedInbox(threaded)
            } else {
                mailRepository.searchUnifiedInbox(
                    query.trim(),
                    hasAttachmentOnly = filterState.hasAttachmentOnly,
                    unreadOnly = filterState.unreadOnly,
                    flaggedOnly = filterState.flaggedOnly,
                    threaded = threaded,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val accounts: StateFlow<List<AccountEntity>> = accountRepository.observeActiveAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // Badges the drawer's "Drafts" row (see AppDrawerContent) — a message that permanently
    // failed to send otherwise has zero proactive signal: the only way to ever learn about it is
    // opening Drafts on a hunch. This doesn't fix that on its own, but it's the cheapest possible
    // "something's wrong in here" cue available from every screen the drawer is reachable from.
    val failedOutboxCount: StateFlow<Int> = mailRepository.observeFailedOutbox()
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val _lastSyncedAt = MutableStateFlow<Long?>(null)
    val lastSyncedAt: StateFlow<Long?> = _lastSyncedAt.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

    private val _isServerSearching = MutableStateFlow(false)
    val isServerSearching: StateFlow<Boolean> = _isServerSearching.asStateFlow()

    private val _undoableAction = MutableStateFlow<UndoableMoveAction?>(null)
    val undoableAction: StateFlow<UndoableMoveAction?> = _undoableAction.asStateFlow()

    // One-shot success confirmations (e.g. "Archived 3 messages") for actions that otherwise
    // complete silently — separate from syncError so a Snackbar can style/queue them differently.
    private val _infoMessage = MutableStateFlow<String?>(null)
    val infoMessage: StateFlow<String?> = _infoMessage.asStateFlow()

    init {
        sync()
        // An account added (or removed and re-added) while this screen is alive — it's the
        // permanent back-stack root, so returning from Add Account never re-runs init — used to sit
        // empty until the next periodic sync, up to 15 minutes later. (A brand-new install only
        // looked fine because WorkManager runs a newly enqueued periodic sync immediately.)
        viewModelScope.launch {
            var knownIds: Set<String>? = null
            accountRepository.observeAccounts()
                .map { accounts -> accounts.map { it.id }.toSet() }
                .distinctUntilChanged()
                .collect { ids ->
                    val added = knownIds?.let { ids - it }.orEmpty()
                    knownIds = ids
                    if (added.isNotEmpty()) syncAccounts(added)
                }
        }
        // A read/flagged toggle's background push to the server (see MailRepository.setMessageRead)
        // failing used to be silent — surface it the same way any other one-shot info is shown here.
        viewModelScope.launch {
            mailRepository.backgroundSyncErrors.collect { _infoMessage.value = it }
        }
    }

    fun onSearchQueryChange(query: String) {
        _searchQuery.value = query
    }

    fun onHasAttachmentFilterChange(value: Boolean) {
        _hasAttachmentFilter.value = value
    }

    fun onUnreadOnlyFilterChange(value: Boolean) {
        _unreadOnlyFilter.value = value
    }

    fun onFlaggedOnlyFilterChange(value: Boolean) {
        _flaggedOnlyFilter.value = value
    }

    fun clearFilters() {
        _hasAttachmentFilter.value = false
        _unreadOnlyFilter.value = false
        _flaggedOnlyFilter.value = false
    }

    /**
     * Explicit fallback offered once local results for the current query come up empty — see
     * MailRepository.searchServerUnified. Matches get upserted into the local cache, so the
     * existing reactive [messages] query (driven by [searchQuery]) picks them up on its own;
     * nothing here needs to hold a separate "server results" list.
     */
    fun searchServer() {
        val query = _searchQuery.value.trim()
        if (query.isBlank() || _isServerSearching.value) return
        viewModelScope.launch {
            _isServerSearching.value = true
            _syncError.value = null
            when (val result = mailRepository.searchServerUnified(query)) {
                is SyncOutcome.Failure -> _syncError.value = result.reason
                is SyncOutcome.Success -> Unit
            }
            _isServerSearching.value = false
        }
    }

    fun sync() {
        if (_isSyncing.value) return
        syncAccounts(onlyIds = null)
    }

    // How many syncs are in flight — a new account's sync can overlap a manual refresh, and the
    // spinner must stay up until both finish. Only touched on the main thread (viewModelScope).
    private var runningSyncs = 0

    /** Syncs every account, or just [onlyIds] when given (a newly added account — see init). */
    private fun syncAccounts(onlyIds: Set<String>?) {
        viewModelScope.launch {
            runningSyncs++
            _isSyncing.value = true
            if (onlyIds == null) _syncError.value = null
            val accountsToSync = accountRepository.getAllAccountsOnce()
                .filter { onlyIds == null || it.id in onlyIds }

            // Concurrent, not sequential: one slow/unreachable account (a real possibility —
            // dead server, DNS timeout) used to block the entire refresh for up to the full
            // connect timeout per account, with zero feedback in the meantime.
            val failures = coroutineScope {
                accountsToSync
                    .map { account -> async { account to mailRepository.syncAccount(account.id) } }
                    .awaitAll()
                    .mapNotNull { (account, result) ->
                        (result as? SyncOutcome.Failure)?.let { "${account.displayName}: ${it.reason}" }
                    }
            }

            if (failures.isNotEmpty()) {
                _syncError.value = failures.joinToString("\n")
            } else if (onlyIds == null) {
                _syncError.value = null
            }
            _lastSyncedAt.value = System.currentTimeMillis()
            runningSyncs--
            _isSyncing.value = runningSyncs > 0
        }
    }

    fun dismissSyncError() {
        _syncError.value = null
    }

    fun dismissInfoMessage() {
        _infoMessage.value = null
    }

    /** Same whole-row semantics as InboxViewModel.toggleRowRead. */
    fun toggleRowRead(summary: ConversationSummary) {
        val markRead = summary.unreadCount > 0
        viewModelScope.launch {
            mailRepository.getRowMessages(summary)
                .filter { it.isRead != markRead }
                .forEach { mailRepository.setMessageRead(it.accountId, it.folderName, it.uid, markRead) }
        }
    }

    /** Same whole-row semantics as InboxViewModel.toggleRowFlag. */
    fun toggleRowFlag(summary: ConversationSummary) {
        val flag = summary.flaggedCount == 0
        viewModelScope.launch {
            mailRepository.getRowMessages(summary)
                .filter { it.isFlagged != flag }
                .forEach { mailRepository.setMessageFlagged(it.accountId, it.folderName, it.uid, flag) }
        }
    }

    /** Real server-side move of the whole row (every message in a thread) to Trash. Offers Undo (see [undoLastMove]) on success. */
    fun moveRowToTrash(summary: ConversationSummary) {
        viewModelScope.launch {
            val (action, failures) = moveMessages(mailRepository.getRowMessages(summary), "Moved to trash") {
                mailRepository.moveMessageToTrash(it.accountId, it.folderName, it.uid)
            }
            action?.let { _undoableAction.value = it }
            if (failures.isNotEmpty()) _syncError.value = failures.joinToString("\n")
        }
    }

    /** Real server-side move of the whole row (every message in a thread) to Archive. Offers Undo (see [undoLastMove]) on success. */
    fun archiveRow(summary: ConversationSummary) {
        viewModelScope.launch {
            val (action, failures) = moveMessages(mailRepository.getRowMessages(summary), "Archived") {
                mailRepository.moveMessageToArchive(it.accountId, it.folderName, it.uid)
            }
            action?.let { _undoableAction.value = it }
            if (failures.isNotEmpty()) _syncError.value = failures.joinToString("\n")
        }
    }

    /**
     * Reverses the most recent archive/trash swipe — see MailRepository.undoMove for how, given
     * moves don't track the destination UID. A successful undo lands the message back on the
     * server, but the local cache for that folder doesn't know until its own next sync — since
     * that's the account/folder shown right here, it's re-synced explicitly rather than leaving
     * the user staring at a list that still doesn't show the message they just brought back.
     */
    fun undoLastMove() {
        val action = _undoableAction.value ?: return
        _undoableAction.value = null
        viewModelScope.launch {
            val failures = mailRepository.undoMoves(action)
            if (failures.isNotEmpty()) _syncError.value = failures.joinToString("\n")
            mailRepository.syncFolder(action.accountId, action.originalFolderKey)
        }
    }

    fun dismissUndo() {
        _undoableAction.value = null
    }

    /** Called just before opening a message from this list, so its previous/next buttons follow the list as shown. */
    fun recordReadingOrder() {
        readingOrder.set(messages.value.map { MessageKey(it.latestMessage.accountId, it.latestMessage.folderName, it.latestMessage.uid) })
    }

    fun toggleSelection(messageId: String) {
        _selectedIds.update { current ->
            if (messageId in current) current - messageId else current + messageId
        }
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
    }

    /** Every message behind the currently selected rows — a selected thread row covers its whole thread. */
    private suspend fun selectedMessages(): List<MessageEntity> {
        val selected = _selectedIds.value
        return messages.value.filter { it.latestMessage.id in selected }.flatMap { mailRepository.getRowMessages(it) }
    }

    /** Marks every currently selected message read/unread, then exits selection mode. */
    fun bulkSetRead(isRead: Boolean) {
        viewModelScope.launch {
            val targets = selectedMessages()
            targets.forEach { mailRepository.setMessageRead(it.accountId, it.folderName, it.uid, isRead) }
            _infoMessage.value = if (isRead) pluralMessage(targets.size, "Marked read") else pluralMessage(targets.size, "Marked unread")
            _selectedIds.value = emptySet()
        }
    }

    /** Moves every currently selected message to Trash, then exits selection mode. */
    fun bulkMoveToTrash() {
        viewModelScope.launch {
            val targets = selectedMessages()
            val failures = targets.mapNotNull { message ->
                val result = mailRepository.moveMessageToTrash(message.accountId, message.folderName, message.uid)
                (result as? MoveOutcome.Failure)?.reason
            }
            reportBulkOutcome(failures, pluralMessage(targets.size, "Moved to trash"))
            _selectedIds.value = emptySet()
        }
    }

    /**
     * Moves every currently selected message to [targetFolderKey] within [accountId], then exits
     * selection mode. Unlike [bulkArchive]/[bulkMoveToTrash] — a fixed destination that always
     * exists per-account — an arbitrary folder picker only makes sense when every selected row
     * belongs to the same account; the screen only offers this action in that case (see
     * UnifiedInboxScreen's selectedAccountId), so [accountId] here is trusted rather than
     * re-derived from the selection.
     */
    fun bulkMoveTo(accountId: String, targetFolderKey: String) {
        viewModelScope.launch {
            val targets = selectedMessages()
            val failures = targets.mapNotNull { message ->
                val result = mailRepository.moveMessage(message.accountId, message.folderName, message.uid, targetFolderKey)
                (result as? MoveOutcome.Failure)?.reason
            }
            _accountFolders.value[accountId]?.firstOrNull { MailRepository.localFolderKey(it.fullName) == targetFolderKey }?.let { folder ->
                settingsRepository.recordMoveFolderUsage(accountId, folder.fullName)
            }
            reportBulkOutcome(failures, pluralMessage(targets.size, "Moved"))
            _selectedIds.value = emptySet()
        }
    }

    /** Moves every currently selected message to its own account's Archive, then exits selection mode. */
    fun bulkArchive() {
        viewModelScope.launch {
            val targets = selectedMessages()
            val failures = targets.mapNotNull { message ->
                val result = mailRepository.moveMessageToArchive(message.accountId, message.folderName, message.uid)
                (result as? MoveOutcome.Failure)?.reason
            }
            reportBulkOutcome(failures, pluralMessage(targets.size, "Archived"))
            _selectedIds.value = emptySet()
        }
    }

    /** Failures already have their own detail; only surface a success confirmation when everything in the batch actually succeeded. */
    private fun reportBulkOutcome(failures: List<String>, successMessage: String) {
        if (failures.isEmpty()) {
            _infoMessage.value = successMessage
        } else {
            _syncError.value = failures.joinToString("\n")
        }
    }

    private fun pluralMessage(count: Int, verb: String): String = "$verb $count ${if (count == 1) "message" else "messages"}"

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
    }
}
