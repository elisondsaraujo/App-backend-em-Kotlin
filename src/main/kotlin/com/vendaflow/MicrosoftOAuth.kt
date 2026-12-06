package com.vendaflow

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * OAuth2 da Microsoft (contas pessoais) para a conexão do OneDrive.
 *
 * NÃO é um provedor de login: a Microsoft aqui conecta o OneDrive do
 * usuário à conta Vendi que ele já tem (ver a tabela
 * `conexoes_microsoft`). A regra estrita de vinculação do login
 * (Database.criarOuBuscarUsuarioOAuth) não se aplica — o e-mail da conta
 * Microsoft pode ser diferente do e-mail da conta Vendi.
 *
 * Fluxo (authorization code, autoridade `consumers` — só contas
 * pessoais): o app redireciona para a Microsoft, recebe o `code` no
 * callback, troca por access + refresh token e busca o perfil em
 * `GET /me`. O scope `offline_access` é o que faz a Microsoft devolver
 * o refresh token; sem ele, só access token (≈1h) e o usuário teria
 * que autorizar de novo a cada uso.
 *
 * O refresh token é guardado criptografado (ver Criptografia) e
 * rotaciona a cada uso: a resposta da renovação traz um refresh novo e
 * o antigo deve ser descartado. Se ficar 90 dias sem uso (ou a senha
 * for trocada / o acesso revogado), a Microsoft responde
 * `AADSTS70008`/`invalid_grant` e a conexão precisa ser refeita — ver
 * [TokenExpirado].
 *
 * Tudo com java.net.HttpURLConnection, como Google/Apple (OAuth.kt) —
 * nenhuma lib nova. As funções de rede aceitam os clientes injetáveis
 * ([postForm] e [getComBearer]) e as bases injetáveis ([loginBaseUrl] e
 * [graphBaseUrl]) para os testes apontarem para um servidor local.
 */
object MicrosoftOAuth {
    const val ESCOPOS = "openid profile User.Read Files.ReadWrite offline_access"

    data class TokensMicrosoft(
        val accessToken: String,
        /** Null quando a Microsoft não devolveu refresh (não deveria acontecer com offline_access). */
        val refreshToken: String?,
        val expiraEmSegundos: Long
    )

    data class PerfilMicrosoft(val id: String, val email: String?)

    /**
     * O refresh token morreu (90 dias sem uso, senha trocada ou acesso
     * revogado). Quem chama apaga a conexão e responde pedindo
     * reconexão — nunca 500 genérico.
     */
    class TokenExpirado : RuntimeException("A conexão com o OneDrive expirou. Conecte o OneDrive novamente.")

    fun urlAutorizacao(
        clientId: String,
        redirectUri: String,
        state: String,
        loginBaseUrl: String = "https://login.microsoftonline.com"
    ): String {
        val q = FormUrl.encode(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to ESCOPOS,
                "state" to state
            )
        )
        return "$loginBaseUrl/consumers/oauth2/v2.0/authorize?$q"
    }

    private fun tokensDe(resposta: JsonObject): TokensMicrosoft {
        val accessToken = resposta["access_token"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Microsoft não devolveu access_token.")
        val refreshToken = resposta["refresh_token"]?.jsonPrimitive?.content
        val expiraEm = resposta["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600
        return TokensMicrosoft(accessToken, refreshToken, expiraEm)
    }

    /** true quando a mensagem de erro indica refresh token expirado/revogado. */
    fun ehErroTokenExpirado(mensagem: String?): Boolean {
        if (mensagem == null) return false
        return "AADSTS70008" in mensagem || "AADSTS700082" in mensagem || "invalid_grant" in mensagem
    }

    /** Troca o `code` do callback por access + refresh token. */
    fun trocarCodigo(
        clientId: String,
        clientSecret: String,
        code: String,
        redirectUri: String,
        postForm: (String, Map<String, String>) -> JsonObject = HttpJson::postForm,
        loginBaseUrl: String = "https://login.microsoftonline.com"
    ): TokensMicrosoft {
        val resposta = try {
            postForm(
                "$loginBaseUrl/consumers/oauth2/v2.0/token",
                mapOf(
                    "client_id" to clientId,
                    "client_secret" to clientSecret,
                    "code" to code,
                    "redirect_uri" to redirectUri,
                    "grant_type" to "authorization_code"
                )
            )
        } catch (e: RuntimeException) {
            // Código inválido/expirado: erro do provedor, não 500.
            throw RuntimeException("Não foi possível concluir a conexão com a Microsoft: ${e.message}")
        }
        return tokensDe(resposta)
    }

    /**
     * Troca o refresh token guardado por um access token novo. A resposta
     * traz um refresh token NOVO (rotação) — quem chama salva o novo e
     * descarta o antigo. Quando a resposta não traz refresh novo, devolve
     * null em [TokensMicrosoft.refreshToken] e o antigo continua valendo.
     * Lança [TokenExpirado] quando o refresh morreu.
     */
    fun renovarRefreshToken(
        clientId: String,
        clientSecret: String,
        refreshToken: String,
        postForm: (String, Map<String, String>) -> JsonObject = HttpJson::postForm,
        loginBaseUrl: String = "https://login.microsoftonline.com"
    ): TokensMicrosoft {
        val resposta = try {
            postForm(
                "$loginBaseUrl/consumers/oauth2/v2.0/token",
                mapOf(
                    "client_id" to clientId,
                    "client_secret" to clientSecret,
                    "refresh_token" to refreshToken,
                    "grant_type" to "refresh_token",
                    "scope" to ESCOPOS
                )
            )
        } catch (e: Exception) {
            // IOException (rede/SSL/timeout) também cai aqui: postForm
            // lança RuntimeException só para HTTP != 2xx; falha de rede
            // é IOException e, sem este catch amplo, viraria 500 na rota
            // em vez de 502.
            if (ehErroTokenExpirado(e.message)) throw TokenExpirado()
            throw RuntimeException("Não foi possível renovar a conexão com o OneDrive: ${e.message}")
        }
        return tokensDe(resposta)
    }

    /** Busca o perfil do usuário em GET /me (id + e-mail). */
    fun buscarPerfil(
        accessToken: String,
        getComBearer: (String, String) -> JsonObject = HttpJson::getComBearer,
        graphBaseUrl: String = "https://graph.microsoft.com/v1.0"
    ): PerfilMicrosoft {
        val perfil = getComBearer("$graphBaseUrl/me", accessToken)
        val id = perfil["id"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Microsoft não devolveu o identificador do usuário.")
        // Conta pessoal: o e-mail vem em `mail` ou, quando vazio, no
        // `userPrincipalName` (que para contas pessoais é o e-mail).
        val email = perfil["mail"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: perfil["userPrincipalName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        return PerfilMicrosoft(id, email)
    }
}
