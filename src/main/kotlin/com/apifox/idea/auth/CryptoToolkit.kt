package com.apifox.idea.auth

import org.bouncycastle.crypto.digests.SM3Digest
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 离线加签常用加密工具箱（供模板签名与 Groovy 沙箱脚本调用）。
 * 注意：国密 SM3 直接通过 BouncyCastle Lightweight API 计算，不调用 Security.addProvider，
 * 从而彻底规避 IntelliJ PluginClassLoader 下的 JCE 签名认证异常。
 */
class CryptoToolkit {

    fun md5(input: String): String = digestHex("MD5", input)

    fun md5Upper(input: String): String = md5(input).uppercase()

    fun sha256(input: String): String = digestHex("SHA-256", input)

    fun hmacSha256(data: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return toHex(mac.doFinal(data.toByteArray(StandardCharsets.UTF_8)))
    }

    fun hmacSha256Base64(data: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(data.toByteArray(StandardCharsets.UTF_8)))
    }

    fun sm3(input: String): String {
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        val digest = SM3Digest()
        digest.update(bytes, 0, bytes.size)
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return toHex(out)
    }

    fun base64Encode(input: String): String {
        return Base64.getEncoder().encodeToString(input.toByteArray(StandardCharsets.UTF_8))
    }

    fun aesEcbEncryptBase64(plainText: String, key16Or32: String): String {
        val keyBytes = key16Or32.toByteArray(StandardCharsets.UTF_8)
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8)))
    }

    fun rsaSignSha256(data: String, pkcs8PrivateKeyBase64: String): String {
        val cleanKey = pkcs8PrivateKeyBase64
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace(Regex("\\s+"), "")
        val keyBytes = Base64.getDecoder().decode(cleanKey)
        val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(data.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    private fun digestHex(algo: String, input: String): String {
        val md = MessageDigest.getInstance(algo)
        return toHex(md.digest(input.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
