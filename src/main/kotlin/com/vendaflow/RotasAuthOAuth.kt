package com.vendaflow

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/**
 * Rotas de OAuth (extraido de Application.kt, item 39 da
 * auditoria): entrar com Google e com Apple, e a conexao do
 * OneDrive (Microsoft) — que tambem mora em /api/auth. O cookie
 * de state (item 5) e emitido/conferido aqui.
 */

/**
 * URL de retorno do OAuth quando o login é recusado: redireciona para
 * a tela de login com o erro no hash, sem emitir sessão. O callback é
 * um fluxo de navegador, então um erro JSON mostraria uma página crua
 * ao usuário — o redirect segue o mesmo padrão do erro de vinculação.
 * O provedor vai no parâmetro `provedor` para o frontend nomear o
 * método original — seguro aqui porque quem chegou até o callback já
 * provou, via Google/Apple, que o e-mail é dele. Valores fora da lista
 * conhecida são descartados.
 */
fun urlErroAuth(erro: String, provedor: String): String {
    val p = when (provedor) {
        "google", "apple", "email" -> provedor
        else -> ""
    }
    return if (p.isEmpty()) "/#erro=$erro"
    else "/#erro=$erro&provedor=$p"
}

/**
 * URL de retorno do OAuth quando o e-mail já pertence a uma conta de
 * outro login: redireciona para a tela de login com o erro no hash,
 * sem emitir sessão.
 */
fun urlErroVinculacao(providerExistente: String): String =
    urlErroAuth("conta-outro-login", providerExistente)

/**
 * Emite o cookie que vincula o state OAuth ao navegador (item 5).
 *
 * - Google: `SameSite=Lax` — o callback é um GET de navegação top-level
 *   (redirect do accounts.google.com) e o Lax é enviado nesse caso.
 * - Apple: `SameSite=None` — o callback é um POST cross-site
 *   (`form_post` da appleid.apple.com) e o Lax NÃO é enviado num POST
 *   cross-site; sem `None`, o login com Apple entraria em loop (o
 *   callback não acharia o cookie). `None` exige `Secure`.
 *
 * `Secure` só quando a base é https (produção no Railway): em
 * desenvolvimento local (http://localhost) o cookie precisa circular sem
 * TLS. Em produção a base é sempre https.
 *
 * O cookie dura 10 min (o mesmo do state), só vale para `/api/auth` e é
 * HttpOnly (o JS não precisa lê-lo — só o servidor confere). O callback
 * o apaga depois de conferir ([limparCookieStateOAuth]).
 */
private fun ApplicationCall.emitirCookieStateOAuth(state: String, sameSite: String) {
    val seguro = baseUrl().startsWith("https")
    response.cookies.append(
        COOKIE_STATE_OAUTH,
        state,
        maxAge = 600,
        path = "/api/auth",
        httpOnly = true,
        secure = seguro,
        extensions = mapOf("SameSite" to sameSite)
    )
}

/**
 * Apaga o cookie de state OAuth (chamado pelo callback depois de
 * conferir): `maxAge = 0` manda o navegador descartá-lo.
 */
private fun ApplicationCall.limparCookieStateOAuth() {
    response.cookies.append(COOKIE_STATE_OAUTH, "", maxAge = 0, path = "/api/auth")
}

