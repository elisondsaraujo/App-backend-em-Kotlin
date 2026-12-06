package com.vendaflow

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Criptografia simétrica (AES-256-GCM) para segredos que precisam ser
 * guardados de forma reversível — hoje, só o refresh token da Microsoft
 * (a conexão do OneDrive). Senhas e tokens de sessão continuam sendo
 * guardados só como hash (ver Auth.kt); o refresh token não pode ser
 * hash porque precisa ser enviado de volta à Microsoft a cada renovação.
 *
 * Formato guardado no banco: `v1$<iv_base64>$<cifra_base64>`, com IV
 * aleatório de 12 bytes por registro e tag GCM de 128 bits. A chave
 * (32 bytes em base64) vem da variável MICROSOFT_TOKEN_KEY.
 *
 * Ressalva honesta: a chave vive no mesmo ambiente (Railway) que o
 * banco — a criptografia protege contra vazamento do arquivo do banco,
 * não contra vazamento do ambiente inteiro. Se a chave for perdida, as
 * conexões param de funcionar (a descriptografia falha) e o usuário
 * reconecta o OneDrive.
 */
object Criptografia {
    private const val PREFIXO = "v1"
    private const val TAMANHO_IV = 12
    private const val TAMANHO_TAG_BITS = 128
    private const val TAMANHO_CHAVE_BYTES = 32

    /** A chave decodifica de base64 e tem 32 bytes (AES-256)? */
    fun chaveValida(chaveBase64: String?): Boolean {
        if (chaveBase64.isNullOrBlank()) return false
        return try {
            Base64.getDecoder().decode(chaveBase64).size == TAMANHO_CHAVE_BYTES
        } catch (e: Exception) {
            false
        }
    }

    private fun chaveBytes(chaveBase64: String): ByteArray {
        val bytes = try {
            Base64.getDecoder().decode(chaveBase64)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "MICROSOFT_TOKEN_KEY inválida: precisa ser base64 de 32 bytes (gerar com: openssl rand -base64 32)."
            )
        }
        if (bytes.size != TAMANHO_CHAVE_BYTES) {
            throw IllegalArgumentException(
                "MICROSOFT_TOKEN_KEY inválida: precisa ser base64 de 32 bytes (gerar com: openssl rand -base64 32)."
            )
        }
        return bytes
    }

    /** Criptografa o texto e devolve `v1$<iv>$<cifra>` (base64). */
    fun criptografar(texto: String, chaveBase64: String): String {
        val iv = ByteArray(TAMANHO_IV).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(chaveBytes(chaveBase64), "AES"),
            GCMParameterSpec(TAMANHO_TAG_BITS, iv)
        )
        val cifra = cipher.doFinal(texto.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "$PREFIXO\$${enc.encodeToString(iv)}\$${enc.encodeToString(cifra)}"
    }

    /**
     * Descriptografa um valor no formato de [criptografar]. Lança
     * [IllegalArgumentException] quando o formato é inválido ou a chave
     * não é a mesma que criptografou (tag GCM não confere) — quem chama
     * trata como conexão inválida e pede reconexão, nunca 500 genérico.
     */
    fun descriptografar(criptografado: String, chaveBase64: String): String {
        val partes = criptografado.split("$")
        if (partes.size != 3 || partes[0] != PREFIXO) {
            throw IllegalArgumentException("Valor criptografado em formato inválido.")
        }
        val dec = Base64.getDecoder()
        val iv = try {
            dec.decode(partes[1])
        } catch (e: Exception) {
            throw IllegalArgumentException("Valor criptografado em formato inválido.")
        }
        val cifra = try {
            dec.decode(partes[2])
        } catch (e: Exception) {
            throw IllegalArgumentException("Valor criptografado em formato inválido.")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(chaveBytes(chaveBase64), "AES"),
            GCMParameterSpec(TAMANHO_TAG_BITS, iv)
        )
        return try {
            String(cipher.doFinal(cifra), Charsets.UTF_8)
        } catch (e: Exception) {
            // Tag GCM não confere: chave errada ou dado adulterado.
            throw IllegalArgumentException("Não foi possível descriptografar (chave incorreta ou dado inválido).")
        }
    }
}
