package com.coursework.unifiedmail.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.coursework.unifiedmail.data.local.MailSecurity
import com.coursework.unifiedmail.data.remote.ImapConfig
import com.coursework.unifiedmail.data.remote.MailConnectionTester
import com.coursework.unifiedmail.data.remote.MailServerDefaults
import com.coursework.unifiedmail.data.remote.MailTestResult
import com.coursework.unifiedmail.data.remote.SmtpConfig
import com.coursework.unifiedmail.data.repository.AccountRepository
import com.coursework.unifiedmail.data.repository.NewAccount
import com.coursework.unifiedmail.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class ConnectionCheckStatus { IDLE, TESTING, SUCCESS, FAILED }

data class AddAccountUiState(
    val displayName: String = "",
    val emailAddress: String = "",
    val username: String = "",
    val password: String = "",
    val imapHost: String = "",
    val imapPort: String = "993",
    val imapSecurity: MailSecurity = MailSecurity.SSL_TLS,
    val smtpHost: String = "",
    val smtpPort: String = "465",
    val smtpSecurity: MailSecurity = MailSecurity.SSL_TLS,
    val connectionStatus: ConnectionCheckStatus = ConnectionCheckStatus.IDLE,
    val connectionMessage: String? = null,
    val isSaving: Boolean = false,
    val savedAccountId: String? = null,
    // What withEmailAddress last filled in automatically — lets it tell "still showing our own
    // guess" (keep it following the address) from "edited by hand" (leave it alone).
    val autoUsername: String? = null,
    val autoServers: MailServerDefaults.ServerGuess? = null,
) {
    /** Enough entered to attempt [AddAccountViewModel.testConnection] — doesn't require having passed one yet. */
    val canTestConnection: Boolean
        get() = displayName.isNotBlank() &&
            emailAddress.isNotBlank() &&
            username.isNotBlank() &&
            password.isNotBlank() &&
            imapHost.isNotBlank() &&
            imapPort.toIntOrNull() != null &&
            smtpHost.isNotBlank() &&
            smtpPort.toIntOrNull() != null

    /**
     * Also requires a passing connection test, unlike [canTestConnection] — a typo'd password or
     * host used to save an account that looked fine and only failed invisibly on its first
     * background sync. Any further edit to a connection-relevant field resets [connectionStatus]
     * back to IDLE (see AddAccountViewModel's on*Change functions), so a stale pass from before
     * that edit can't satisfy this.
     */
    val canSave: Boolean
        get() = canTestConnection && connectionStatus == ConnectionCheckStatus.SUCCESS
}

