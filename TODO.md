# Follow-up from the code/UX audit (2026-11-14)

Already fixed: TLS certificate validation was disabled (`ssl.trust = "*"`) and STARTTLS could
silently downgrade to plaintext — both fixed in `data/remote/MailSessionFactory.kt`.

Everything below is still open unless checked off. Delete whatever you decide not to do.

## Reliability

- [x] **Send failures are invisible.** Fixed: `MailRepository.observeFailedOutbox`/
      `retryOutboxItem`/`discardOutboxItem` + a "Couldn't send" section on the Drafts screen
      (`DraftListScreen.kt`) showing the failure reason with Retry/Discard. Tested
      (`MailRepositoryTest`) and pushed. Not done: no push notification/badge for it yet, and
      Retry/Discard only — no "Edit" (the draft row is already gone by the time something
      reaches the outbox, so there's nothing to reopen; Discard + compose a fresh message is the
      current equivalent).
- [x] **Gmail/Outlook.com onboarding fails with no useful hint.** Fixed: `describeMailError` now
      takes an optional host and gives a provider-specific App Password hint for a known
      Gmail/Outlook/Hotmail/Live host instead of the generic message — threaded through
      `MailConnectionTester` (the Add Account "Test connection" moment) and every
      `MailRepository` sync/move/search/outbox-send failure path that already had a host in
      scope. Tested (`MailErrorMessagesTest`) and pushed.
- [x] **Save isn't gated on a successful connection test.** Fixed: `AddAccountUiState.canSave`
      now also requires `connectionStatus == SUCCESS`; any further edit to a connection-relevant
      field resets that back to IDLE so a stale pass can't satisfy it. Tested
      (`AddAccountUiStateTest`) and pushed.
- [x] No test coverage on the send path — partially fixed. Added `SmtpSenderImplTest` (MIME
      construction + the error-wrapping contract via a pre-network failure) and
      `MailErrorMessagesTest`. **Still untested, and likely to stay that way without new test
      infrastructure:** `MailConnectionTester`'s two connect functions have no non-network code
      path to exercise (connecting *is* the entire function, unlike `SmtpSender.send` which
      builds a message object first) — and a real socket attempt hangs unpredictably in this
      project's test-running environment rather than failing fast, so a reliable test here needs
      either a mocking framework (Mockito/MockK — not currently a dependency) or a fake/local
      mail server (e.g. GreenMail). `CredentialStore`/`MailIdleService`/`SyncScheduler` remain
      untested too — they depend on real Android framework classes (EncryptedSharedPreferences,
      a foreground Service, WorkManager) that need Robolectric or instrumented tests, neither of
      which this project has set up.
- [x] **`MailIdleService.runIdleLoop` retries forever on a missing credential.** Fixed: a
      dedicated `MissingCredentialsException` + 1-hour backoff instead of the usual max-5-minute
      one — stops hammering reconnect for an account that can never succeed until the user
      re-enters a password, while still recovering on its own if they do. Pushed (not unit
      tested — `MailIdleService` depends on a real Android foreground `Service`; see the test
      coverage item above for why that needs Robolectric/instrumented tests this project doesn't
      have set up).
- [x] **`folderSyncMutexes` grows unbounded.** Fixed: evicted alongside everything else
      `deleteAccountAndCache` already cleans up for a removed account. Pushed.

## UX

- [x] **Manual IMAP/SMTP host/port fields are always shown on Add Account.** Fixed: collapsed
      behind a "Manual setup" disclosure (`AddAccountScreen.kt`), pre-filled but hidden by
      default, with a hint when settings were auto-filled. Pushed.
- [x] **"Default view"/"Default send account" read as near-identical rows.** Fixed: added a
      caption slot to `SettingRow`, used for both. Pushed.
- [x] **Per-account signature isn't hinted at anywhere.** Fixed: a one-line pointer in Settings
      ("each account's signature can be set from Manage accounts in the drawer menu"), right
      below the account-related settings. Pushed.
- [x] **Zero-account empty state has no inline action.** Fixed: `EmptyState` now takes an
      optional `actionLabel`/`onAction`; Unified Inbox's empty state offers "Add account"
      directly, skipping the account-list screen. Pushed.
- [x] **Folder list's loading vs. empty state.** Checked — already handled correctly:
      `FolderListViewModel._isLoading` defaults to `true` and `FolderListScreen` only shows "No
      folders" once loading has actually finished with no error. No change needed.

## Follow-up from the second audit (2026-11-15)

A fresh pass focused on everything added since the first audit (Share-to-email, OS share-sheet,
default send account, bulk move, outbox retry/discard, Add Account disclosure, auth hints).

- [x] **`defaultAccountId` was silently ignored for sharing whenever "Default view" was pinned to
      a specific account.** Fixed: `MainActivity.kt`'s share-account resolution now checks
      `defaultAccountId` first, unconditionally of `defaultViewAccountId` — they answer different
      questions and one was overriding the other. Pushed.
- [x] **The Gmail/Outlook App Password hint got truncated in the one place it mattered most.**
      Fixed: `DraftListScreen.kt`'s failed-outbox row no longer caps the error text at 2 lines —
      the hint is several sentences long and needs to be fully readable there. Pushed.
