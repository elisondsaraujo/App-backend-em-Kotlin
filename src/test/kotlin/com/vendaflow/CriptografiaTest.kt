package com.vendaflow

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Testes da criptografia AES-256-GCM do refresh token da Microsoft
 * (ver Criptografia). Sem banco e sem rede: só a cifra.
 */
class CriptografiaTest {

    // openssl rand -base64 32
    private val chave = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh4="
    private val outraChave = "MTIzNDU2Nzg5MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTI="

    @Test
    fun `criptografar e descriptografar volta o texto original`() {
        val cifrado = Criptografia.criptografar("refresh-token-secreto", chave)
        assertEquals("refresh-token-secreto", Criptografia.descriptografar(cifrado, chave))
    }

    @Test
    fun `duas criptografias do mesmo texto sao diferentes (IV aleatorio)`() {
        val a = Criptografia.criptografar("mesmo-texto", chave)
        val b = Criptografia.criptografar("mesmo-texto", chave)
        assertNotEquals(a, b)
        assertEquals("mesmo-texto", Criptografia.descriptografar(a, chave))
        assertEquals("mesmo-texto", Criptografia.descriptografar(b, chave))
    }

    @Test
    fun `chave errada nao descriptografa`() {
        val cifrado = Criptografia.criptografar("segredo", chave)
        assertFailsWith<IllegalArgumentException> {
            Criptografia.descriptografar(cifrado, outraChave)
        }
    }

    @Test
    fun `chave invalida e rejeitada`() {
        assertFalse(Criptografia.chaveValida(null))
        assertFalse(Criptografia.chaveValida(""))
        assertFalse(Criptografia.chaveValida("curta-demais"))
        assertFalse(Criptografia.chaveValida("!!!nao-e-base64!!!"))
        assertTrue(Criptografia.chaveValida(chave))
        assertFailsWith<IllegalArgumentException> {
            Criptografia.criptografar("x", "curta-demais")
        }
    }

    @Test
    fun `valor em formato invalido e rejeitado`() {
        assertFailsWith<IllegalArgumentException> {
            Criptografia.descriptografar("sem-formato", chave)
        }
        assertFailsWith<IllegalArgumentException> {
            Criptografia.descriptografar("v1\$abc", chave)
        }
        assertFailsWith<IllegalArgumentException> {
            Criptografia.descriptografar("v2\$YWJj\$ZGVm", chave)
        }
    }
}