@HiltViewModel
class AddAccountViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val mailConnectionTester: MailConnectionTester,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AddAccountUiState())
    val uiState: StateFlow<AddAccountUiState> = _uiState.asStateFlow()

    fun onDisplayNameChange(value: String) = _uiState.update { it.copy(displayName = value) }

    fun onEmailAddressChange(value: String) = _uiState.update { it.withEmailAddress(value) }

    fun onUsernameChange(value: String) = _uiState.update { it.copy(username = value).invalidateConnectionCheck() }
    fun onPasswordChange(value: String) = _uiState.update { it.copy(password = value).invalidateConnectionCheck() }
    fun onImapHostChange(value: String) = _uiState.update { it.copy(imapHost = value).invalidateConnectionCheck() }
    fun onImapPortChange(value: String) = _uiState.update { it.copy(imapPort = value).invalidateConnectionCheck() }
    fun onImapSecurityChange(value: MailSecurity) =
        _uiState.update { it.copy(imapSecurity = value, imapPort = MailServerDefaults.imapPort(value).toString()).invalidateConnectionCheck() }
    fun onSmtpHostChange(value: String) = _uiState.update { it.copy(smtpHost = value).invalidateConnectionCheck() }
    fun onSmtpPortChange(value: String) = _uiState.update { it.copy(smtpPort = value).invalidateConnectionCheck() }
    fun onSmtpSecurityChange(value: MailSecurity) =
        _uiState.update { it.copy(smtpSecurity = value, smtpPort = MailServerDefaults.smtpPort(value).toString()).invalidateConnectionCheck() }

    /** A previous test's result stops being trustworthy once a connection-relevant field changes again — back to IDLE so [AddAccountUiState.canSave] can't be satisfied by a now-stale pass. */
    private fun AddAccountUiState.invalidateConnectionCheck(): AddAccountUiState =
        if (connectionStatus == ConnectionCheckStatus.IDLE) this else copy(connectionStatus = ConnectionCheckStatus.IDLE, connectionMessage = null)

    fun testConnection() {
        val state = _uiState.value
        val imapPort = state.imapPort.toIntOrNull()
        val smtpPort = state.smtpPort.toIntOrNull()
        if (imapPort == null || smtpPort == null) {
            _uiState.update {
                it.copy(connectionStatus = ConnectionCheckStatus.FAILED, connectionMessage = "Port must be a number")
            }
            return
        }

        _uiState.update { it.copy(connectionStatus = ConnectionCheckStatus.TESTING, connectionMessage = null) }

        viewModelScope.launch {
            val imapResult = mailConnectionTester.testImapLogin(
                ImapConfig(state.imapHost, imapPort, state.imapSecurity, state.username, state.password),
            )
            if (imapResult is MailTestResult.Failure) {
                _uiState.update {
                    it.copy(connectionStatus = ConnectionCheckStatus.FAILED, connectionMessage = "IMAP: ${imapResult.reason}")
                }
                return@launch
            }

            val smtpResult = mailConnectionTester.testSmtpLogin(
                SmtpConfig(state.smtpHost, smtpPort, state.smtpSecurity, state.username, state.password),
            )
            if (smtpResult is MailTestResult.Failure) {
                _uiState.update {
                    it.copy(connectionStatus = ConnectionCheckStatus.FAILED, connectionMessage = "SMTP: ${smtpResult.reason}")
                }
                return@launch
            }

            _uiState.update {
                it.copy(connectionStatus = ConnectionCheckStatus.SUCCESS, connectionMessage = "Connection successful")
            }
        }
    }

    fun saveAccount() {
        val state = _uiState.value
        val imapPort = state.imapPort.toIntOrNull() ?: return
        val smtpPort = state.smtpPort.toIntOrNull() ?: return
        if (!state.canSave) return

        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            val saved = accountRepository.addAccount(
                NewAccount(
                    displayName = state.displayName,
                    emailAddress = state.emailAddress,
                    username = state.username,
                    password = state.password,
                    imapHost = state.imapHost,
                    imapPort = imapPort,
                    imapSecurity = state.imapSecurity,
                    smtpHost = state.smtpHost,
                    smtpPort = smtpPort,
                    smtpSecurity = state.smtpSecurity,
                ),
            )
            // First account ever (or the only one left after others were removed) becomes the
            // default send account automatically — otherwise compose-from-Unified-Inbox and the
            // OS share sheet would have no account to act as until the user went and set one
            // manually in Settings. A second+ account never overrides whatever's already chosen.
            if (accountRepository.getAllAccountsOnce().size == 1) {
                settingsRepository.setDefaultAccountId(saved.id)
            }
            _uiState.update { it.copy(isSaving = false, savedAccountId = saved.id) }
        }
    }
}

/**
 * Best-effort autodiscovery: fills in username and host/port/security from the email domain
 * (see MailServerDefaults) as the address is typed. Each keeps following the address for as long
 * as it still holds what was last filled in automatically — the first guess used to stick, so
 * typing "me@example.com" froze the servers at whatever the address looked like when its first
 * dot was typed ("imap.example."). Once the user edits a field by hand it's left alone.
 */
internal fun AddAccountUiState.withEmailAddress(value: String): AddAccountUiState {
    val email = value.trim()
    var next = copy(emailAddress = value)
    var changed = false

    if (username.isBlank() || username == autoUsername) {
        next = next.copy(username = email, autoUsername = email)
        changed = changed || username != email
    }

    val serversUntouched = (imapHost.isBlank() && smtpHost.isBlank()) || autoServers?.let(::showsServers) == true
    if (serversUntouched) {
        val guess = MailServerDefaults.guessForEmail(email)
        next = if (guess != null) {
            next.copy(
                imapHost = guess.imapHost,
                imapPort = guess.imapPort.toString(),
                imapSecurity = guess.imapSecurity,
                smtpHost = guess.smtpHost,
                smtpPort = guess.smtpPort.toString(),
                smtpSecurity = guess.smtpSecurity,
                autoServers = guess,
            )
        } else {
            // Address no longer gives a usable domain (e.g. backspaced past it) — take back the
            // stale guess rather than leave servers for a domain the address no longer names.
            next.copy(imapHost = "", smtpHost = "", autoServers = null)
        }
        changed = changed || next.imapHost != imapHost || next.smtpHost != smtpHost
    }

    return if (changed && next.connectionStatus != ConnectionCheckStatus.IDLE) {
        next.copy(connectionStatus = ConnectionCheckStatus.IDLE, connectionMessage = null)
    } else {
        next
    }
}

private fun AddAccountUiState.showsServers(guess: MailServerDefaults.ServerGuess): Boolean =
    imapHost == guess.imapHost && imapPort == guess.imapPort.toString() && imapSecurity == guess.imapSecurity &&
        smtpHost == guess.smtpHost && smtpPort == guess.smtpPort.toString() && smtpSecurity == guess.smtpSecurity