fun Route.rotasAuthOAuth() {
    route("/auth") {
        // ------------------- Entrar com Google -------------------
        get("/google") {
            val clientId = env("GOOGLE_CLIENT_ID")
            val clientSecret = env("GOOGLE_CLIENT_SECRET")
            if (clientId == null || clientSecret == null) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    ErroResposta("Login com Google não configurado. Defina GOOGLE_CLIENT_ID e GOOGLE_CLIENT_SECRET (ver README).")
                )
                return@get
            }
            if (!call.limitarOAuthInicio()) return@get
            val state = OAuthState.gerar()
            // Vincula o state ao navegador (item 5): sem o cookie
            // batendo com o state, o callback rejeita — um
            // atacante não consegue fazer a vítima completar um
            // fluxo iniciado por ele (login CSRF).
            call.emitirCookieStateOAuth(state, "Lax")
            val redirectUri = "${baseUrl()}/api/auth/google/callback"
            call.respondRedirect(GoogleOAuth.urlAutorizacao(clientId, redirectUri, state))
        }

        get("/google/callback") {
            val code = call.request.queryParameters["code"]
            val state = call.request.queryParameters["state"]
            val erro = call.request.queryParameters["error"]
            if (erro != null) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Login com Google cancelado ou negado."))
                return@get
            }
            if (code.isNullOrBlank() ||
                !cookieStateConfere(call.request.cookies[COOKIE_STATE_OAUTH], state) ||
                !OAuthState.consumir(state)
            ) {
                // O cookie é conferido ANTES de consumir o state:
                // um cookie errado não queima o state (dá para
                // tentar de novo dentro dos 10 min).
                call.limparCookieStateOAuth()
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Sessão de login inválida ou expirada. Tente novamente."))
                return@get
            }
            call.limparCookieStateOAuth()
            val clientId = env("GOOGLE_CLIENT_ID")!!
            val clientSecret = env("GOOGLE_CLIENT_SECRET")!!
            try {
                val googleUser = emIO {
                    GoogleOAuth.trocarCodigo(
                        clientId, clientSecret, code, "${baseUrl()}/api/auth/google/callback"
                    )
                }
                when (val resultado = Database.criarOuBuscarUsuarioOAuth(
                    "google", googleUser.sub, googleUser.email.lowercase(), googleUser.emailVerificado
                )) {
                    is Database.ResultadoOAuth.Ok -> {
                        val token = Database.criarSessao(resultado.usuarioId)
                        call.respondRedirect("/#token=$token")
                    }
                    is Database.ResultadoOAuth.EmailDeOutroProvedor -> {
                        // Sem vinculação automática e sem sessão:
                        // o usuário precisa entrar pelo método original.
                        call.application.environment.log.warn(
                            "Login com Google recusado: e-mail já cadastrado com " +
                                "${resultado.providerExistente}; nenhuma sessão emitida."
                        )
                        call.respondRedirect(urlErroVinculacao(resultado.providerExistente))
                    }
                    is Database.ResultadoOAuth.EmailNaoVerificado -> {
                        // O Google não confirmou o e-mail e a conta
                        // ainda não existe: nada foi criado e nenhuma
                        // sessão é emitida.
                        call.application.environment.log.warn(
                            "Login com Google recusado: e-mail não verificado pelo Google; nenhuma conta criada e nenhuma sessão emitida."
                        )
                        call.respondRedirect(urlErroAuth("email-nao-verificado", "google"))
                    }
                }
            } catch (e: Exception) {
                call.application.environment.log.error("Falha no callback do Google", e)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ErroResposta("Não foi possível concluir o login com Google. Tente novamente.")
                )
            }
        }

        // ------------------- Entrar com Apple -------------------
        get("/apple") {
            if (!appleConfigurado()) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    ErroResposta("Login com Apple não configurado. Defina APPLE_CLIENT_ID, APPLE_TEAM_ID, APPLE_KEY_ID e APPLE_PRIVATE_KEY (ver README).")
                )
                return@get
            }
            if (!call.limitarOAuthInicio()) return@get
            val state = OAuthState.gerar()
            // Vincula o state ao navegador (item 5) com
            // SameSite=None: o callback da Apple é um POST
            // cross-site (form_post) e o Lax não seria enviado —
            // ver emitirCookieStateOAuth.
            call.emitirCookieStateOAuth(state, "None")
            val redirectUri = "${baseUrl()}/api/auth/apple/callback"
            call.respondRedirect(AppleOAuth.urlAutorizacao(env("APPLE_CLIENT_ID")!!, redirectUri, state))
        }

        post("/apple/callback") {
            val params = call.receiveParameters()
            val code = params["code"]
            val state = params["state"]
            val erro = params["error"]
            if (erro != null) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Login com Apple cancelado ou negado."))
                return@post
            }
            if (code.isNullOrBlank() ||
                !cookieStateConfere(call.request.cookies[COOKIE_STATE_OAUTH], state) ||
                !OAuthState.consumir(state)
            ) {
                // O cookie é conferido ANTES de consumir o state
                // (mesmo motivo do callback do Google).
                call.limparCookieStateOAuth()
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Sessão de login inválida ou expirada. Tente novamente."))
                return@post
            }
            call.limparCookieStateOAuth()
            try {
                val clientId = env("APPLE_CLIENT_ID")!!
                val clientSecret = AppleOAuth.gerarClientSecret(
                    env("APPLE_TEAM_ID")!!,
                    env("APPLE_KEY_ID")!!,
                    clientId,
                    env("APPLE_PRIVATE_KEY")!!
                )
                val idToken = emIO {
                    AppleOAuth.trocarCodigo(
                        clientId, clientSecret, code, "${baseUrl()}/api/auth/apple/callback"
                    )
                }
                // A validação busca o JWKS da Apple por HTTPS quando
                // o cache venceu (item 24): também roda no IO.
                val appleUser = emIO { AppleOAuth.validarIdToken(idToken, clientId) }
                    ?: throw RuntimeException("id_token da Apple inválido.")
                // A Apple só envia o e-mail no primeiro login: um
                // usuário já cadastrado é reconhecido só pelo `sub`
                // (identidade estável), sem exigir o e-mail.
                val existente = Database.buscarPorProvider("apple", appleUser.sub)
                if (existente != null) {
                    val token = Database.criarSessao(existente.id)
                    call.respondRedirect("/#token=$token")
                    return@post
                }
                // Sem conta existente, o e-mail é obrigatório: sem
                // ele não há como criar a conta (o e-mail é a
                // identificação do usuário no app).
                val email = appleUser.email?.lowercase()
                if (email == null) {
                    call.application.environment.log.warn(
                        "Login com Apple recusado: id_token sem e-mail e sem conta existente; nenhuma conta criada e nenhuma sessão emitida."
                    )
                    call.respondRedirect(urlErroAuth("apple-sem-email", ""))
                    return@post
                }
                when (val resultado = Database.criarOuBuscarUsuarioOAuth(
                    "apple", appleUser.sub, email, true
                )) {
                    is Database.ResultadoOAuth.Ok -> {
                        val token = Database.criarSessao(resultado.usuarioId)
                        call.respondRedirect("/#token=$token")
                    }
                    is Database.ResultadoOAuth.EmailDeOutroProvedor -> {
                        // Sem vinculação automática e sem sessão:
                        // o usuário precisa entrar pelo método original.
                        call.application.environment.log.warn(
                            "Login com Apple recusado: e-mail já cadastrado com " +
                                "${resultado.providerExistente}; nenhuma sessão emitida."
                        )
                        call.respondRedirect(urlErroVinculacao(resultado.providerExistente))
                    }
                    is Database.ResultadoOAuth.EmailNaoVerificado -> {
                        // Inalcançável na Apple: o e-mail da Apple
                        // sempre chega verificado (o id_token é
                        // assinado por ela). Mantido para o `when`
                        // continuar exaustivo se a regra mudar.
                        call.application.environment.log.warn(
                            "Login com Apple recusado: e-mail não verificado; nenhuma conta criada e nenhuma sessão emitida."
                        )
                        call.respondRedirect(urlErroAuth("email-nao-verificado", "apple"))
                    }
                }
            } catch (e: Exception) {
                call.application.environment.log.error("Falha no callback da Apple", e)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ErroResposta("Não foi possível concluir o login com Apple. Tente novamente.")
                )
            }
        }

        // ------------------- Conectar o OneDrive (Microsoft) -------------------
        // NÃO é login: o usuário já está logado no Vendi e vincula
        // o OneDrive dele. Por isso a rota exige Bearer e devolve
        // a URL de autorização como JSON (o frontend navega para
        // ela) — um redirect direto não carregaria o token. O
        // state guarda qual usuário Vendi iniciou a conexão (o
        // callback é um fluxo de navegador, sem Bearer).
        get("/microsoft") {
            val usuarioId = call.exigirAuth() ?: return@get
            if (!microsoftConfigurado()) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    ErroResposta("OneDrive não configurado. Defina MICROSOFT_CLIENT_ID, MICROSOFT_CLIENT_SECRET e MICROSOFT_TOKEN_KEY (ver README).")
                )
                return@get
            }
            val state = OAuthState.gerar(usuarioId)
            // Follow-up do item 5 (fase 6): vincula o state ao
            // navegador com o mesmo cookie do Google/Apple
            // (SameSite=Lax — o callback da Microsoft é um GET
            // de navegação top-level, como o do Google). Sem o
            // cookie batendo com o state, o callback rejeita:
            // sem ele, um atacante iniciava a conexão e fazia a
            // vítima completá-la, vinculando o OneDrive do
            // atacante à conta Vendi da vítima.
            call.emitirCookieStateOAuth(state, "Lax")
            call.respond(
                UrlAutorizacaoResposta(
                    MicrosoftOAuth.urlAutorizacao(
                        env("MICROSOFT_CLIENT_ID")!!,
                        microsoftRedirectUri(),
                        state
                    )
                )
            )
        }

        get("/microsoft/callback") {
            val code = call.request.queryParameters["code"]
            val state = call.request.queryParameters["state"]
            val erro = call.request.queryParameters["error"]
            if (erro != null) {
                call.limparCookieStateOAuth()
                call.respondRedirect("/#microsoft=erro")
                return@get
            }
            // Follow-up do item 5 (fase 6): o cookie é conferido
            // ANTES de consumir o state (ver
            // conferirStateMicrosoft) — um cookie errado não
            // queima o state, como no Google/Apple.
            val usuarioId = conferirStateMicrosoft(
                call.request.cookies[COOKIE_STATE_OAUTH], state
            )
            if (code.isNullOrBlank() || usuarioId == null) {
                // Fluxo de navegador: volta para o app com o erro
                // no hash, em vez de mostrar um JSON cru (o mesmo
                // padrão dos outros erros deste callback).
                call.limparCookieStateOAuth()
                call.respondRedirect("/#microsoft=erro")
                return@get
            }
            call.limparCookieStateOAuth()
            if (!microsoftConfigurado()) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    ErroResposta("OneDrive não configurado. Defina MICROSOFT_CLIENT_ID, MICROSOFT_CLIENT_SECRET e MICROSOFT_TOKEN_KEY (ver README).")
                )
                return@get
            }
            try {
                val clientId = env("MICROSOFT_CLIENT_ID")!!
                val clientSecret = env("MICROSOFT_CLIENT_SECRET")!!
                val tokens = emIO {
                    MicrosoftOAuth.trocarCodigo(
                        clientId, clientSecret, code, microsoftRedirectUri()
                    )
                }
                val refresh = tokens.refreshToken
                    ?: throw RuntimeException("Microsoft não devolveu refresh_token (falta o scope offline_access).")
                val perfil = emIO { MicrosoftOAuth.buscarPerfil(tokens.accessToken) }
                val chave = env("MICROSOFT_TOKEN_KEY")!!
                Database.salvarConexaoMicrosoft(
                    usuarioId,
                    perfil.id,
                    perfil.email ?: "",
                    Criptografia.criptografar(refresh, chave),
                    System.currentTimeMillis() + tokens.expiraEmSegundos * 1000
                )
                call.respondRedirect("/#microsoft=conectado")
            } catch (e: Exception) {
                call.application.environment.log.error("Falha no callback da Microsoft", e)
                call.respondRedirect("/#microsoft=erro")
            }
        }
    }
}
