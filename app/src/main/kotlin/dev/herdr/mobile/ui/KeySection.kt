// Settings' key section: the phone's public key and how to install it, and
// the key itself: shown (behind the device's lock), or replaced, by a new one
// or by one you already have. One key per device: made here, unless you
// import yours.

package dev.herdr.mobile.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.os.Build
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.herdr.mobile.DialogState
import dev.herdr.mobile.SettingsViewModel
import dev.herdr.mobile.session.authorizedLine
import dev.herdr.mobile.session.installCommand
import dev.herdr.mobile.session.readKeyFile
import dev.herdr.mobile.session.reason
import dev.herdr.mobile.session.shortName
import dev.herdr.ssh.KeyPassphraseRequiredException
import dev.herdr.ssh.fingerprintOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun KeySection(vm: SettingsViewModel) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val public by vm.publicKey.collectAsStateWithLifecycle()
    val unreadable by vm.keyProblem.collectAsStateWithLifecycle()
    var copied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1500)
            copied = null
        }
    }
    val scope = rememberCoroutineScope()
    fun copyText(text: String, secret: Boolean) {
        scope.launch { clipboard.setClipEntry(clipOf(text, secret)) }
    }
    fun copy(what: String) {
        val k = public ?: return
        val text = when (what) {
            "command" -> installCommand(k)
            "line" -> authorizedLine(k)
            else -> k
        }
        copyText(text, secret = false)
        copied = what
    }
    // What's open: the private key on screen, the import, or the new-key question.
    var shown by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    var renewing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    SectionTitle("This phone's key", Lucide.KeyRound) {
        val dim = MaterialTheme.colorScheme.onSurfaceVariant
        IconButton(
            {
                val activity = context as? FragmentActivity ?: return@IconButton
                unlock(activity, "Show the private key", {
                    scope.launch {
                        try {
                            shown = vm.privateKey()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = e.reason
                        }
                    }
                }) { problem = it }
            },
            Modifier.size(32.dp),
        ) { Icon(Lucide.Eye, "Show private key", Modifier.size(18.dp), tint = dim) }
        IconButton({ importing = true }, Modifier.size(32.dp)) { Icon(Lucide.Upload, "Import key", Modifier.size(18.dp), tint = dim) }
        IconButton({ renewing = true }, Modifier.size(32.dp)) { Icon(Lucide.RefreshCw, "New key", Modifier.size(18.dp), tint = dim) }
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "The phone logs in with this key: one made here, or an SSH private key you import. " +
                "Run the install command once on each host that doesn't have it yet. That way the key can only connect to herdr-core, but herdr acts as your user there. " +
                "Where a config file keeps the keys (NixOS), add the restricted line there.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SelectionContainer {
                    Text(public ?: if (unreadable != null) "The key can't be opened." else "Loading the key…", style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono))
                }
                public?.let {
                    Text(
                        fingerprintOf(it),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = GeistMono),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ copy("command") }, enabled = public != null) {
                Icon(Lucide.Copy, null, Modifier.size(16.dp))
                Text(if (copied == "command") "Copied" else "Copy install command", Modifier.padding(start = 8.dp))
            }
            FilledTonalButton({ copy("line") }, enabled = public != null) {
                Text(if (copied == "line") "Copied" else "Restricted line")
            }
            FilledTonalButton({ copy("key") }, enabled = public != null) {
                Text(if (copied == "key") "Copied" else "Key only")
            }
            // Always: it also replaces a key that can't be opened.
            FilledTonalButton({ importing = true }) { Text("Import key") }
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }

    shown?.let { private ->
        SecureWindow()
        AlertDialog(
            onDismissRequest = { shown = null },
            title = { Text("Private key") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Anyone with this can log in as you wherever the key is installed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    SelectionContainer(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        Text(private, style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono))
                    }
                }
            },
            confirmButton = {
                TextButton({
                    copyText(private, secret = true)
                    shown = null
                }) { Text("Copy") }
            },
            dismissButton = { TextButton({ shown = null }) { Text("Close") } },
            // A window of its own: it's kept out of screenshots and recordings itself.
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        )
    }

    if (importing) ImportKeyDialog(vm) { importing = false }
    if (renewing) RenewKey(vm, { renewing = false }) { problem = it }
}

/**
 * Takes a private key you already have, pasted or from its file, in place of
 * the phone's. What's wrong with it shows here and the dialog stays, with
 * what was typed. That's only ever in memory (no rememberSaveable), and kept
 * out of screenshots, recordings and the recent apps.
 */
