package id.phonelink.android.core

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The authenticator: two-factor codes (TOTP, RFC 6238) kept on every paired device that turns on "Sync
// authenticator codes". See "Authenticator" in mac/docs/PROTOCOL.md. The Mac (Authenticator.swift) and the desktop
// app (authenticator.rs) follow the same rules, so a change here goes there too.

/** One account. A deleted one is a tombstone with an empty secret, issuer, and name. */
@Serializable
data class TotpAccount(
    val id: String,
    val issuer: String = "",
    val name: String = "",
    val secret: String = "",
    val algorithm: String = "SHA1",
    val digits: Int = 6,
    val period: Int = 30,
    val updated: Long = 0,
    val deleted: Boolean = false,
) {
    /** What the list shows: the issuer, or the name when there's no issuer. */
    val title: String get() = issuer.ifEmpty { name }

    /** The text that breaks a tie between two records with the same [updated], compared as UTF-8 bytes. */
    internal val tieKey: String get() = listOf(issuer, name, secret, algorithm, digits.toString(), period.toString()).joinToString("\n")

    override fun toString(): String = "TotpAccount($id, deleted=$deleted)"
}

/** "Remove from authenticator sync" or "Allow again", written by device [by] about device [id]. */
@Serializable
data class TotpDevice(val id: String, val name: String = "", val removed: Boolean = false, val updated: Long = 0, val by: String = "")

/** The content of `totp.sync`. */
@Serializable
data class TotpSync(val on: Boolean, val devices: List<TotpDevice> = emptyList(), val accounts: List<TotpAccount>? = null) {
    override fun toString(): String = "TotpSync(on=$on, devices=${devices.size}, accounts=${accounts?.size})"
}

/** What one account needs before it gets an ID: from a link, a QR picture, a secret, or a backup. */
@Serializable
data class TotpEntry(
    val issuer: String = "",
    val name: String = "",
    val secret: String,
    val algorithm: String = "SHA1",
    val digits: Int = 6,
    val period: Int = 30,
) {
    override fun toString(): String = "TotpEntry($issuer, $name)"
}

/** Accounts read from text, and how many were left out (HOTP, MD5) or why nothing could be read. */
data class TotpParsed(val entries: List<TotpEntry>, val skipped: Int = 0, val error: String? = null)

