package com.xmobile.agent.executor

import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPrivateCrtKeySpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher

/**
 * ADB RSA 认证（参考 adblib / AOSP adb_auth）。
 */
class AdbCrypto private constructor(val keyPair: KeyPair) {

    fun signToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyPair.private)
        cipher.update(SIGNATURE_PADDING)
        return cipher.doFinal(token)
    }

    fun adbPublicKeyPayload(): ByteArray {
        val converted = convertRsaPublicKeyToAdbFormat(keyPair.public as RSAPublicKey)
        return (Base64.encodeToString(converted, Base64.NO_WRAP) + " unknown@unknown\u0000")
            .toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val KEY_LENGTH_BITS = 2048
        private const val KEY_LENGTH_WORDS = KEY_LENGTH_BITS / 32

        private val SIGNATURE_PADDING = byteArrayOf(
            0x00, 0x01, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            0x00, 0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14
        )

        fun generate(): AdbCrypto {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(KEY_LENGTH_BITS)
            return AdbCrypto(gen.generateKeyPair())
        }

        fun loadPrivateKey(file: File): AdbCrypto? {
            if (!file.exists() || !file.canRead()) return null
            return try {
                val bytes = if (file.readText().contains("BEGIN")) {
                    parsePemPrivateKey(file.readText())
                } else {
                    file.readBytes()
                }
                val privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(bytes))
                val publicKey = derivePublicKey(privateKey)
                AdbCrypto(KeyPair(publicKey, privateKey))
            } catch (e: Exception) {
                android.util.Log.w("AdbCrypto", "loadPrivateKey failed: ${file.absolutePath}: ${e.message}")
                null
            }
        }

        private fun derivePublicKey(privateKey: PrivateKey): RSAPublicKey {
            val keyFactory = KeyFactory.getInstance("RSA")
            val crt = privateKey as? RSAPrivateCrtKey
            if (crt != null) {
                return keyFactory.generatePublic(RSAPublicKeySpec(crt.modulus, crt.publicExponent)) as RSAPublicKey
            }
            return try {
                val spec = keyFactory.getKeySpec(privateKey, RSAPrivateCrtKeySpec::class.java)
                keyFactory.generatePublic(RSAPublicKeySpec(spec.modulus, spec.publicExponent)) as RSAPublicKey
            } catch (_: Exception) {
                val spec = keyFactory.getKeySpec(privateKey, java.security.spec.RSAPrivateKeySpec::class.java)
                keyFactory.generatePublic(
                    RSAPublicKeySpec(spec.modulus, BigInteger.valueOf(65537))
                ) as RSAPublicKey
            }
        }

        fun saveKeyPair(crypto: AdbCrypto, privateFile: File, publicFile: File) {
            privateFile.parentFile?.mkdirs()
            privateFile.writeBytes(crypto.keyPair.private.encoded)
            publicFile.writeBytes(crypto.keyPair.public.encoded)
        }

        private fun parsePemPrivateKey(pem: String): ByteArray {
            val base64 = pem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("-----BEGIN RSA PRIVATE KEY-----", "")
                .replace("-----END RSA PRIVATE KEY-----", "")
                .replace("\\s".toRegex(), "")
            return Base64.decode(base64, Base64.DEFAULT)
        }

        private fun convertRsaPublicKeyToAdbFormat(pubkey: RSAPublicKey): ByteArray {
            val r32 = BigInteger.ZERO.setBit(32)
            var n = pubkey.modulus
            val r = BigInteger.ZERO.setBit(KEY_LENGTH_WORDS * 32)
            var rr = r.modPow(BigInteger.valueOf(2), n)
            val n0inv = n.remainder(r32).modInverse(r32)

            val myN = IntArray(KEY_LENGTH_WORDS)
            val myRr = IntArray(KEY_LENGTH_WORDS)
            for (i in 0 until KEY_LENGTH_WORDS) {
                val rrRes = rr.divideAndRemainder(r32)
                rr = rrRes[0]
                myRr[i] = rrRes[1].toInt()
                val nRes = n.divideAndRemainder(r32)
                n = nRes[0]
                myN[i] = nRes[1].toInt()
            }

            return ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(KEY_LENGTH_WORDS)
                putInt(n0inv.negate().toInt())
                myN.forEach { putInt(it) }
                myRr.forEach { putInt(it) }
                putInt(pubkey.publicExponent.toInt())
            }.array()
        }
    }
}
