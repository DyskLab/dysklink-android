package id.phonelink.android.service

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import id.phonelink.android.core.TotpVault
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The authenticator's accounts, in a file encrypted with an AES-256-GCM key that lives in Android Keystore and
 * never leaves it. The file is the 12-byte nonce followed by the sealed text.
 */
class KeystoreTotpVault(private val file: File) : TotpVault {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun load(): String? {
        if (!file.exists()) return null
        val data = file.readBytes()
        require(data.size > NONCE + 16) { "The authenticator file is damaged." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, NONCE))
        cipher.updateAAD(AAD)
        return String(cipher.doFinal(data, NONCE, data.size - NONCE), Charsets.UTF_8)
    }

    override fun save(json: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD)
        val sealed = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeBytes(cipher.iv + sealed)
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "The authenticator couldn't be saved." }
        }
    }

    private companion object {
        const val ALIAS = "dysklink-authenticator"
        const val NONCE = 12
        val AAD = "dysklink-authenticator".toByteArray()
    }
}