@Composable
private fun ImportKeyDialog(vm: SettingsViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val hosts by vm.hosts.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var private by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var fileName by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Exception?>(null) }
    val ready = private.isNotBlank() && !busy

    fun close() {
        private = ""
        passphrase = ""
        onClose()
    }
    /** [block], one at a time; what it throws is shown. */
    fun run(block: suspend () -> Unit) {
        busy = true
        failure = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            } finally {
                busy = false
            }
        }
    }
    fun submit() {
        if (!ready) return
        run {
            vm.importKey(private, passphrase.ifEmpty { null })
            close()
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            val file = withContext(Dispatchers.IO) { readKeyFile(context.contentResolver, uri) }
            private = file.text
            fileName = file.name
        }
    }

    SecureWindow()
    AlertDialog(
        // Not while it's being saved: it would go through all the same.
        onDismissRequest = { if (!busy) close() },
        title = { Text("Import key") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Paste an SSH private key, or pick its file. It's kept encrypted on this phone.", style = MaterialTheme.typography.bodyMedium)
                if (hosts.isNotEmpty()) {
                    Text(
                        "This replaces the phone's current key for good. Your hosts reconnect with the imported key, so it has to be installed on them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                FilledTonalButton(
                    {
                        try {
                            pick.launch(arrayOf("*/*"))
                        } catch (_: ActivityNotFoundException) {
                            failure = IllegalStateException("This device has no file picker. Paste the key instead.")
                        }
                    },
                    enabled = !busy,
                ) {
                    Icon(Lucide.File, null, Modifier.size(16.dp))
                    Text("Choose key file", Modifier.padding(start = 8.dp))
                }
                OutlinedTextField(
                    private,
                    {
                        private = it
                        fileName = null
                        failure = null
                    },
                    Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 220.dp).testTag("import-key"),
                    enabled = !busy,
                    label = { Text("Private key") },
                    placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----", style = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono)) },
                    supportingText = fileName?.let { { Text("From $it") } },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = GeistMono),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                )
                OutlinedTextField(
                    passphrase,
                    {
                        passphrase = it
                        failure = null
                    },
                    Modifier.fillMaxWidth().testTag("import-passphrase"),
                    enabled = !busy,
                    label = { Text("Passphrase (if encrypted)") },
                    singleLine = true,
                    isError = failure is KeyPassphraseRequiredException,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                )
                failure?.let { Text(it.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(::submit, enabled = ready) { Text(if (busy) "Importing…" else "Import") } },
        dismissButton = { TextButton(::close, enabled = !busy) { Text("Cancel") } },
        // A window of its own: it's kept out of screenshots and recordings itself.
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

/**
 * Asks before the phone's key is replaced, naming what it costs, then does it.
 * [failed]: what went wrong.
 */
@Composable
private fun RenewKey(vm: SettingsViewModel, onClose: () -> Unit, failed: (String) -> Unit) {
    val hosts by vm.hosts.collectAsStateWithLifecycle()
    // Every host added here trusts the current key; none will take the new one until it's added there.
    val names = hosts.map(::shortName).distinct()
    val detail = if (names.isEmpty()) "The current key is replaced for good."
    else "${names.joinToString(", ")} ${if (names.size == 1) "trusts" else "trust"} the current key. " +
        "After this, you'll have to add the new public key on ${if (names.size == 1) "it" else "each of them"} again."
    AppDialog(DialogState("Make a new key?", detail, "Replace key", destructive = true) {
        onClose()
        vm.regenerateKey(failed)
    }, onClose)
}

/**
 * The phone's key is saved but Android won't open it: no host can be reached.
 * It may only be for now, so it's tried again when you say so, and replaced
 * (by a new key or one you import) only once you confirm.
 */
@Composable
internal fun KeyUnreadableBanner(vm: SettingsViewModel) {
    val unreadable by vm.keyProblem.collectAsStateWithLifecycle()
    var importing by remember { mutableStateOf(false) }
    // Before the banner goes: coming back from the file picker tries the key again, and the dialog outlives one that opens.
    if (importing) ImportKeyDialog(vm) { importing = false }
    val why = unreadable ?: return
    var renewing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    Surface(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp).testTag("key-unreadable"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text("No host can be reached", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            Text(why.reason, Modifier.padding(top = 4.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium)
            problem?.let { Text(it, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.End) {
                TextButton({ importing = true }) { Text("Import key") }
                TextButton({ renewing = true }) { Text("Make a new key", color = MaterialTheme.colorScheme.error) }
                TextButton(vm::retryKey) { Text("Try again") }
            }
        }
    }
    if (renewing) RenewKey(vm, { renewing = false }) { problem = it }
}

/** Keeps the app's window out of screenshots, recordings and the recent apps while it's on screen. */
@Composable
private fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/**
 * Asks for the device's lock (fingerprint, face, PIN, pattern) before [then].
 * No lock set up, or it failed: [refused] says why. Cancelling says nothing.
 */
private fun unlock(activity: FragmentActivity, title: String, then: () -> Unit, refused: (String) -> Unit) {
    // Strong biometrics or the screen lock; before Android 11 that pair can't be asked for, so weak ones count too.
    val allowed = if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_WEAK or DEVICE_CREDENTIAL
    if (BiometricManager.from(activity).canAuthenticate(allowed) != BiometricManager.BIOMETRIC_SUCCESS) {
        return refused("Set a screen lock on this device first.")
    }
    val prompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = then()
            override fun onAuthenticationError(code: Int, message: CharSequence) {
                val cancelled = code == BiometricPrompt.ERROR_USER_CANCELED ||
                    code == BiometricPrompt.ERROR_NEGATIVE_BUTTON || code == BiometricPrompt.ERROR_CANCELED
                if (!cancelled) refused(message.toString())
            }
        },
    )
    prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setAllowedAuthenticators(allowed).build())
}

/** For the clipboard; a [secret] is marked sensitive, so Android doesn't preview it. */
private fun clipOf(text: String, secret: Boolean): ClipEntry {
    val clip = ClipData.newPlainText(if (secret) "SSH private key" else "SSH public key", text)
    if (secret) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    return ClipEntry(clip)
}
