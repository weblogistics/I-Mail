package com.coursework.unifiedmail.ui.compose

import android.content.Context
import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.coursework.unifiedmail.data.contacts.DeviceContactsProvider
import com.coursework.unifiedmail.data.files.AttachmentStorage
import com.coursework.unifiedmail.data.files.PickedAttachment
import com.coursework.unifiedmail.data.local.AttachmentEntity
import com.coursework.unifiedmail.data.local.MessageEntity
import com.coursework.unifiedmail.data.remote.DownloadedAttachment
import com.coursework.unifiedmail.data.repository.AccountRepository
import com.coursework.unifiedmail.data.repository.AttachmentSource
import com.coursework.unifiedmail.data.repository.ComposeDraft
import com.coursework.unifiedmail.data.repository.DraftContent
import com.coursework.unifiedmail.data.repository.EmailContact
import com.coursework.unifiedmail.data.repository.MailRepository
import com.coursework.unifiedmail.data.share.ContactShortcuts
import com.coursework.unifiedmail.domain.richtext.PendingStyle
import com.coursework.unifiedmail.domain.richtext.RichText
import com.coursework.unifiedmail.domain.richtext.TextRun
import com.coursework.unifiedmail.sync.SyncScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class ComposeMode { NEW, REPLY, REPLY_ALL, FORWARD }

data class ComposeUiState(
    val mode: ComposeMode = ComposeMode.NEW,
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    // Bcc eats screen space most compose sessions never need — hidden until the user asks for
    // it, or restored automatically for a resumed draft that already has a Bcc set.
    val showBcc: Boolean = false,
    val subject: String = "",
    val bodyRuns: List<TextRun> = emptyList(),
    val bodySelection: TextRange = TextRange.Zero,
    // How many edits the body field itself has reported (see onBodyValueChange) — lets
    // RichTextEditorField tell a state that's merely lagging behind its latest keystrokes apart
    // from a genuine outside change (prefill, draft load, bullet/link toggles).
    val bodyFieldEdits: Int = 0,
    val pendingStyle: PendingStyle = PendingStyle(),
    val showLinkDialog: Boolean = false,
    // Set only when forwarding a message that has an HTML body — shown read-only below the
    // editor (see ComposeScreen) and reattached verbatim to the outgoing HTML in send(), since
    // the rich-text editor has no way to represent arbitrary original formatting/images itself.
    val quotedHtml: String? = null,
    // Set only when replying/replying-all — the quoted original, kept out of bodyRuns so it
    // shows read-only below a divider (see ComposeScreen) instead of as text mixed in with the
    // new message, and reattached verbatim in send().
    val quotedText: String? = null,
    val attachments: List<PickedAttachment> = emptyList(),
    // Another email's attachments this one should carry but doesn't have yet. Sending waits until
    // they've arrived or the user chooses to leave them out, so they can't go missing unnoticed.
    val pendingAttachments: AttachmentSource? = null,
    val pendingAttachmentsFailed: Boolean = false,
    // Files picked from the device that are still being copied in.
    val filesBeingAdded: Int = 0,
    val isSending: Boolean = false,
    val error: String? = null,
    val sent: Boolean = false,
) {
    val canSend: Boolean get() = to.isNotBlank() && !isSending && pendingAttachments == null && filesBeingAdded == 0
}

