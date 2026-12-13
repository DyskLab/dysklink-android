package id.phonelink.android.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import id.phonelink.android.core.Totp
import id.phonelink.android.core.TotpAccount
import id.phonelink.android.core.TotpBackup
import id.phonelink.android.core.TotpBook
import id.phonelink.android.core.TotpEntry
import id.phonelink.android.core.TotpParsed
import id.phonelink.android.core.TotpSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private typealias TotpOut = List<Pair<String, TotpSync>>

@Composable
fun AuthenticatorHomeCard(onOpen: () -> Unit) = ScanToolCard(
    Icons.Rounded.Shield, Palette.Violet, "Authenticator",
    "Two-factor codes, kept encrypted here", onOpen,
)

/** Two-factor codes: accounts and their codes, adding more, syncing with the user's other devices, and backups. */
@Composable
fun AuthenticatorScreen(book: TotpBook?, change: ((TotpBook) -> TotpOut) -> Unit, onBack: () -> Unit) {
    FeatureScaffold("Authenticator", onBack) {
        if (book == null) {
            Text("The authenticator isn't ready yet.", color = Palette.TextSecondary, fontSize = 13.sp)
        } else {
            AuthenticatorBody(book, change)
        }
    }
}

@Composable
private fun AuthenticatorBody(book: TotpBook, change: ((TotpBook) -> TotpOut) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(book) {
        book.onChange = { revision++ }
        onDispose { book.onChange = null }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    @Suppress("UNUSED_EXPRESSION") revision
    val state = book.state
    val live = state.live
    val connected = book.connected

    var addOpen by remember { mutableStateOf(false) }
    var addText by remember { mutableStateOf("") }
    var issuer by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var confirmSync by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renaming by remember { mutableStateOf<TotpAccount?>(null) }
    var renameIssuer by remember { mutableStateOf("") }
    var renameName by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var backupMessage by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun addParsed(parsed: TotpParsed): Boolean {
        parsed.error?.let { message = it to true; return false }
        var added = 0
        change { b -> b.add(parsed.entries).also { added = it.first }.second }
        var text = when (added) { 0 -> "Those accounts are already here."; 1 -> "Added 1 account."; else -> "Added $added accounts." }
        if (parsed.skipped > 0) text += " ${parsed.skipped} couldn't be used (counter-based or unsupported)."
        message = text to false
        return added > 0
    }

    val unavailable = remember { playServicesProblem(context) }
    fun scan() {
        message = null
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { code -> code.rawValue?.let { addParsed(Totp.parse(it)) } }
            .addOnFailureListener { message = "The scanner couldn't open. Try again, or paste the link instead." to true }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = runCatching { TotpBackup.export(book.state.live.map { TotpEntry(it.issuer, it.name, it.secret, it.algorithm, it.digits, it.period) }, password) }
        text.onSuccess {
            runCatching { context.contentResolver.openOutputStream(uri)?.use { out -> out.write(it.toByteArray()) } }
                .onSuccess { backupMessage = "Saved ${book.state.live.size} accounts." to false }
                .onFailure { backupMessage = "Couldn't save the backup." to true }
        }.onFailure { backupMessage = "Couldn't save the backup." to true }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readNBytes(5_000_000).toString(Charsets.UTF_8) } }.getOrNull()
        if (text == null) { backupMessage = "Couldn't read that file." to true; return@rememberLauncherForActivityResult }
        runCatching { TotpBackup.import(text, password) }
            .onSuccess { entries ->
                var added = 0
                change { b -> b.add(entries).also { added = it.first }.second }
                backupMessage = "Restored $added of ${entries.size} accounts; the rest were already here." to false
                password = ""
            }
            .onFailure { backupMessage = (it.message ?: "Couldn't restore that backup.") to true }
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        book.vaultError?.let {
            GlassCard {
                Text("Codes can't be kept safely", color = Palette.CoralText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text("$it Unlock this phone and try again.", color = Palette.TextSecondary, fontSize = 12.sp)
            }
        }
        state.removedBy?.let { by ->
            GlassCard {
                Text("Removed from authenticator sync", color = Palette.AmberText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "${state.peers[by]?.name ?: "Another device"} removed this phone from sync, so the codes here were deleted. " +
                        "Sync stays off until another device allows this phone again.",
                    color = Palette.TextSecondary, fontSize = 12.sp,
                )
            }
        }

        // With no accounts the form is already open; with some, a button opens and closes it.
        if (live.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (live.size == 1) "1 account" else "${live.size} accounts",
                    color = Palette.TextSecondary, fontSize = 14.sp, modifier = Modifier.weight(1f),
                )
                SecondaryButton(if (addOpen) "Close" else "Add account") { addOpen = !addOpen }
            }
        }
        if (addOpen || live.isEmpty()) GlassCard {
            Text("Add an account", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            PrimaryButton("Scan a QR code", Modifier.fillMaxWidth()) { if (unavailable != null) message = unavailable to true else scan() }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = addText, onValueChange = { addText = it.take(4000) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text("otpauth:// link, Google export, or secret key") },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(issuer, { issuer = it.take(100) }, Modifier.weight(1f), singleLine = true, label = { Text("Service") })
                OutlinedTextField(name, { name = it.take(100) }, Modifier.weight(1f), singleLine = true, label = { Text("Account") })
            }
            Spacer(Modifier.height(8.dp))
            SecondaryButton("Add", Modifier.fillMaxWidth()) {
                if (addParsed(Totp.parse(addText, issuer, name))) { addText = ""; issuer = ""; name = "" }
            }
            message?.let { (text, error) ->
                Spacer(Modifier.height(8.dp))
                Text(text, color = if (error) Palette.CoralText else Palette.MintText, fontSize = 12.sp)
            }
        }

        if (live.isEmpty()) {
            GroupNote("No accounts yet. Scan a QR code above, or turn sync on to get the ones from your other devices.")
        }
        run {
            for (account in live) {
                val code = Totp.code(account, now)
                val left = Totp.secondsLeft(account.period, now)
                val urgent = left <= 5
                GlassCard {
                    if (renaming?.id == account.id) {
                        OutlinedTextField(renameIssuer, { renameIssuer = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Service") })
                        OutlinedTextField(renameName, { renameName = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Account") })
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrimaryButton("Save") {
                                if (Totp.cleanText(renameIssuer).isNotEmpty() || Totp.cleanText(renameName).isNotEmpty()) {
                                    change { it.rename(account.id, renameIssuer, renameName) }
                                    renaming = null
                                } else message = "Give the account a name." to true
                            }
                            SecondaryButton("Cancel") { renaming = null }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(account.title, color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                if (account.issuer.isNotEmpty()) Text(account.name, color = Palette.TextSecondary, fontSize = 12.sp, maxLines = 1)
                            }
                            Text(
                                if (code.isEmpty()) "Can't read" else grouped(code),
                                color = if (urgent) Palette.AmberText else Palette.MintText,
                                fontSize = 28.sp, fontWeight = FontWeight.Bold,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Palette.Stroke)) {
                            Box(
                                Modifier.fillMaxWidth(left.toFloat() / account.period).height(4.dp)
                                    .background(if (urgent) Palette.Amber else Palette.Mint),
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            ToolLink("Copy", Palette.Mint) {
                                if (code.isNotEmpty()) {
                                    copyCode(context, code)
                                    message = "Copied the code for ${account.title}. It isn't sent to your other devices." to false
                                    scope.launch {
                                        delay(30_000)
                                        clearCopied(context, code)
                                    }
                                }
                            }
                            ToolLink("Rename", Palette.TextSecondary) {
                                renameIssuer = account.issuer; renameName = account.name; renaming = account
                            }
                            if (deleting == account.id) {
                                ToolLink("Delete everywhere?", Palette.Coral) { deleting = null; change { it.delete(account.id) } }
                            } else {
                                ToolLink("Delete", Palette.Coral) { deleting = account.id }
                            }
                        }
                    }
                }
            }
        }

        GlassCard {
            Text("Sync with your devices", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                if (state.on) "Sync is on. These codes are kept on this phone and on your other paired devices that turned it on."
                else "Sync is off. Keep your 2FA codes on this phone and on your other paired devices that turn this on.",
                color = Palette.TextSecondary, fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            if (state.on) {
                SecondaryButton("Turn off sync") { change { it.setOn(false).second } }
            } else if (!confirmSync) {
                SecondaryButton("Turn on sync…") { if (!book.removed) confirmSync = true }
            }
            if (confirmSync) {
                Spacer(Modifier.height(8.dp))
                Text("Your codes will be on more than one device", color = Palette.AmberText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Two-factor codes protect an account because they live on a device only you hold. Anyone who gets into any device " +
                        "in this list can see every code. Turn this on only for devices you keep locked, and remove a device from sync " +
                        "right away if it's lost.",
                    color = Palette.TextPrimary, fontSize = 12.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton("Turn on sync") { confirmSync = false; change { it.setOn(true).second } }
                    SecondaryButton("Cancel") { confirmSync = false }
                }
            }
            confirmRemove?.let { (id, deviceName) ->
                Spacer(Modifier.height(8.dp))
                Text("Remove $deviceName from authenticator sync?", color = Palette.CoralText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "$deviceName deletes all its codes the next time it connects, and stops getting changes. Do this if it's lost or no " +
                        "longer yours. Your accounts stay on your other devices.",
                    color = Palette.TextPrimary, fontSize = 12.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton("Remove", tint = Palette.Coral) { confirmRemove = null; change { it.setRemoved(id, deviceName, true) } }
                    SecondaryButton("Cancel") { confirmRemove = null }
                }
            }
            val devices = state.peers.entries.sortedBy { it.value.name.lowercase() }
            val orphans = state.devices.filter { it.removed && state.peers[it.id] == null }
            if (devices.isEmpty() && orphans.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "No paired computer with the authenticator yet. Paired computers that turn this on share codes with this phone.",
                    color = Palette.TextSecondary, fontSize = 12.sp,
                )
            }
            for ((id, peer) in devices) DeviceRow(book, id, peer.name, peer.on, id in connected, state.on, { confirmRemove = id to peer.name }) {
                change { it.setRemoved(id, peer.name, false) }
            }
            for (device in orphans) DeviceRow(book, device.id, device.name.ifEmpty { "Unknown device" }, false, false, state.on, {}) {
                change { it.setRemoved(device.id, device.name, false) }
            }
        }

        GlassCard {
            Text("Backup", color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "A backup file keeps every account, protected by a password you choose. Anyone with the file and the password can read your codes, so keep both safe.",
                color = Palette.TextSecondary, fontSize = 12.sp,
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it.take(200) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                label = { Text("Password for the backup file") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton("Save a backup") {
                    if (password.isEmpty() || live.isEmpty()) backupMessage = "Type a password, and add an account first." to true
                    else export.launch("DyskLink-authenticator.${TotpBackup.EXTENSION}")
                }
                SecondaryButton("Restore") {
                    if (password.isEmpty()) backupMessage = "Type the backup's password first." to true else import.launch(arrayOf("*/*"))
                }
            }
            backupMessage?.let { (text, error) ->
                Spacer(Modifier.height(8.dp))
                Text(text, color = if (error) Palette.CoralText else Palette.MintText, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun DeviceRow(
    book: TotpBook, id: String, name: String, on: Boolean, connected: Boolean, mine: Boolean,
    onRemove: () -> Unit, onAllow: () -> Unit,
) {
    val removed = book.isRemoved(id)
    val status = when {
        removed -> "Removed"
        !connected -> "Not connected"
        !on -> "Sync is off there"
        !mine -> "Waiting for you to turn sync on"
        else -> "Syncing"
    }
    Spacer(Modifier.height(8.dp))
    ListGroup {
        ListRow(
            Icons.Rounded.Devices,
            when {
                removed -> TileColor.Red
                connected && on && mine -> TileColor.Green
                else -> TileColor.Gray
            },
            name, status,
        ) {
            if (removed) ToolLink("Allow again", Palette.Mint, onAllow) else ToolLink("Remove from sync", Palette.Coral, onRemove)
        }
    }
}

private fun grouped(code: String): String = if (code.length < 6) code else "${code.take(code.length / 2)} ${code.drop(code.length / 2)}"

/** The code is marked sensitive, so the keyboard and clipboard history skip it and it's never synced. */
private fun copyCode(context: Context, code: String) {
    val clip = ClipData.newPlainText("Code", code)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

/** Takes the code off the clipboard if it's still the one copied. */
private fun clearCopied(context: Context, code: String) {
    val manager = context.getSystemService(ClipboardManager::class.java)
    val current = runCatching { manager.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
    if (current == code) runCatching { manager.clearPrimaryClip() }
}
