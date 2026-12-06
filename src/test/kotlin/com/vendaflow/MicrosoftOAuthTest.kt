package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes do OAuth da Microsoft (ver MicrosoftOAuth) com os clientes HTTP
 * injetados — testa o caminho de verdade sem tocar na rede (o sandbox
 * desta VM bloqueia TCP até para loopback, então não há servidor falso).
 * O fluxo real com a Microsoft só pode ser validado depois que o usuário
 * criar o app no Azure.
 */
class MicrosoftOAuthTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** postForm falso que devolve o JSON dado (ou lança como o HttpJson). */
    private fun postFormFalso(
        resposta: String,
        status: Int = 200,
        capturar: MutableList<Pair<String, Map<String, String>>>? = null
    ): (String, Map<String, String>) -> JsonObject {
        return { url, campos ->
            capturar?.add(url to campos)
            if (status !in 200..299) throw RuntimeException("HTTP $status em $url: $resposta")
            json.parseToJsonElement(resposta) as JsonObject
        }
    }

    private fun getComBearerFalso(resposta: String, status: Int = 200): (String, String) -> JsonObject {
        return { url, _ ->
            if (status !in 200..299) throw RuntimeException("HTTP $status em $url: $resposta")
            json.parseToJsonElement(resposta) as JsonObject
        }
    }

    @Test
    fun `url de autorizacao tem os parametros certos`() {
        val url = MicrosoftOAuth.urlAutorizacao("cid", "https://app/callback", "state-123")
        assertTrue(url.startsWith("https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize?"))
        assertTrue("client_id=cid" in url)
        assertTrue("response_type=code" in url)
        assertTrue("state=state-123" in url)
        assertTrue("offline_access" in url)
        assertTrue("Files.ReadWrite" in url)
    }

    @Test
    fun `trocar codigo devolve access e refresh token`() {
        val capturadas = mutableListOf<Pair<String, Map<String, String>>>()
        val tokens = MicrosoftOAuth.trocarCodigo(
            "cid", "segredo", "codigo-123", "https://app/callback",
            postForm = postFormFalso(
                """{"access_token":"tok-abc","refresh_token":"ref-abc","expires_in":3600,"token_type":"Bearer"}""",
                capturar = capturadas
            )
        )
        assertEquals("tok-abc", tokens.accessToken)
        assertEquals("ref-abc", tokens.refreshToken)
        assertEquals(3600, tokens.expiraEmSegundos)
        val (url, campos) = capturadas.single()
        assertTrue(url.endsWith("/consumers/oauth2/v2.0/token"))
        assertEquals("authorization_code", campos["grant_type"])
        assertEquals("codigo-123", campos["code"])
    }

    @Test
    fun `renovar refresh token devolve o refresh rotacionado`() {
        val capturadas = mutableListOf<Pair<String, Map<String, String>>>()
        val tokens = MicrosoftOAuth.renovarRefreshToken(
            "cid", "segredo", "ref-antigo",
            postForm = postFormFalso(
                """{"access_token":"tok-novo","refresh_token":"ref-novo","expires_in":3600,"token_type":"Bearer"}""",
                capturar = capturadas
            )
        )
        assertEquals("tok-novo", tokens.accessToken)
        assertEquals("ref-novo", tokens.refreshToken)
        assertEquals("refresh_token", capturadas.single().second["grant_type"])
        assertEquals("ref-antigo", capturadas.single().second["refresh_token"])
    }

    @Test
    fun `renovar sem refresh novo devolve null e o antigo continua valendo`() {
        val tokens = MicrosoftOAuth.renovarRefreshToken(
            "cid", "segredo", "ref-antigo",
            postForm = postFormFalso(
                """{"access_token":"tok-novo","expires_in":3600,"token_type":"Bearer"}"""
            )
        )
        assertEquals("tok-novo", tokens.accessToken)
        assertNull(tokens.refreshToken)
    }

    @Test
    fun `refresh expirado vira TokenExpirado`() {
        assertFailsWith<MicrosoftOAuth.TokenExpirado> {
            MicrosoftOAuth.renovarRefreshToken(
                "cid", "segredo", "ref-morto",
                postForm = postFormFalso(
                    """{"error":"invalid_grant","error_description":"AADSTS70008: The refresh token has expired due to inactivity."}""",
                    status = 400
                )
            )
        }
    }

    @Test
    fun `renovar com falha de rede vira RuntimeException e nao TokenExpirado`() {
        // IOException (rede/SSL/timeout) não é RuntimeException: sem o
        // catch amplo, vazava até a rota e virava 500 em vez de 502.
        val erro = assertFailsWith<RuntimeException> {
            MicrosoftOAuth.renovarRefreshToken(
                "id", "segredo", "refresh",
                postForm = { _, _ -> throw java.io.IOException("rede caiu") }
            )
        }
        assertFalse(erro is MicrosoftOAuth.TokenExpirado)
        assertTrue(erro.message?.contains("Não foi possível renovar") == true)
    }

    @Test
    fun `codigo invalido nao vira TokenExpirado`() {
        // A troca de código com invalid_grant é erro do fluxo (código
        // ruim), não refresh expirado — não pode virar TokenExpirado.
        val erro = assertFailsWith<RuntimeException> {
            MicrosoftOAuth.trocarCodigo(
                "cid", "segredo", "codigo-ruim", "https://app/callback",
                postForm = postFormFalso(
                    """{"error":"invalid_grant","error_description":"AADSTS70000: The provided authorization code is invalid."}""",
                    status = 400
                )
            )
        }
        assertTrue(erro !is MicrosoftOAuth.TokenExpirado)
    }

    @Test
    fun `buscar perfil devolve id e email`() {
        val perfil = MicrosoftOAuth.buscarPerfil(
            "tok-abc",
            getComBearer = getComBearerFalso(
                """{"id":"ms-123","mail":"elison@outlook.com","userPrincipalName":"elison@outlook.com"}"""
            )
        )
        assertEquals("ms-123", perfil.id)
        assertEquals("elison@outlook.com", perfil.email)
    }

    @Test
    fun `buscar perfil usa userPrincipalName quando mail vem vazio`() {
        val perfil = MicrosoftOAuth.buscarPerfil(
            "tok-abc",
            getComBearer = getComBearerFalso(
                """{"id":"ms-456","mail":"","userPrincipalName":"elison@outlook.com"}"""
            )
        )
        assertEquals("ms-456", perfil.id)
        assertEquals("elison@outlook.com", perfil.email)
    }

    @Test
    fun `ehErroTokenExpirado reconhece os codigos da Microsoft`() {
        assertTrue(MicrosoftOAuth.ehErroTokenExpirado("AADSTS70008: expirado"))
        assertTrue(MicrosoftOAuth.ehErroTokenExpirado("AADSTS700082: revogado"))
        assertTrue(MicrosoftOAuth.ehErroTokenExpirado("""{"error":"invalid_grant"}"""))
        assertTrue(!MicrosoftOAuth.ehErroTokenExpirado("HTTP 500 em ..."))
        assertTrue(!MicrosoftOAuth.ehErroTokenExpirado(null))
    }
}