object Totp {
    const val MAX_RECORDS = 2000
    const val MAX_TEXT = 100
    const val MIN_SECRET = 8
    const val MAX_SECRET = 256
    val ALGORITHMS = listOf("SHA1", "SHA256", "SHA512")
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** The code at [timeMs], or an empty string when the secret can't be read. */
    fun code(secret: String, algorithm: String, digits: Int, period: Int, timeMs: Long): String {
        val key = base32Decode(secret) ?: return ""
        if (key.isEmpty() || period <= 0) return ""
        val counter = Math.floorDiv(timeMs / 1000, period.toLong())
        val mac = Mac.getInstance("Hmac" + (algorithm.takeIf { it in ALGORITHMS } ?: "SHA1"))
        mac.init(SecretKeySpec(key, "RAW"))
        val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array())
        val offset = hash.last().toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or (hash[offset + 3].toInt() and 0xff)
        var mod = 1L
        repeat(digits) { mod *= 10 }
        return (binary % mod).toString().padStart(digits, '0')
    }

    fun code(account: TotpAccount, timeMs: Long): String = code(account.secret, account.algorithm, account.digits, account.period, timeMs)

    /** Whole seconds until the code changes, from [period] down to 1. */
    fun secondsLeft(period: Int, timeMs: Long): Int = period - Math.floorMod(Math.floorDiv(timeMs, 1000L), period.toLong()).toInt()

    /** Upper case without spaces, dashes, or padding, or null when it isn't Base32 of a usable length. */
    fun normalizeSecret(text: String): String? {
        val clean = text.filterNot { it.isWhitespace() || it == '-' || it == '=' }.uppercase()
        if (clean.length !in MIN_SECRET..MAX_SECRET || clean.any { it !in ALPHABET }) return null
        return clean
    }

    fun base32Decode(text: String): ByteArray? {
        val out = ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (char in text) {
            if (char == '=' || char.isWhitespace() || char == '-') continue
            val value = ALPHABET.indexOf(char.uppercaseChar())
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                out.write((buffer shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return out.toByteArray()
    }

    fun base32Encode(bytes: ByteArray): String {
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /** Trimmed to one line of at most [MAX_TEXT] characters. */
    fun cleanText(text: String): String = text.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(MAX_TEXT)

    /** Null when the entry can be saved, or what's wrong with it. */
    fun check(entry: TotpEntry): String? = when {
        normalizeSecret(entry.secret) == null -> "That secret isn't valid. It's a Base32 key of letters A to Z and digits 2 to 7."
        entry.algorithm !in ALGORITHMS -> "${entry.algorithm} codes aren't supported."
        entry.digits != 6 && entry.digits != 8 -> "Only 6 or 8 digit codes are supported."
        entry.period !in 15..300 -> "The code length must be between 15 and 300 seconds."
        cleanText(entry.issuer).isEmpty() && cleanText(entry.name).isEmpty() -> "Give the account a name."
        else -> null
    }

    /** Whether a record from another device follows the rules. */
    fun valid(account: TotpAccount): Boolean {
        if (account.id.isEmpty() || account.id.length > 64) return false
        if (account.deleted) return account.secret.isEmpty() && account.issuer.isEmpty() && account.name.isEmpty()
        return check(TotpEntry(account.issuer, account.name, account.secret, account.algorithm, account.digits, account.period)) == null &&
            account.secret == normalizeSecret(account.secret) && account.issuer.length <= MAX_TEXT && account.name.length <= MAX_TEXT
    }

    /**
     * Accounts from an `otpauth://totp/` link, a Google Authenticator `otpauth-migration://` export, or a bare Base32
     * secret (with [issuer] and [name] from the form).
     */
    fun parse(text: String, issuer: String = "", name: String = ""): TotpParsed {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("otpauth-migration://") -> parseMigration(trimmed)
            lower.startsWith("otpauth://") -> parseLink(trimmed)
            else -> {
                val secret = normalizeSecret(trimmed) ?: return TotpParsed(emptyList(), error = "Paste an otpauth:// link or a Base32 secret.")
                val entry = TotpEntry(cleanText(issuer), cleanText(name), secret)
                check(entry)?.let { TotpParsed(emptyList(), error = it) } ?: TotpParsed(listOf(entry))
            }
        }
    }

    private fun parseLink(text: String): TotpParsed {
        val uri = runCatching { URI(text.replace(" ", "%20")) }.getOrNull() ?: return TotpParsed(emptyList(), error = "That link can't be read.")
        when (uri.host?.lowercase()) {
            "totp" -> Unit
            "hotp" -> return TotpParsed(emptyList(), skipped = 1, error = "Counter-based (HOTP) codes aren't supported.")
            else -> return TotpParsed(emptyList(), error = "That link can't be read.")
        }
        val params = query(uri.rawQuery)
        val label = decode(uri.rawPath.orEmpty().removePrefix("/"))
        val labelIssuer = label.substringBefore(':', "").trim()
        val account = if (label.contains(':')) label.substringAfter(':').trim() else label.trim()
        val entry = TotpEntry(
            issuer = cleanText(params["issuer"] ?: labelIssuer),
            name = cleanText(account),
            secret = normalizeSecret(params["secret"].orEmpty()) ?: return TotpParsed(emptyList(), error = "The link has no valid secret."),
            algorithm = (params["algorithm"] ?: "SHA1").uppercase().replace("-", ""),
            digits = params["digits"]?.toIntOrNull() ?: 6,
            period = params["period"]?.toIntOrNull() ?: 30,
        )
        return check(entry)?.let { TotpParsed(emptyList(), skipped = 1, error = it) } ?: TotpParsed(listOf(entry))
    }

    private fun parseMigration(text: String): TotpParsed {
        val data = query(text.substringAfter('?', "")).get("data")?.replace(' ', '+')
            ?: return TotpParsed(emptyList(), error = "That export can't be read.")
        val bytes = runCatching { Base64.getDecoder().decode(data) }.getOrNull() ?: return TotpParsed(emptyList(), error = "That export can't be read.")
        val entries = mutableListOf<TotpEntry>()
        var skipped = 0
        val ok = runCatching {
            Proto(bytes).fields { field, value ->
                if (field == 1 && value is ByteArray) {
                    val entry = migrationEntry(value)
                    if (entry != null && check(entry) == null) entries += entry else skipped++
                }
            }
        }.isSuccess
        if (!ok) return TotpParsed(emptyList(), error = "That export can't be read.")
        return TotpParsed(entries, skipped, if (entries.isEmpty()) "The export has no time-based codes." else null)
    }

    private fun migrationEntry(bytes: ByteArray): TotpEntry? {
        var secret = ByteArray(0)
        var name = ""
        var issuer = ""
        var algorithm = 1L
        var digits = 1L
        var type = 2L
        Proto(bytes).fields { field, value ->
            when (field) {
                1 -> secret = value as? ByteArray ?: secret
                2 -> name = (value as? ByteArray)?.decodeToString() ?: name
                3 -> issuer = (value as? ByteArray)?.decodeToString() ?: issuer
                4 -> algorithm = value as? Long ?: algorithm
                5 -> digits = value as? Long ?: digits
                6 -> type = value as? Long ?: type
            }
        }
        if (type == 1L) return null
        val algo = when (algorithm) { 0L, 1L -> "SHA1"; 2L -> "SHA256"; 3L -> "SHA512"; else -> return null }
        val count = when (digits) { 0L, 1L -> 6; 2L -> 8; else -> return null }
        val prefix = name.substringBefore(':', "")
        val account = if (prefix.isNotEmpty() && (issuer.isEmpty() || prefix == issuer)) name.substringAfter(':').trim() else name
        return TotpEntry(cleanText(issuer.ifEmpty { prefix }), cleanText(account), base32Encode(secret), algo, count, 30)
    }

    private fun query(raw: String?): Map<String, String> = raw.orEmpty().split('&').mapNotNull { pair ->
        val key = pair.substringBefore('=').lowercase()
        if (key.isEmpty() || !pair.contains('=')) null else key to decode(pair.substringAfter('='))
    }.toMap()

    private fun decode(text: String): String = runCatching { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)

    /** A protobuf reader for the few wire types the migration export uses. */
    private class Proto(private val bytes: ByteArray) {
        private var at = 0

        fun fields(each: (Int, Any) -> Unit) {
            while (at < bytes.size) {
                val tag = varint()
                val field = (tag shr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> each(field, varint())
                    2 -> {
                        val length = varint().toInt()
                        require(length >= 0 && at + length <= bytes.size)
                        each(field, bytes.copyOfRange(at, at + length))
                        at += length
                    }
                    1 -> at += 8
                    5 -> at += 4
                    else -> error("wire type")
                }
                require(at <= bytes.size)
            }
        }

        private fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(at < bytes.size && shift < 64)
                val byte = bytes[at++].toInt()
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }
    }
}

/** Merging records from another device: the larger `updated` wins (see PROTOCOL.md). */
object TotpMerge {
    /** The merged list, or null when nothing changed. */
    fun accounts(local: List<TotpAccount>, incoming: List<TotpAccount>): List<TotpAccount>? {
        val byId = LinkedHashMap<String, TotpAccount>()
        local.forEach { byId[it.id] = it }
        var changed = false
        for (record in incoming.take(Totp.MAX_RECORDS)) {
            if (!Totp.valid(record)) continue
            val mine = byId[record.id]
            if (mine == null) {
                if (byId.size >= Totp.MAX_RECORDS) continue
            } else if (!wins(record, mine)) continue
            byId[record.id] = record
            changed = true
        }
        return if (changed) byId.values.toList() else null
    }

    fun wins(theirs: TotpAccount, mine: TotpAccount): Boolean = when {
        theirs.updated != mine.updated -> theirs.updated > mine.updated
        theirs.deleted != mine.deleted -> theirs.deleted
        else -> compareUtf8(theirs.tieKey, mine.tieKey) > 0
    }

    /** The merged list, or null when nothing changed. A record a device wrote about itself is skipped. */
    fun devices(local: List<TotpDevice>, incoming: List<TotpDevice>): List<TotpDevice>? {
        val byId = LinkedHashMap<String, TotpDevice>()
        local.forEach { byId[it.id] = it }
        var changed = false
        for (record in incoming.take(Totp.MAX_RECORDS)) {
            if (record.id.isEmpty() || record.by.isEmpty() || record.by == record.id || record.id.length > 64 || record.name.length > Totp.MAX_TEXT) continue
            val mine = byId[record.id]
            if (mine != null && !(record.updated > mine.updated || (record.updated == mine.updated && record.removed && !mine.removed))) continue
            if (mine == null && byId.size >= Totp.MAX_RECORDS) continue
            byId[record.id] = record
            changed = true
        }
        return if (changed) byId.values.toList() else null
    }

    fun compareUtf8(a: String, b: String): Int {
        val x = a.encodeToByteArray()
        val y = b.encodeToByteArray()
        for (i in 0 until minOf(x.size, y.size)) {
            val d = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return x.size - y.size
    }
}

/** A paired device as the authenticator last heard from it. */
@Serializable
data class TotpPeer(val name: String, val platform: String = "", val on: Boolean = false, val seen: Long = 0)

/** What the vault holds. [acted] is the `updated` of the last removal of this device that was acted on. */
@Serializable
data class TotpState(
    val on: Boolean = false,
    val accounts: List<TotpAccount> = emptyList(),
    val devices: List<TotpDevice> = emptyList(),
    val peers: Map<String, TotpPeer> = emptyMap(),
    val acted: Long = 0,
    val removedBy: String? = null,
) {
    val live: List<TotpAccount> get() = accounts.filter { !it.deleted }.sortedWith(compareBy({ it.title.lowercase() }, { it.name.lowercase() }))
    override fun toString(): String = "TotpState(on=$on, accounts=${accounts.size}, devices=${devices.size})"
}

/** Keeps the state encrypted: Android Keystore, the macOS Keychain, Windows DPAPI, or the Secret Service. */
interface TotpVault {
    /** Null when nothing was saved yet. Throws when the store can't be read. */
    fun load(): String?
    fun save(json: String)
}

/** For tests and the desktop's test mode. */
class MemoryVault(var text: String? = null) : TotpVault {
    override fun load(): String? = text
    override fun save(json: String) { text = json }
}

/**
 * The sync rules for one device. Pure logic: what to send comes back as a list, so the caller sends it outside its
 * own lock. Calls are serialized by this object's lock.
 */
class TotpBook(private val selfId: String, private val vault: TotpVault, private val now: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    /** Peers connected now that list `totp-sync`, and what this connection already did. */
    private class Link(var on: Boolean = false, var sentAccounts: Boolean = false)
    private val links = HashMap<String, Link>()

    var state: TotpState = TotpState()
        private set

    /** Why the vault couldn't be read or written, shown in the app. Null when it works. */
    var vaultError: String? = null
        private set

    /** Called after every change, outside the lock. */
    var onChange: (() -> Unit)? = null

    init {
        state = try {
            vault.load()?.let { json.decodeFromString<TotpState>(it) } ?: TotpState()
        } catch (e: Exception) {
            vaultError = "The authenticator couldn't be read: ${e.message ?: e.javaClass.simpleName}"
            TotpState()
        }
    }

    val connected: Set<String> get() = synchronized(lock) { links.keys.toSet() }

    /** Whether another device removed this one (it can't turn sync on until it's allowed again). */
    val removed: Boolean get() = synchronized(lock) { state.devices.any { it.id == selfId && it.removed } }

    fun isRemoved(peerId: String): Boolean = synchronized(lock) { state.devices.any { it.id == peerId && it.removed } }

    /** A paired peer that lists `totp-sync` said hello or finished pairing. */
    fun peerReady(peerId: String, name: String, platform: String): List<Pair<String, TotpSync>> = change {
        links[peerId] = Link()
        val old = state.peers[peerId]
        state = state.copy(peers = state.peers + (peerId to TotpPeer(name, platform, old?.on ?: false, now())))
        listOf(peerId to outgoing(peerId))
    }

    fun peerGone(peerId: String) {
        synchronized(lock) { links.remove(peerId) }
    }

    /** The peer was unpaired: it leaves the list here, and nothing else changes. */
    fun forget(peerId: String) = change {
        links.remove(peerId)
        state = state.copy(peers = state.peers - peerId)
        emptyList()
    }

    fun received(peerId: String, sync: TotpSync): List<Pair<String, TotpSync>> = change {
        val link = links[peerId] ?: return@change emptyList()
        if (state.devices.any { it.id == peerId && it.removed }) return@change emptyList()
        val wasOn = link.on
        link.on = sync.on
        state.peers[peerId]?.let { if (it.on != sync.on) state = state.copy(peers = state.peers + (peerId to it.copy(on = sync.on, seen = now()))) }
        var changed = false
        TotpMerge.devices(state.devices, sync.devices)?.let {
            state = state.copy(devices = it)
            changed = true
        }
        val me = state.devices.firstOrNull { it.id == selfId }
        if (me != null && me.updated > state.acted) {
            state = if (me.removed) {
                CoreLog.w("Totp", "REMOVED_FROM_SYNC")
                state.copy(on = false, accounts = emptyList(), acted = me.updated, removedBy = me.by)
            } else {
                state.copy(acted = me.updated, removedBy = null)
            }
            changed = true
        }
        val incoming = sync.accounts
        if (state.on && sync.on && incoming != null && !removedLocked()) {
            TotpMerge.accounts(state.accounts, incoming)?.let {
                state = state.copy(accounts = it)
                changed = true
            }
        }
        when {
            changed -> broadcastLocked()
            // Answer a peer that just turned on, or that hasn't had the accounts on this connection.
            sync.on && (!wasOn || !link.sentAccounts) && sendsAccounts(peerId) -> listOf(peerId to outgoing(peerId))
            else -> emptyList()
        }
    }

    /** False when this device was removed from sync by another one. */
    fun setOn(on: Boolean): Pair<Boolean, List<Pair<String, TotpSync>>> {
        var ok = true
        val out = change {
            if (on && removedLocked()) {
                ok = false
                return@change emptyList()
            }
            if (state.on == on) return@change emptyList()
            state = state.copy(on = on)
            broadcastLocked()
        }
        return ok to out
    }

    /** Adds what isn't there yet (same secret, issuer, and name). Returns how many were added and what to send. */
    fun add(entries: List<TotpEntry>): Pair<Int, List<Pair<String, TotpSync>>> {
        var added = 0
        val out = change {
            var accounts = state.accounts
            for (entry in entries) {
                if (Totp.check(entry) != null) continue
                val secret = Totp.normalizeSecret(entry.secret) ?: continue
                val issuer = Totp.cleanText(entry.issuer)
                val name = Totp.cleanText(entry.name)
                if (accounts.any { !it.deleted && it.secret == secret && it.issuer == issuer && it.name == name }) continue
                if (accounts.size >= Totp.MAX_RECORDS) break
                accounts = accounts + TotpAccount(UUID.randomUUID().toString(), issuer, name, secret, entry.algorithm, entry.digits, entry.period, now())
                added++
            }
            if (added == 0) return@change emptyList()
            state = state.copy(accounts = accounts)
            broadcastLocked()
        }
        return added to out
    }

    fun rename(id: String, issuer: String, name: String): List<Pair<String, TotpSync>> = change {
        val i = Totp.cleanText(issuer)
        val n = Totp.cleanText(name)
        val account = state.accounts.firstOrNull { it.id == id && !it.deleted } ?: return@change emptyList()
        if ((i.isEmpty() && n.isEmpty()) || (account.issuer == i && account.name == n)) return@change emptyList()
        state = state.copy(accounts = state.accounts.map { if (it.id == id) it.copy(issuer = i, name = n, updated = maxOf(now(), it.updated + 1)) else it })
        broadcastLocked()
    }

    fun delete(id: String): List<Pair<String, TotpSync>> = change {
        val account = state.accounts.firstOrNull { it.id == id && !it.deleted } ?: return@change emptyList()
        val tombstone = TotpAccount(id, updated = maxOf(now(), account.updated + 1), deleted = true)
        state = state.copy(accounts = state.accounts.map { if (it.id == id) tombstone else it })
        broadcastLocked()
    }

    /** "Remove from authenticator sync" ([removed] true) or "Allow again" for another device. */
    fun setRemoved(deviceId: String, name: String, removed: Boolean): List<Pair<String, TotpSync>> = change {
        if (deviceId == selfId || deviceId.isEmpty()) return@change emptyList()
        val old = state.devices.firstOrNull { it.id == deviceId }
        if ((old?.removed ?: false) == removed) return@change emptyList()
        val record = TotpDevice(deviceId, Totp.cleanText(name), removed, maxOf(now(), (old?.updated ?: 0) + 1), selfId)
        state = state.copy(devices = state.devices.filter { it.id != deviceId } + record)
        broadcastLocked()
    }

    /** What goes to [peerId] now: always the device records, and the accounts when the rules allow. */
    fun outgoing(peerId: String): TotpSync = synchronized(lock) {
        val accounts = if (sendsAccounts(peerId)) {
            links[peerId]?.sentAccounts = true
            state.accounts
        } else null
        TotpSync(state.on, state.devices, accounts)
    }

    private fun sendsAccounts(peerId: String): Boolean =
        state.on && !removedLocked() && links[peerId]?.on == true && state.devices.none { it.id == peerId && it.removed }

    private fun removedLocked(): Boolean = state.devices.any { it.id == selfId && it.removed }

    private fun broadcastLocked(): List<Pair<String, TotpSync>> = links.keys.map { it to outgoing(it) }

    /** Runs [block] under the lock, saves when the state changed, and tells [onChange]. */
    private fun change(block: () -> List<Pair<String, TotpSync>>): List<Pair<String, TotpSync>> {
        val out: List<Pair<String, TotpSync>>
        val changed: Boolean
        synchronized(lock) {
            val before = state
            out = block()
            changed = state != before
            if (changed) {
                vaultError = try {
                    vault.save(json.encodeToString(TotpState.serializer(), state))
                    null
                } catch (e: Exception) {
                    "The authenticator couldn't be saved: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
        if (changed) onChange?.invoke()
        return out
    }
}

/** The password-protected backup file (`.dysklink-2fa`), the same on every platform. */
object TotpBackup {
    const val FORMAT = "dysklink-authenticator"
    const val ITERATIONS = 310_000
    const val EXTENSION = "dysklink-2fa"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class File(
        val format: String,
        val version: Int,
        val kdf: String,
        val iterations: Int,
        val salt: String,
        val nonce: String,
        val data: String,
    )

    @Serializable
    private data class Content(val accounts: List<TotpEntry>)

    fun export(entries: List<TotpEntry>, password: String, random: SecureRandom = SecureRandom()): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, ITERATIONS), GCMParameterSpec(128, nonce))
        val sealed = cipher.doFinal(json.encodeToString(Content.serializer(), Content(entries)).encodeToByteArray())
        val b64 = Base64.getEncoder()
        return json.encodeToString(File.serializer(), File(FORMAT, 1, "PBKDF2-SHA256", ITERATIONS, b64.encodeToString(salt), b64.encodeToString(nonce), b64.encodeToString(sealed)))
    }

    /** The accounts in a backup. Throws [IllegalArgumentException] with a message for the user. */
    fun import(text: String, password: String): List<TotpEntry> {
        val file = runCatching { json.decodeFromString(File.serializer(), text) }.getOrNull()
        require(file != null && file.format == FORMAT) { "That isn't a DyskLink authenticator backup." }
        require(file.version == 1 && file.kdf == "PBKDF2-SHA256" && file.iterations in 1..10_000_000) { "This backup is from a newer version of DyskLink." }
        val b64 = Base64.getDecoder()
        val plain = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(password, b64.decode(file.salt), file.iterations), GCMParameterSpec(128, b64.decode(file.nonce)))
            cipher.doFinal(b64.decode(file.data))
        }.getOrNull() ?: throw IllegalArgumentException("Wrong password, or the file is damaged.")
        val content = runCatching { json.decodeFromString(Content.serializer(), plain.decodeToString()) }.getOrNull()
            ?: throw IllegalArgumentException("That backup can't be read.")
        return content.accounts.filter { Totp.check(it) == null }
    }

    private fun key(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }
}