- [x] **"Couldn't send" had zero proactive signal.** Partially fixed: a count badge on the
      drawer's "Drafts" row (`AppDrawerContent.kt`, sourced from
      `UnifiedInboxViewModel.failedOutboxCount` / `MailRepository.observeFailedOutbox`), reachable
      from every screen the drawer opens from. Pushed. Not done: no push notification, and the
      per-account Inbox screen has no drawer/Drafts entry point at all, so this badge isn't
      visible from there.
- [x] **A connection-test failure on Add Account didn't react at all.** Fixed: "Manual setup"
      now auto-expands the moment `connectionStatus` becomes `FAILED`, so the fields are visible
      right where the error is. Pushed.
- [x] **Unified Inbox's disabled "Move to" icon gave no explanation.** Fixed: the icon is now
      always tappable; a mixed-account selection shows a Snackbar explaining why instead of just
      dimming with no feedback. Pushed.
- [x] **A failed outbox attachment read could crash, and raced Discard against a background
      flush.** Fixed: a per-outbox-item `Mutex` (evicted once the item is gone, same pattern as
      `folderSyncMutexes`) now serializes `sendOutboxItem` against `discardOutboxItem`, the
      attachment-bytes read is wrapped in `runCatching`, and the row's existence is re-checked
      once the lock is actually held. Tested (`MailRepositoryTest`) and pushed.
- [x] **`ContactShortcuts.refresh`'s remove-then-add wasn't atomic.** Fixed: now adds the new
      shortcut set before removing anything stale — worst case on an interruption is a brief
      superset of old+new, never zero. Pushed.
- [ ] Direct Share shortcuts aren't per-account aware — tapping "Share to Jane" always uses the
      default account even if Jane was only ever emailed from a different one. Known
      simplification, not currently worth the complexity of tracking per-contact account history.
- [x] **`EXTRA_SHORTCUT_ID` trust wasn't documented.** Fixed: added a comment at the one place
      it's read (`MainActivity.kt`) explaining it's untrusted input and why that's acceptable here
      (only ever pre-fills a fully editable, review-before-send field). Pushed.

## Follow-up from the third audit (2026-12-05)

A security-focused pass over file handling, the share entry point, and HTML rendering.

- [x] **Attachment filenames were used as raw paths.** A sender-controlled MIME filename (or a
      sharing app's `DISPLAY_NAME`) like `../../shared_prefs/x.xml` went straight into
      `File(dir, fileName)`, letting it write outside the attachment cache — including into the
      app's private storage. Fixed: `safeFileName()` (`data/files/SafeFileName.kt`) reduces every
      such name to one safe path segment, and `childFileWithin()` refuses anything that still
      resolves outside its directory; applied at every `AttachmentStorage` write. Tested
      (`SafeFileNameTest`) and pushed.
- [x] **The share entry point would attach the app's own private files.** `MainActivity` is
      exported, and `EXTRA_STREAM` Uris are read with this app's permissions, so another app could
      hand it `file:///data/data/<us>/...` or one of our own FileProvider Uris (with "To"
      pre-filled via `EXTRA_SHORTCUT_ID`). Fixed: `isAcceptableSharedUri()`
      (`data/share/SharedUriPolicy.kt`) accepts only `content://` Uris from other apps' providers,
      checked in `MainActivity` and again in `AttachmentStorage.copyForOutbox`. Tested
      (`SharedUriPolicyTest`) and pushed.
- [x] **"Show remote content" off still loaded remote stylesheets/fonts/frames.** Only
      `blockNetworkImage` was set, so a tracking `<link rel=stylesheet>` still fired. Fixed:
      `HtmlMessageBody` now sets `blockNetworkLoads` too, reloading the message when the user opts
      in. Checked on-device; pushed.

## Deferred — worth revisiting only if it actually becomes a complaint

Correct as-is today; the cost of fixing is real (see strategy) and nobody's reported friction yet.
Revisit if that changes rather than preemptively.

- [ ] **Every single IMAP action (flag, move, open one attachment, sync) opens a brand-new
      connect+TLS+login round trip** rather than reusing a short-lived connection across
      back-to-back operations — correct, just slower than necessary on bad networks. Declined
      2026-11-15 ("everything feels fine right now").

      **Strategy, if this gets picked up later:**
      1. Per-account connection cache (e.g. `ConcurrentHashMap<accountId, Store>`) in
         `ImapClient.kt` — keep a `Store` open after a successful connect instead of closing it
         at the end of each of its ~10 functions.
      2. Check the cache first before each operation; a cached connection can still have gone
         stale silently (IMAP servers idle-timeout connections without warning), so every call
         site still needs a "retry once, reconnecting fresh" fallback regardless.
      3. Evict on account deletion (same place as the `folderSyncMutexes` cleanup above) and
         probably on an idle timer too — no reason to hold a socket open for an account the user
         hasn't touched in 10 minutes.
      4. Unrelated to `MailIdleService`'s own long-lived IDLE connection — this cache is only for
         the short, one-off operations in `ImapClient`.

      **Why it's medium-risk, not a quick win:** touches the most-exercised file in the app
      (~10 call sites, not isolable to one function), needs its own per-account concurrency story
      (two operations racing to reconnect at once is exactly the shape of bug this app's history
      shows surfaces months later as "duplicate notifications"), and there's no way in this
      environment to soak-test it against a real flaky mail server, which is the actual failure
      mode this kind of caching tends to break under.
