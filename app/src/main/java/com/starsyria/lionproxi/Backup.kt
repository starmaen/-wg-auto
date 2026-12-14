package com.starsyria.lionproxi

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Password-protected backup of proxy profiles: PBKDF2-HMAC-SHA256 (120k) + AES-256-GCM. */
object Backup {
    private const val MAGIC = "LIONPX1:"

    private fun key(pass: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pass, salt, 120_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    fun encrypt(plain: String, pass: CharArray): String {
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(pass, salt), GCMParameterSpec(128, iv))
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return MAGIC + Base64.encodeToString(salt + iv + ct, Base64.NO_WRAP)
    }

    fun decrypt(text: String, pass: CharArray): String {
        val t = text.trim()
        if (!t.startsWith(MAGIC)) throw IllegalArgumentException("ملف غير صالح")
        try {
            val all = Base64.decode(t.removePrefix(MAGIC), Base64.NO_WRAP)
            val salt = all.copyOfRange(0, 16)
            val iv = all.copyOfRange(16, 28)
            val ct = all.copyOfRange(28, all.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(pass, salt), GCMParameterSpec(128, iv))
            return String(c.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalArgumentException("كلمة المرور خاطئة أو الملف تالف")
        }
    }

    fun toJson(list: List<ProxyProfile>): String {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        return JSONObject().put("v", 1).put("profiles", arr).toString()
    }

    fun fromJson(s: String): List<ProxyProfile> {
        val arr = JSONObject(s).getJSONArray("profiles")
        return (0 until arr.length()).map { ProxyProfile.fromJson(arr.getJSONObject(it)) }
    }
}