@HiltViewModel
class ComposeViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val appContext: Context,
    private val mailRepository: MailRepository,
    private val accountRepository: AccountRepository,
    private val attachmentStorage: AttachmentStorage,
    private val deviceContactsProvider: DeviceContactsProvider,
) : ViewModel() {

    // Loading an existing draft (from the Drafts list) reuses its own id rather than minting a
    // fresh one, so re-saving during this session keeps overwriting the same row instead of
    // forking a duplicate. Otherwise generated up front (not at send time) so attachment files
    // can be copied into private storage — see AttachmentStorage.copyForOutbox — as soon as
    // they're picked, keyed to the outbox row this draft will eventually become. See
    // MailRepository.queueMessageForSending's `id` parameter.
    private val existingDraftId: String? = savedStateHandle.get<String>("draftId")?.takeIf { it.isNotBlank() }
    private val draftId: String = existingDraftId ?: UUID.randomUUID().toString()

    private val accountId: String = checkNotNull(savedStateHandle["accountId"])
    private val mode: ComposeMode = when (savedStateHandle.get<String>("mode")) {
        "reply" -> ComposeMode.REPLY
        "reply_all" -> ComposeMode.REPLY_ALL
        "forward" -> ComposeMode.FORWARD
        else -> ComposeMode.NEW
    }
    private val sourceUid: Long = savedStateHandle.get<Long>("sourceUid") ?: -1L
    private val sourceFolderKey: String = savedStateHandle["sourceFolderKey"] ?: MailRepository.INBOX_FOLDER_KEY
    // Set only by the attachment long-press "Share" action (see MessageDetailScreen) — indexes
    // into sourceUid/sourceFolderKey's own attachments, same id scheme as AttachmentEntity.indexInMessage.
    private val shareAttachmentIndex: Int = savedStateHandle.get<Int>("shareAttachmentIndex") ?: -1
    // Set only when opened from the OS share sheet (see MainActivity/MailNavGraph) — one or more
    // files shared in from another app. Multiple Uris travel as one "|"-joined route argument
    // (see Routes.composeShareReceived) since nav arguments are plain strings.
    private val shareUris: List<Uri> = savedStateHandle.get<String>("shareUris")
        ?.takeIf { it.isNotBlank() }
        ?.split("|")
        ?.map(Uri::parse)
        ?: emptyList()
    // Set only when that share was aimed at a specific direct-share "recent people" target (see
    // ContactShortcuts) rather than the app's own icon in the chooser.
    private val shareRecipient: String? = savedStateHandle.get<String>("shareRecipient")?.takeIf { it.isNotBlank() }

    private val _uiState = MutableStateFlow(ComposeUiState(mode = mode))
    val uiState: StateFlow<ComposeUiState> = _uiState.asStateFlow()

    // Autocomplete suggestions for the To/Cc/Bcc fields — see MailRepository.getAutocompleteContacts.
    // Kept separate from ComposeUiState since it's not part of this compose session's own draft
    // state, just a read-only list the UI filters locally as the user types.
    private val _contacts = MutableStateFlow<List<EmailContact>>(emptyList())
    val contacts: StateFlow<List<EmailContact>> = _contacts.asStateFlow()

    // Only the immediate parent is tracked, not the full ancestor chain — good enough for
    // In-Reply-To/References on a reply; full conversation threading is a later milestone. Set
    // either from a freshly-opened reply/forward's source message, or (mutually exclusively)
    // from a resumed draft's own already-saved headers.
    private var sourceMessage: MessageEntity? = null
    private var restoredInReplyTo: String? = null
    private var restoredReferences: String? = null

    private var pendingAttachmentsJob: Job? = null

    // An autosave and send() both rewrite this message's saved attachment list, so one mustn't
    // run in the middle of the other.
    private val saveMutex = Mutex()

    init {
        viewModelScope.launch {
            if (existingDraftId != null) {
                loadExistingDraft(existingDraftId)
            } else {
                val account = accountRepository.getAccount(accountId)
                val signatureBlock = signatureBlock(account?.signature)
                if (mode == ComposeMode.NEW) {
                    if (signatureBlock.isNotEmpty()) _uiState.update { it.copy(bodyRuns = RichText.fromPlainText(signatureBlock)) }
                    if (sourceUid >= 0 && shareAttachmentIndex >= 0) {
                        addAttachmentsFrom(AttachmentSource(sourceFolderKey, sourceUid, shareAttachmentIndex))
                    }
                    if (shareUris.isNotEmpty()) addAttachments(shareUris)
                    if (shareRecipient != null) _uiState.update { it.copy(to = shareRecipient) }
                } else if (sourceUid >= 0) {
                    val source = mailRepository.getMessage(accountId, sourceFolderKey, sourceUid) ?: return@launch
                    sourceMessage = source
                    _uiState.update { it.copy(to = "", cc = "", subject = "", bodyRuns = emptyList()) }
                    prefillFromSource(source, account?.emailAddress, signatureBlock)
                    if (mode == ComposeMode.FORWARD) addAttachmentsFrom(AttachmentSource(sourceFolderKey, source.uid))
                }
            }
        }
        // A separate, concurrently-running collector rather than a step at the end of the block
        // above — autosaving stays live for the rest of the session regardless of which prefill
        // branch ran. `drop(1)` skips the state already in place once this starts observing
        // (whatever the prefill above already loaded), so only actual further edits get saved.
        viewModelScope.launch {
            _uiState.drop(1).debounce(AUTOSAVE_DEBOUNCE_MS).collect { state -> autosave(state) }
        }
        // Autocomplete: show whatever's already cached/on-device immediately, then refresh Sent
        // from the server in the background and reload — suggestions may pop in a moment late,
        // but the field is never blocked waiting on a network round trip to become usable.
        // Device contacts aren't re-queried by this second pass — the phone's contact list isn't
        // expected to change mid-session — but see refreshContacts(), called once ComposeScreen's
        // READ_CONTACTS permission request resolves, for the case contacts weren't grantable yet
        // when this ran.
        viewModelScope.launch {
            loadContacts()
            mailRepository.refreshAutocompleteSource()
            loadContacts()
        }
    }

    /**
     * Merges MailRepository's Sent-derived contacts with the phone's own Contacts (see
     * DeviceContactsProvider) into one deduped, sorted suggestion list. Phone contacts are added
     * first so a saved contact's name — generally more trustworthy than whatever display name
     * happened to be on a past sent message's header — wins when both sources know an address.
     */
    private suspend fun loadContacts() {
        val merged = LinkedHashMap<String, EmailContact>()
        fun add(contact: EmailContact) {
            val key = contact.address.lowercase()
            val existing = merged[key]
            if (existing == null || (existing.displayName.isNullOrBlank() && !contact.displayName.isNullOrBlank())) {
                merged[key] = contact
            }
        }
        deviceContactsProvider.getContacts().forEach(::add)
        mailRepository.getAutocompleteContacts().forEach(::add)
        _contacts.value = merged.values.sortedBy { (it.displayName ?: it.address).lowercase() }
    }

    /** Called once ComposeScreen's READ_CONTACTS permission request resolves (granted or not) so a fresh grant is picked up without waiting for the next compose session. */
    fun refreshContacts() {
        viewModelScope.launch { loadContacts() }
    }

    private suspend fun loadExistingDraft(id: String) {
        val draft = mailRepository.getDraft(id) ?: return
        restoredInReplyTo = draft.inReplyToMessageIdHeader
        restoredReferences = draft.referencesHeader
        val attachments = mailRepository.getDraftAttachments(id)
        _uiState.update {
            it.copy(
                to = draft.to,
                cc = draft.cc,
                bcc = draft.bcc,
                showBcc = draft.bcc.isNotBlank(),
                subject = draft.subject,
                bodyRuns = RichText.fromHtml(draft.bodyHtml),
                quotedHtml = draft.quotedHtml,
                quotedText = draft.quotedText,
                attachments = attachments,
            )
        }
        draft.pendingAttachments?.let(AttachmentSource::decode)?.let(::addAttachmentsFrom)
    }

    /** No-ops for a blank/already-sent draft — an abandoned brand-new compose shouldn't leave a phantom empty row. */
    private suspend fun autosave(state: ComposeUiState) = saveMutex.withLock {
        // Checked against the live state too: sending may have started while this waited its turn.
        if (state.sent || _uiState.value.isSending || _uiState.value.sent) return@withLock
        val isBlank = state.to.isBlank() && state.cc.isBlank() && state.bcc.isBlank() &&
            state.subject.isBlank() && state.bodyRuns.isEmpty() &&
            state.attachments.isEmpty() && state.pendingAttachments == null
        if (isBlank) return@withLock
        mailRepository.saveDraft(
            draftId,
            DraftContent(
                accountId = accountId,
                to = state.to,
                cc = state.cc,
                bcc = state.bcc,
                subject = state.subject,
                bodyHtml = RichText.toHtml(state.bodyRuns),
                quotedHtml = state.quotedHtml,
                quotedText = state.quotedText,
                inReplyToMessageIdHeader = sourceMessage?.messageIdHeader ?: restoredInReplyTo,
                referencesHeader = sourceMessage?.messageIdHeader ?: restoredReferences,
                attachments = state.attachments,
                pendingAttachments = state.pendingAttachments,
            ),
        )
    }

    /**
     * "\n\n-- \n{signature}" placed above the quote, below where the user actually types —
     * mirrors common client UX. Empty when the account has no signature configured. Signature
     * and quoted content deliberately stay plain (unstyled) text — this doesn't attempt to
     * preserve the original message's rich formatting, just its words.
     */
    private fun signatureBlock(signature: String?): String =
        signature?.takeIf { it.isNotBlank() }?.let { "\n\n-- \n$it\n" } ?: ""

    private fun prefillFromSource(source: MessageEntity, ownAddress: String?, signatureBlock: String) {
        when (mode) {
            ComposeMode.REPLY -> {
                _uiState.update {
                    it.copy(
                        to = source.fromAddress.orEmpty(),
                        subject = withPrefix(source.subject, "Re:"),
                        bodyRuns = RichText.fromPlainText(signatureBlock),
                        quotedText = quoteBody(source),
                    )
                }
            }
            ComposeMode.REPLY_ALL -> {
                val ccRecipients = (splitAddresses(source.toAddresses) + splitAddresses(source.ccAddresses))
                    .filter { !it.equals(ownAddress, ignoreCase = true) && !it.equals(source.fromAddress, ignoreCase = true) }
                    .distinct()
                _uiState.update {
                    it.copy(
                        to = source.fromAddress.orEmpty(),
                        cc = ccRecipients.joinToString(", "),
                        subject = withPrefix(source.subject, "Re:"),
                        bodyRuns = RichText.fromPlainText(signatureBlock),
                        quotedText = quoteBody(source),
                    )
                }
            }
            ComposeMode.FORWARD -> {
                val html = source.bodyHtml
                if (html != null) {
                    // The rich-text editor can't represent arbitrary HTML formatting from the
                    // original message, so it isn't flattened into bodyRuns (that would lose
                    // images/layout, which was the actual bug) — it's carried as-is in quotedHtml
                    // and shown read-only below the editor (see ComposeScreen), then reattached
                    // verbatim in send()'s bodyHtml. bodyRuns stays just the signature: a blank
                    // slate for whatever note the user types above the forwarded content.
                    _uiState.update {
                        it.copy(
                            to = "",
                            subject = withPrefix(source.subject, "Fwd:"),
                            bodyRuns = RichText.fromPlainText(signatureBlock),
                            quotedHtml = html,
                        )
                    }
                } else {
                    val quoted = RichText.fromPlainText(signatureBlock + quoteBody(source))
                    _uiState.update { it.copy(to = "", subject = withPrefix(source.subject, "Fwd:"), bodyRuns = quoted) }
                }
            }
            ComposeMode.NEW -> Unit
        }
    }

    /** Starts bringing [source]'s attachments into this message — see [ComposeUiState.pendingAttachments]. */
    private fun addAttachmentsFrom(source: AttachmentSource) {
        _uiState.update { it.copy(pendingAttachments = source, pendingAttachmentsFailed = false) }
        pendingAttachmentsJob = viewModelScope.launch {
            val picked = runCatching {
                downloadAttachments(source).map { attachmentStorage.copyDownloadedForOutbox(it, draftId) }
            }.getOrNull()
            _uiState.update {
                when {
                    // Left out by the user in the meantime.
                    it.pendingAttachments != source -> it
                    picked == null -> it.copy(pendingAttachmentsFailed = true)
                    else -> it.copy(attachments = it.attachments + picked, pendingAttachments = null)
                }
            }
        }
    }

    fun retryPendingAttachments() {
        if (_uiState.value.pendingAttachmentsFailed) _uiState.value.pendingAttachments?.let(::addAttachmentsFrom)
    }

    fun leaveOutPendingAttachments() {
        _uiState.update { it.copy(pendingAttachments = null, pendingAttachmentsFailed = false) }
        pendingAttachmentsJob?.cancel()
    }

    /**
     * A forward asks the server what the email really contains, since an email cached before some
     * attachment type was recognized has no record of it. Copies already on this device are the
     * fallback (the user may have opened the attachments earlier and now be offline) — but only
     * if they cover every attachment, never a partial set.
     */
    private suspend fun downloadAttachments(source: AttachmentSource): List<DownloadedAttachment> {
        if (source.index == null) {
            return mailRepository.downloadAllAttachments(accountId, source.folderKey, source.uid).getOrElse { error ->
                mailRepository.getAttachments(accountId, source.folderKey, source.uid).map { cachedCopyOf(it) ?: throw error }
            }
        }
        val attachment = mailRepository.getAttachments(accountId, source.folderKey, source.uid).first { it.indexInMessage == source.index }
        return listOf(
            cachedCopyOf(attachment)
                ?: mailRepository.downloadAttachment(accountId, source.folderKey, source.uid, source.index).getOrThrow(),
        )
    }

    private suspend fun cachedCopyOf(attachment: AttachmentEntity): DownloadedAttachment? = withContext(Dispatchers.IO) {
        attachmentStorage.cachedBytes(attachment.id, attachment.fileName)
            ?.let { DownloadedAttachment(attachment.fileName, attachment.mimeType, it) }
    }

    private fun splitAddresses(addresses: String?): List<String> =
        addresses?.split(";", ",")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()

    private fun quoteBody(source: MessageEntity): String {
        val original = source.bodyText ?: source.bodyPreview
        val from = source.fromPersonal?.takeIf { it.isNotBlank() } ?: source.fromAddress ?: "unknown sender"
        val quotedLines = original.lines().joinToString("\n") { "> $it" }
        return "On a previous message, $from wrote:\n$quotedLines"
    }

    private fun withPrefix(subject: String?, prefix: String): String {
        val base = subject?.takeIf { it.isNotBlank() } ?: "(no subject)"
        return if (base.startsWith(prefix, ignoreCase = true)) base else "$prefix $base"
    }

    fun onToChange(value: String) = _uiState.update { it.copy(to = value) }
    fun onCcChange(value: String) = _uiState.update { it.copy(cc = value) }
    fun onBccChange(value: String) = _uiState.update { it.copy(bcc = value) }
    fun onSubjectChange(value: String) = _uiState.update { it.copy(subject = value) }
    fun showBccField() = _uiState.update { it.copy(showBcc = true) }

    /** The bridge from the rich-text field's plain [TextFieldValue] edits back into [ComposeUiState.bodyRuns]. */
    fun onBodyValueChange(new: TextFieldValue) {
        _uiState.update { current ->
            val oldText = RichText.plainTextOf(current.bodyRuns)
            val edits = current.bodyFieldEdits + 1
            if (new.text == oldText) {
                current.copy(bodySelection = new.selection, bodyFieldEdits = edits)
            } else {
                val newRuns = RichText.reconcileEdit(current.bodyRuns, oldText, new.text, current.pendingStyle)
                current.copy(bodyRuns = newRuns, bodySelection = new.selection, bodyFieldEdits = edits)
            }
        }
    }

    fun toggleBold() = toggleStyleAt(RichText::toggleBold) { it.copy(bold = !it.bold) }
    fun toggleItalic() = toggleStyleAt(RichText::toggleItalic) { it.copy(italic = !it.italic) }
    fun toggleUnderline() = toggleStyleAt(RichText::toggleUnderline) { it.copy(underline = !it.underline) }
    fun toggleStrikethrough() = toggleStyleAt(RichText::toggleStrikethrough) { it.copy(strikethrough = !it.strikethrough) }

    fun toggleBullet() {
        _uiState.update { current ->
            current.copy(bodyRuns = RichText.toggleBullet(current.bodyRuns, current.bodySelection.min))
        }
    }

    fun toggleNumbering() {
        _uiState.update { current ->
            current.copy(bodyRuns = RichText.toggleNumbering(current.bodyRuns, current.bodySelection.min))
        }
    }

    /** Only meaningful with a non-collapsed selection to link — a collapsed cursor has no text to turn into a link. */
    fun requestInsertLink() {
        if (!_uiState.value.bodySelection.collapsed) {
            _uiState.update { it.copy(showLinkDialog = true) }
        }
    }

    fun dismissLinkDialog() = _uiState.update { it.copy(showLinkDialog = false) }

    fun insertLink(url: String) {
        _uiState.update { current ->
            val selection = current.bodySelection
            if (selection.collapsed || url.isBlank()) return@update current.copy(showLinkDialog = false)
            current.copy(
                bodyRuns = RichText.setLink(current.bodyRuns, selection.min, selection.max, url),
                showLinkDialog = false,
            )
        }
    }

    /**
     * A non-collapsed selection restyles that range directly; a collapsed one (just a blinking
     * cursor, nothing to restyle) instead flips [ComposeUiState.pendingStyle], which
     * [onBodyValueChange] applies to whatever gets typed next.
     */
    private fun toggleStyleAt(applyToSelection: (List<TextRun>, Int, Int) -> List<TextRun>, flipPending: (PendingStyle) -> PendingStyle) {
        _uiState.update { current ->
            val selection = current.bodySelection
            if (selection.collapsed) {
                current.copy(pendingStyle = flipPending(current.pendingStyle))
            } else {
                current.copy(bodyRuns = applyToSelection(current.bodyRuns, selection.min, selection.max))
            }
        }
    }

    fun addAttachments(uris: List<Uri>) {
        viewModelScope.launch {
            _uiState.update { it.copy(filesBeingAdded = it.filesBeingAdded + uris.size, error = null) }
            for (uri in uris) {
                val picked = runCatching { attachmentStorage.copyForOutbox(uri, draftId) }.getOrNull()
                _uiState.update {
                    it.copy(
                        attachments = it.attachments + listOfNotNull(picked),
                        filesBeingAdded = it.filesBeingAdded - 1,
                        error = if (picked == null) "Couldn't attach one of the files — try adding it again" else it.error,
                    )
                }
            }
        }
    }

    fun removeAttachment(attachment: PickedAttachment) {
        _uiState.update { it.copy(attachments = it.attachments - attachment) }
        File(attachment.localFilePath).delete()
    }

    fun send() {
        val state = _uiState.value
        if (state.isSending || state.pendingAttachments != null || state.filesBeingAdded > 0) return
        val recipients = state.to.split(",", ";").map { it.trim() }.filter { it.isNotBlank() }
        if (recipients.isEmpty()) {
            _uiState.update { it.copy(error = "Add at least one recipient") }
            return
        }

        _uiState.update { it.copy(isSending = true, error = null) }
        viewModelScope.launch {
            val isReply = mode == ComposeMode.REPLY || mode == ComposeMode.REPLY_ALL || restoredInReplyTo != null
            val inReplyTo = sourceMessage?.messageIdHeader ?: restoredInReplyTo
            val references = sourceMessage?.messageIdHeader ?: restoredReferences
            // A forwarded HTML original (see quotedHtml) is reattached here rather than in
            // bodyRuns — it never went through the rich-text model, so RichText.toHtml never
            // touches it. The plain-text fallback part gets an equivalent flattened quote so
            // plain-text-only recipients still see the original content.
            val quotedHtml = state.quotedHtml
            // A reply's quoted original (see quotedText) never went through the rich-text model
            // either — it's reattached here behind an actual <hr>, matching how it's shown in
            // ComposeScreen: the new message on top, a rule, then the read-only original below.
            val quotedText = state.quotedText
            val bodyHtml = RichText.toHtml(state.bodyRuns) +
                (quotedHtml?.let { "<br><br>---------- Forwarded message ----------<br>$it" } ?: "") +
                (quotedText?.let { "<hr>${RichText.toHtml(RichText.fromPlainText(it))}" } ?: "")
            val body = RichText.plainTextOf(state.bodyRuns) +
                (sourceMessage?.takeIf { quotedHtml != null }?.let { "\n\n" + quoteBody(it) } ?: "") +
                (quotedText?.let { "\n\n----------\n$it" } ?: "")
            val draft = ComposeDraft(
                to = recipients,
                cc = state.cc.split(",", ";").map { it.trim() }.filter { it.isNotBlank() },
                bcc = state.bcc.split(",", ";").map { it.trim() }.filter { it.isNotBlank() },
                subject = state.subject,
                body = body,
                bodyHtml = bodyHtml,
                inReplyToMessageIdHeader = if (isReply) inReplyTo else null,
                referencesHeader = if (isReply) references else null,
            )
            saveMutex.withLock {
                mailRepository.attachFilesToOutbox(draftId, state.attachments)
                mailRepository.queueMessageForSending(accountId, draft, id = draftId)
            }
            // Only for a reply composed fresh this session — a resumed draft of a reply only
            // carries the parent's Message-ID header (see restoredInReplyTo), not its
            // accountId/folderKey/uid, so there's nothing to mark answered against.
            if (isReply) {
                sourceMessage?.let { source -> mailRepository.markAnswered(source.accountId, source.folderName, source.uid) }
            }
            mailRepository.deleteDraft(draftId)
            SyncScheduler.enqueueOutboxSend(appContext)
            _uiState.update { it.copy(isSending = false, sent = true) }
            // Fire-and-forget: recency just changed, so the OS share sheet's direct-share "recent
            // people" targets (see ContactShortcuts) should reflect it — but refreshing them is
            // never worth delaying the "sent" state the UI is already waiting on above.
            launch { ContactShortcuts.refresh(appContext, mailRepository) }
        }
    }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MS = 600L
    }
}
