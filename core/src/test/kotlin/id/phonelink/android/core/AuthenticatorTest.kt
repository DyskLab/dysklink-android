package id.phonelink.android.core

import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthenticatorTest {
    private val sha1 = Totp.base32Encode("12345678901234567890".encodeToByteArray())
    private val sha256 = Totp.base32Encode("12345678901234567890123456789012".encodeToByteArray())
    private val sha512 = Totp.base32Encode("1234567890123456789012345678901234567890123456789012345678901234".encodeToByteArray())

    @Test
    fun codesMatchRfc6238() {
        val cases = listOf(59L to listOf("94287082", "46119246", "90693936"), 1111111109L to listOf("07081804", "68084774", "25091201"),
            20000000000L to listOf("65353130", "77737706", "47863826"))
        for ((seconds, codes) in cases) {
            assertEquals(codes[0], Totp.code(sha1, "SHA1", 8, 30, seconds * 1000))
            assertEquals(codes[1], Totp.code(sha256, "SHA256", 8, 30, seconds * 1000))
            assertEquals(codes[2], Totp.code(sha512, "SHA512", 8, 30, seconds * 1000))
        }
        assertEquals("287082", Totp.code(sha1, "SHA1", 6, 30, 59_000))
        assertEquals(1, Totp.secondsLeft(30, 59_000))
        assertEquals(30, Totp.secondsLeft(30, 60_000))
        assertEquals("", Totp.code("not base32!", "SHA1", 6, 30, 0))
    }

    @Test
    fun base32RoundTripsAndSecretsAreCleaned() {
        val bytes = ByteArray(37) { (it * 7).toByte() }
        assertTrue(bytes.contentEquals(Totp.base32Decode(Totp.base32Encode(bytes))))
        assertEquals("JBSWY3DPEHPK3PXP", Totp.normalizeSecret("jbsw y3dp-ehpk 3pxp=="))
        assertNull(Totp.normalizeSecret("JBSW"))
        assertNull(Totp.normalizeSecret("JBSWY3DPEHPK3PX1"))
    }

    @Test
    fun readsLinks() {
        val parsed = Totp.parse("otpauth://totp/ACME%20Co:john@example.com?secret=JBSWY3DPEHPK3PXP&issuer=ACME%20Co&algorithm=SHA256&digits=8&period=60")
        assertEquals(listOf(TotpEntry("ACME Co", "john@example.com", "JBSWY3DPEHPK3PXP", "SHA256", 8, 60)), parsed.entries)
        val plain = Totp.parse("otpauth://totp/GitHub:me?secret=jbswy3dpehpk3pxp")
        assertEquals(TotpEntry("GitHub", "me", "JBSWY3DPEHPK3PXP"), plain.entries.single())
        assertNotNull(Totp.parse("otpauth://hotp/x?secret=JBSWY3DPEHPK3PXP&counter=1").error)
        assertNotNull(Totp.parse("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&digits=7").error)
        assertNotNull(Totp.parse("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP&algorithm=MD5").error)
        assertNotNull(Totp.parse("otpauth://totp/x").error)
        assertEquals(TotpEntry("Bank", "", "JBSWY3DPEHPK3PXP"), Totp.parse("JBSW Y3DP EHPK 3PXP", "Bank").entries.single())
        assertNotNull(Totp.parse("JBSWY3DPEHPK3PXP").error, "a secret needs a name")
        assertNotNull(Totp.parse("hello").error)
    }

    @Test
    fun readsGoogleAuthenticatorExports() {
        fun varint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (v >= 0x80) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
            out.write(v.toInt())
        }
        fun bytes(out: ByteArrayOutputStream, field: Int, data: ByteArray) {
            varint(out, (field shl 3 or 2).toLong()); varint(out, data.size.toLong()); out.write(data)
        }
        fun number(out: ByteArrayOutputStream, field: Int, value: Long) { varint(out, (field shl 3).toLong()); varint(out, value) }
        fun otp(secret: String, name: String, issuer: String, algorithm: Long, digits: Long, type: Long) = ByteArrayOutputStream().also {
            bytes(it, 1, secret.encodeToByteArray()); bytes(it, 2, name.encodeToByteArray()); bytes(it, 3, issuer.encodeToByteArray())
            number(it, 4, algorithm); number(it, 5, digits); number(it, 6, type)
        }.toByteArray()
        val payload = ByteArrayOutputStream().also {
            bytes(it, 1, otp("12345678901234567890", "Google:me@gmail.com", "Google", 1, 1, 2))
            bytes(it, 1, otp("abcdefghij", "counter", "Old", 1, 1, 1))
            bytes(it, 1, otp("0123456789", "Work:x", "", 2, 2, 2))
            number(it, 2, 1)
        }.toByteArray()
        val link = "otpauth-migration://offline?data=" + java.net.URLEncoder.encode(Base64.getEncoder().encodeToString(payload), "UTF-8")
        val parsed = Totp.parse(link)
        assertEquals(1, parsed.skipped)
        assertEquals(listOf(TotpEntry("Google", "me@gmail.com", sha1), TotpEntry("Work", "x", Totp.base32Encode("0123456789".encodeToByteArray()), "SHA256", 8)), parsed.entries)
        assertNotNull(Totp.parse("otpauth-migration://offline?data=%%%").error)
        assertNotNull(Totp.parse("otpauth-migration://offline?data=" + Base64.getEncoder().encodeToString(byteArrayOf(0x0a, 0x7f))).error)
    }

    @Test
    fun mergeKeepsTheNewestAndTombstones() {
        val a = TotpAccount("1", "A", "", sha1, updated = 10)
        val newer = a.copy(issuer = "B", updated = 20)
        assertEquals(listOf(newer), TotpMerge.accounts(listOf(a), listOf(newer)))
        assertNull(TotpMerge.accounts(listOf(newer), listOf(a)))
        val tomb = TotpAccount("1", updated = 20, deleted = true)
        assertEquals(listOf(tomb), TotpMerge.accounts(listOf(newer), listOf(tomb)), "a tie goes to the tombstone")
        assertNull(TotpMerge.accounts(listOf(tomb), listOf(newer)))
        val tie = a.copy(issuer = "Z")
        assertEquals(listOf(tie), TotpMerge.accounts(listOf(a), listOf(tie)))
        assertNull(TotpMerge.accounts(listOf(tie), listOf(a)))
        assertNull(TotpMerge.accounts(emptyList(), listOf(a.copy(secret = "bad"), TotpAccount("2", "x", secret = sha1, digits = 7), TotpAccount("3", "x", secret = "", deleted = false))))
        assertNull(TotpMerge.accounts(emptyList(), listOf(TotpAccount("4", "leak", secret = sha1, deleted = true))))
        assertTrue(TotpMerge.compareUtf8("�", "😀") < 0, "UTF-8 order, not UTF-16")
    }

    @Test
    fun deviceRecordsCantBeWrittenAboutYourself() {
        val removal = TotpDevice("b", "Phone", removed = true, updated = 5, by = "a")
        assertEquals(listOf(removal), TotpMerge.devices(emptyList(), listOf(removal)))
        assertNull(TotpMerge.devices(listOf(removal), listOf(TotpDevice("b", "Phone", false, 9, by = "b"))))
        assertNull(TotpMerge.devices(listOf(removal), listOf(removal.copy(removed = false))), "a tie keeps the removal")
        val allow = TotpDevice("b", "Phone", false, 9, by = "c")
        assertEquals(listOf(allow), TotpMerge.devices(listOf(removal), listOf(allow)))
    }

    @Test
    fun backupsRoundTripWithThePassword() {
        val entries = listOf(TotpEntry("GitHub", "me", sha1), TotpEntry("Bank", "", sha256, "SHA256", 8, 60))
        val file = TotpBackup.export(entries, "correct horse")
        assertFalse(file.contains(sha1))
        assertEquals(entries, TotpBackup.import(file, "correct horse"))
        assertFailsWith<IllegalArgumentException> { TotpBackup.import(file, "wrong") }
        assertFailsWith<IllegalArgumentException> { TotpBackup.import("{}", "x") }
    }

    /** Devices that pass every message on, like connections would. */
    private class Net(private val clock: () -> Long) {
        val books = LinkedHashMap<String, TotpBook>()
        val vaults = HashMap<String, MemoryVault>()
        private val queue = ArrayDeque<Triple<String, String, TotpSync>>()

        fun add(id: String): TotpBook {
            val vault = MemoryVault()
            vaults[id] = vault
            return TotpBook(id, vault, clock).also { books[id] = it }
        }

        fun send(from: String, out: List<Pair<String, TotpSync>>) = out.forEach { (to, sync) -> queue.addLast(Triple(from, to, sync)) }

        fun link(a: String, b: String) {
            send(a, books.getValue(a).peerReady(b, b, "test"))
            send(b, books.getValue(b).peerReady(a, a, "test"))
            run()
        }

        fun run() {
            var steps = 0
            while (queue.isNotEmpty()) {
                val (from, to, sync) = queue.removeFirst()
                if (books.getValue(to).connected.contains(from)) send(to, books.getValue(to).received(from, sync))
                check(++steps < 1000) { "messages never stop" }
            }
        }
    }

    @Test
    fun accountsReachEveryDeviceThatHasSyncOn() {
        var time = 1000L
        val net = Net { time++ }
        val phone = net.add("phone")
        val mac = net.add("mac")
        val pc = net.add("pc")
        net.send("phone", phone.add(listOf(TotpEntry("GitHub", "me", sha1))).second)
        net.send("mac", mac.add(listOf(TotpEntry("Bank", "", sha256))).second)
        net.link("phone", "mac")
        net.link("mac", "pc")
        assertEquals(1, phone.state.live.size, "nothing moves while sync is off")
        net.send("phone", phone.setOn(true).second)
        net.run()
        assertEquals(1, phone.state.live.size, "the Mac is still off")
        net.send("mac", mac.setOn(true).second)
        net.run()
        assertEquals(listOf("Bank", "GitHub"), phone.state.live.map { it.title })
        assertEquals(phone.state.accounts.toSet(), mac.state.accounts.toSet())
        assertEquals(0, pc.state.accounts.size)
        net.send("pc", pc.setOn(true).second)
        net.run()
        assertEquals(phone.state.accounts.toSet(), pc.state.accounts.toSet(), "the PC gets the phone's account through the Mac")
        val github = pc.state.live.first { it.title == "GitHub" }
        net.send("pc", pc.rename(github.id, "GitHub", "work"))
        net.run()
        assertEquals("work", phone.state.live.first { it.title == "GitHub" }.name)
        net.send("phone", phone.delete(github.id))
        net.run()
        assertEquals(listOf("Bank"), pc.state.live.map { it.title })
        assertTrue(pc.state.accounts.any { it.id == github.id && it.deleted })
        assertFalse(net.vaults.getValue("pc").text!!.contains("work"))
        // A device that was away doesn't bring a deleted account back.
        pc.peerGone("mac"); mac.peerGone("pc")
        net.send("mac", mac.add(listOf(TotpEntry("Mail", "", sha512))).second)
        net.run()
        net.link("pc", "mac")
        assertEquals(listOf("Bank", "Mail"), pc.state.live.map { it.title })
        assertEquals(listOf("Bank", "Mail"), phone.state.live.map { it.title })
    }

    @Test
    fun aRemovedDeviceWipesItsCodesAndCantComeBackByItself() {
        var time = 1000L
        val net = Net { time++ }
        val phone = net.add("phone")
        val mac = net.add("mac")
        val pc = net.add("pc")
        listOf("phone", "mac", "pc").forEach { net.send(it, net.books.getValue(it).setOn(true).second) }
        net.link("phone", "mac")
        net.link("phone", "pc")
        net.send("phone", phone.add(listOf(TotpEntry("GitHub", "me", sha1))).second)
        net.run()
        assertEquals(1, mac.state.live.size)
        // The Mac is lost: the PC removes it while it's away.
        mac.peerGone("phone"); phone.peerGone("mac")
        net.send("pc", pc.setRemoved("mac", "Mac", true))
        net.run()
        assertTrue(phone.isRemoved("mac"))
        net.send("phone", phone.add(listOf(TotpEntry("Bank", "", sha256))).second)
        net.run()
        net.link("phone", "mac")
        assertTrue(mac.removed)
        assertFalse(mac.state.on)
        assertEquals(emptyList(), mac.state.accounts)
        assertEquals("pc", mac.state.removedBy)
        assertFalse(mac.setOn(true).first, "it can't turn itself back on")
        // Its own messages are ignored, and a new local account stays local.
        net.send("mac", mac.add(listOf(TotpEntry("Local", "", sha512))).second)
        net.run()
        assertEquals(listOf("Bank", "GitHub"), phone.state.live.map { it.title })
        assertEquals(listOf("Local"), mac.state.live.map { it.title }, "the removal is acted on once")
        // The phone allows it again; then it can turn on and gets everything.
        net.send("phone", phone.setRemoved("mac", "Mac", false))
        net.run()
        assertFalse(mac.removed)
        assertNull(mac.state.removedBy)
        net.send("mac", mac.setOn(true).let { assertTrue(it.first); it.second })
        net.run()
        assertEquals(listOf("Bank", "GitHub", "Local"), mac.state.live.map { it.title })
        assertEquals(listOf("Bank", "GitHub", "Local"), pc.state.live.map { it.title })
    }

    @Test
    fun aDamagedVaultIsReportedAndNotOverwrittenSilently() {
        val book = TotpBook("me", object : TotpVault {
            override fun load(): String = throw IllegalStateException("locked")
            override fun save(json: String) = Unit
        })
        assertNotNull(book.vaultError)
        assertEquals(0, book.state.accounts.size)
    }
}
