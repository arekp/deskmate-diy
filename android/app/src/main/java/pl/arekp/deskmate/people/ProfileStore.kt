package pl.arekp.deskmate.people

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Profile(val name: String, val vector: FloatArray)

internal class ProfileStore(directory: File) {
    private val file = File(directory, "people.v1")
    private val alias = "deskmate.people.v1"
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val exists get() = file.exists()

    fun delete() {
        check(!exists || file.delete())
        store.deleteEntry(alias)
    }

    fun save(profile: Profile, model: FaceModel) {
        check(!exists)
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(model.version)
            out.writeUTF(profile.name)
            profile.vector.forEach { out.writeFloat(it) }
        }
        check(cipher.iv.size == 12)
        file.writeBytes(cipher.iv + cipher.doFinal(bytes.toByteArray()))
    }

    fun load(model: FaceModel): Profile {
        val bytes = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias, null) as SecretKey, GCMParameterSpec(128, bytes, 0, 12))
        return DataInputStream(cipher.doFinal(bytes, 12, bytes.size - 12).inputStream()).use { input ->
            val version = ByteArray(model.version.size)
            input.readFully(version)
            require(version.contentEquals(model.version))
            val name = input.readUTF()
            val vector = unitVector(FloatArray(model.dimensions) { input.readFloat() })
            require(input.read() == -1)
            Profile(name, vector)
        }
    }
}
