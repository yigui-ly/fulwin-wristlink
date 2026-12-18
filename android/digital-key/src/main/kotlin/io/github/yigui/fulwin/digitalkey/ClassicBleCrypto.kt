package io.github.yigui.fulwin.digitalkey

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** AES-CMAC as specified in RFC 4493 and NIST SP 800-38B. */
internal object ClassicBleCrypto {
    fun cmac(key: ByteArray, message: ByteArray): ByteArray {
        require(key.size in setOf(16, 24, 32))
        val aes = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
        fun double(block: ByteArray): ByteArray {
            val result = ByteArray(16)
            var carry = 0
            for (index in 15 downTo 0) {
                val value = block[index].toInt() and 255
                result[index] = ((value shl 1) or carry).toByte()
                carry = value ushr 7
            }
            if (carry != 0) result[15] = (result[15].toInt() xor 0x87).toByte()
            return result
        }
        val first = double(aes.doFinal(ByteArray(16)))
        val full = message.isNotEmpty() && message.size % 16 == 0
        val lastKey = if (full) first else double(first)
        val chain = ByteArray(16)
        try {
            var offset = 0
            while (message.size - offset > 16) {
                for (i in chain.indices) chain[i] = (message[offset + i].toInt() xor chain[i].toInt()).toByte()
                aes.doFinal(chain, 0, 16, chain)
                offset += 16
            }
            for (i in chain.indices) {
                val value = when {
                    i < message.size - offset -> message[offset + i].toInt()
                    i == message.size - offset -> 0x80
                    else -> 0
                }
                chain[i] = (chain[i].toInt() xor value xor lastKey[i].toInt()).toByte()
            }
            return aes.doFinal(chain)
        } finally {
            first.fill(0)
            lastKey.fill(0)
            chain.fill(0)
        }
    }
}
