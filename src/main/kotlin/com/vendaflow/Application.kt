package com.vendaflow

import io.ktor.http.*
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.utils.io.toByteArray
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.LocalDate

@Serializable
data class ErroResposta(val erro: String)

@Serializable
data class RegistrarRequest(val email: String, val senha: String)

@Serializable
data class VerificarRequest(val email: String, val codigo: String)

@Serializable
data class LoginRequest(val email: String, val senha: String)

@Serializable
data class ReenviarRequest(val email: String)

@Serializable
data class UsuarioPublico(
    val id: Long,
    val email: String,
    val provider: String,
    val emailVerificado: Boolean
)

@Serializable
data class SessaoResposta(val token: String, val usuario: UsuarioPublico)

@Serializable
data class AuthConfig(val google: Boolean, val apple: Boolean, val email: Boolean)

/** Resposta de registrar/reenviar (o kotlinx-serialization não aceita
 *  Map com valores de tipos diferentes). */
@Serializable
data class MensagemResposta(val ok: Boolean, val mensagem: String, val emailEnviado: Boolean = false)

fun main() {
    Database.init()

    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureApp()
    }.start(wait = true)
}

private fun env(nome: String): String? = System.getenv(nome)?.takeIf { it.isNotBlank() }

/** Base pública do app (para as URIs de redirecionamento do OAuth). */
private fun baseUrl(): String {
    val configurada = env("APP_BASE_URL")
    if (configurada != null) return configurada.trimEnd('/')
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    return "http://localhost:$port"
}

private fun Database.Usuario.publico() =
    UsuarioPublico(id, email, provider, emailVerificado)

/**
 * Extrai o token de um header `Authorization`, aceitando o esquema
 * "bearer" em qualquer caixa e espaços extras (RFC 7235). "Bearer" sem
 * token, ou outro esquema, devolve null.
 */
fun tokenDeAuthorization(header: String?): String? {
    if (header == null || header.length < 7) return null
    if (!header.substring(0, 6).equals("Bearer", ignoreCase = true)) return null
    if (header[6] != ' ') return null
    return header.substring(7).trim().takeIf { it.isNotBlank() }
}

private fun ApplicationCall.tokenBearer(): String? =
    tokenDeAuthorization(request.headers[HttpHeaders.Authorization])

/**
 * Guarda das rotas protegidas: valida o `Authorization: Bearer <token>`.
 * Responde 401 e retorna null quando não há sessão válida.
 */
private suspend fun ApplicationCall.exigirAuth(): Long? {
    val token = tokenBearer()
    val sessao = token?.let { Database.buscarSessao(it) }
    if (sessao == null) {
        respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
        return null
    }
    return sessao.usuarioId
}

/**
 * Lê o arquivo de importação do multipart (campo `arquivo`), com o limite
 * de 2 MB. Devolve null quando não há arquivo válido — nesse caso a
 * resposta de erro já foi enviada. Usado pela importação e pela prévia,
 * para não duplicar a leitura do multipart.
 */
private suspend fun ApplicationCall.receberArquivoImportacao(): ByteArray? {
    val arquivo = try {
        val multipart = receiveMultipart()
        var bytes: ByteArray? = null
        multipart.forEachPart { parte ->
            try {
                if (parte is PartData.FileItem && parte.name == "arquivo") {
                    bytes = parte.provider().toByteArray()
                }
            } finally {
                parte.release()
            }
        }
        bytes
    } catch (e: Exception) {
        application.environment.log.warn("Importação CSV: multipart inválido", e)
        respond(HttpStatusCode.BadRequest, ErroResposta("Envie um arquivo CSV no campo \"arquivo\"."))
        return null
    }
    if (arquivo == null || arquivo.isEmpty()) {
        respond(HttpStatusCode.BadRequest, ErroResposta("Selecione um arquivo CSV para importar."))
        return null
    }
    if (arquivo.size > 2 * 1024 * 1024) {
        respond(HttpStatusCode.PayloadTooLarge, ErroResposta("O arquivo é muito grande (máximo 2 MB)."))
        return null
    }
    return arquivo
}

/**
 * IP do cliente para o rate limit, atrás do Railway.
 *
 * O Railway (como qualquer proxy) acrescenta o IP real do cliente ao
 * FINAL do `X-Forwarded-For` — então o último da lista é o confiável.
 * O primeiro pode ser falsificado: basta o cliente enviar o cabeçalho
 * com um IP inventado e o limite passaria a contar para o IP falso,
 * deixando o atacante trocar de IP declarado a cada tentativa. Sem o
 * cabeçalho, usa o IP da conexão direta.
 */
fun ipClienteDoCabecalho(xForwardedFor: String?, remoteHost: String): String =
    xForwardedFor?.split(",")?.map { it.trim() }?.lastOrNull { it.isNotEmpty() }
        ?: remoteHost

/**
 * Rate limit de /api/auth.
 *
 * Dois buckets por tentativa: um por IP+e-mail (10/15 min) e um agregado
 * só por IP (200/15 min). Só o primeiro não basta: um IP poderia fazer
 * 10 tentativas por e-mail vezes e-mails ilimitados. 200 tentativas por
 * IP em 15 min está muito acima de qualquer uso legítimo.
 */
const val RATE_LIMIT_POR_IP_EMAIL = 10
const val RATE_LIMIT_POR_IP = 200
const val RATE_LIMIT_JANELA_MS = 15L * 60 * 1000

private suspend fun ApplicationCall.limitarAuth(email: String): Boolean {
    val ip = ipClienteDoCabecalho(request.headers["X-Forwarded-For"], request.local.remoteHost)
    if (!RateLimit.tentar("ip:$ip", RATE_LIMIT_POR_IP, RATE_LIMIT_JANELA_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Tente novamente em alguns minutos.")
        )
        return false
    }
    val chave = "$ip|${email.lowercase()}"
    if (!RateLimit.tentar(chave, RATE_LIMIT_POR_IP_EMAIL, RATE_LIMIT_JANELA_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Tente novamente em alguns minutos.")
        )
        return false
    }
    return true
}

private const val CODIGO_VALIDADE_MS = 10L * 60 * 1000
private const val REENVIO_INTERVALO_MS = 60L * 1000
private const val CODIGO_MAX_TENTATIVAS = 5

/**
 * Mensagem do 409 quando o e-mail já está cadastrado e verificado.
 * Nomeia o método original quando a conta existente é OAuth — dizer
 * apenas "Faça login" para uma conta Google/Apple deixaria o usuário
 * tentando entrar com uma senha que não existe.
 */
fun mensagemCadastroExistente(providerExistente: String): String = when (providerExistente) {
    "google" -> "Este e-mail já está cadastrado com Google. Entre com o Google."
    "apple" -> "Este e-mail já está cadastrado com Apple. Entre com a Apple."
    else -> "Este e-mail já está cadastrado. Faça login."
}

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

/** Gera um código novo, salva o hash e envia por e-mail (ou modo dev). */
private fun gerarEEnviarCodigo(email: String): EnvioEmail.Resultado {
    val codigo = Codigos.gerar()
    Database.salvarCodigo(email, Codigos.hash(codigo), System.currentTimeMillis() + CODIGO_VALIDADE_MS)
    return EnvioEmail.enviarCodigo(email, codigo)
}

/** Mensagem devolvida ao cliente quando o envio do código falha. O
 *  detalhe do Resend vai só para o log do servidor (sem o código e sem a
 *  chave); o cliente recebe só esta mensagem genérica. */
private const val FALHA_ENVIO_CODIGO_MSG =
    "Não foi possível enviar o código de verificação. Tente novamente em alguns minutos."

/**
 * Pode pedir outro código? Sem código salvo, sim; com código recente
 * (menos de 60 s), não. Mesma regra no registrar (cadastro pendente),
 * no login (e-mail não confirmado) e no reenviar-codigo.
 */
fun podeReenviarCodigo(
    codigoSalvo: Database.CodigoVerificacao?,
    agoraMs: Long = System.currentTimeMillis()
): Boolean = codigoSalvo == null || agoraMs - codigoSalvo.createdAt >= REENVIO_INTERVALO_MS

/**
 * Cadastro pendente pedindo código de novo: respeita o intervalo de 60 s
 * entre reenvios e responde 200 (novo código), 429 (cedo demais) ou 502
 * (falha no envio). Usado pelo registrar (ramo de existente e corrida)
 * e pelo reenviar-codigo.
 */
private suspend fun ApplicationCall.reenviarCodigoPendente(email: String) {
    val codigoSalvo = Database.buscarCodigo(email)
    if (!podeReenviarCodigo(codigoSalvo)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Aguarde 60 segundos antes de pedir outro código.")
        )
        return
    }
    val resultado = gerarEEnviarCodigo(email)
    if (falhaEnvioCodigo(email, resultado) != null) {
        respond(HttpStatusCode.BadGateway, ErroResposta(FALHA_ENVIO_CODIGO_MSG))
        return
    }
    respond(
        HttpStatusCode.OK,
        MensagemResposta(
            ok = true,
            mensagem = "Você já tinha um cadastro pendente. Enviamos um novo código de verificação para $email.",
            emailEnviado = resultado is EnvioEmail.Resultado.Enviado
        )
    )
}

/**
 * Registra no log do servidor a falha no envio do código (só o motivo do
 * Resend — sem o código e sem a chave) e devolve a falha, ou null quando
 * o envio não falhou. Quem chama decide o status HTTP da resposta.
 */
private fun ApplicationCall.falhaEnvioCodigo(
    email: String,
    resultado: EnvioEmail.Resultado
): EnvioEmail.Resultado.Falha? {
    val falha = resultado as? EnvioEmail.Resultado.Falha ?: return null
    application.environment.log.warn(
        "Falha ao enviar código de verificação para $email: ${falha.motivo}"
    )
    return falha
}

fun Application.configureApp() {
    install(ContentNegotiation) {
        json(Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        })
    }

    install(StatusPages) {
        exception<io.ktor.server.plugins.BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErroResposta("Corpo da requisição inválido."))
        }
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErroResposta("JSON inválido."))
        }
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("Erro não tratado", cause)
            call.respond(HttpStatusCode.InternalServerError, ErroResposta("Erro interno."))
        }
    }

    routing {
        get("/health") { call.respond(mapOf("status" to "ok")) }
        staticResources("/", "static")

        route("/api") {
            // ------------------------- Autenticação -------------------------
            route("/auth") {
                get("/config") {
                    call.respond(
                        AuthConfig(
                            google = env("GOOGLE_CLIENT_ID") != null && env("GOOGLE_CLIENT_SECRET") != null,
                            apple = env("APPLE_CLIENT_ID") != null && env("APPLE_TEAM_ID") != null &&
                                env("APPLE_KEY_ID") != null && env("APPLE_PRIVATE_KEY") != null,
                            email = EnvioEmail.configurado()
                        )
                    )
                }

                post("/registrar") {
                    val req = call.receive<RegistrarRequest>()
                    val email = req.email.trim().lowercase()
                    if (!call.limitarAuth(email)) return@post
                    if (!EmailUtil.sintaxeValida(email)) {
                        call.respond(HttpStatusCode.BadRequest, ErroResposta("Informe um e-mail válido."))
                        return@post
                    }
                    // Tamanho da senha ANTES da consulta MX (que é lenta):
                    // sem teto, o PBKDF2 vira DoS de CPU (ver Senhas).
                    val erroSenha = Senhas.erroTamanhoCadastro(req.senha)
                    if (erroSenha != null) {
                        call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                        return@post
                    }
                    when (EmailUtil.verificarDominio(email)) {
                        EmailUtil.DominioStatus.SEM_MX -> {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                ErroResposta("O domínio deste e-mail não recebe mensagens. Confira o endereço digitado.")
                            )
                            return@post
                        }
                        EmailUtil.DominioStatus.ERRO_DNS -> {
                            // DNS indisponível não é prova de que o domínio
                            // não existe: permite prosseguir (ver README).
                            call.application.environment.log.warn(
                                "Não foi possível verificar o MX de $email (DNS indisponível); cadastro permitido."
                            )
                        }
                        EmailUtil.DominioStatus.OK -> Unit
                    }
                    val existente = Database.buscarUsuarioPorEmail(email)
                    if (existente != null) {
                        if (existente.emailVerificado) {
                            call.respond(
                                HttpStatusCode.Conflict,
                                ErroResposta(mensagemCadastroExistente(existente.provider))
                            )
                            return@post
                        }
                        // Cadastro incompleto: reenvia o código em vez de duplicar.
                        call.reenviarCodigoPendente(email)
                        return@post
                    }
                    try {
                        Database.criarUsuarioEmail(email, Senhas.hash(req.senha))
                    } catch (e: java.sql.SQLException) {
                        // Corrida: outro cadastro com o mesmo e-mail passou
                        // na checagem acima e o INSERT bateu no UNIQUE. Sem
                        // o catch, virava 500. Re-busca e responde como no
                        // ramo de existente; se não há usuário, o erro não
                        // era de duplicata e volta a subir (500).
                        val aposCorrida = Database.buscarUsuarioPorEmail(email)
                        if (aposCorrida == null) throw e
                        if (aposCorrida.emailVerificado) {
                            call.respond(
                                HttpStatusCode.Conflict,
                                ErroResposta(mensagemCadastroExistente(aposCorrida.provider))
                            )
                            return@post
                        }
                        call.reenviarCodigoPendente(email)
                        return@post
                    }
                    val resultado = gerarEEnviarCodigo(email)
                    if (call.falhaEnvioCodigo(email, resultado) != null) {
                        // A conta e o código já salvos continuam válidos: uma
                        // nova tentativa de cadastro reenvia o código.
                        call.respond(HttpStatusCode.BadGateway, ErroResposta(FALHA_ENVIO_CODIGO_MSG))
                        return@post
                    }
                    call.respond(
                        HttpStatusCode.Created,
                        MensagemResposta(
                            ok = true,
                            mensagem = "Cadastro criado. Enviamos um código de verificação para $email.",
                            emailEnviado = resultado is EnvioEmail.Resultado.Enviado
                        )
                    )
                }

                post("/verificar") {
                    val req = call.receive<VerificarRequest>()
                    val email = req.email.trim().lowercase()
                    if (!call.limitarAuth(email)) return@post
                    // Mensagem genérica de propósito: não revelar se o e-mail
                    // existe, se o código expirou ou se acabou as tentativas.
                    val generico = "Código inválido ou expirado."
                    val usuario = Database.buscarUsuarioPorEmail(email)
                    val codigoSalvo = Database.buscarCodigo(email)
                    if (usuario == null || codigoSalvo == null) {
                        call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                        return@post
                    }
                    if (codigoSalvo.tentativas >= CODIGO_MAX_TENTATIVAS ||
                        codigoSalvo.expiraEm <= System.currentTimeMillis()
                    ) {
                        Database.consumirCodigo(email)
                        call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                        return@post
                    }
                    if (Codigos.hash(req.codigo.trim()) != codigoSalvo.codigoHash) {
                        Database.registrarTentativaCodigo(email)
                        call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                        return@post
                    }
                    Database.marcarEmailVerificado(usuario.id)
                    Database.consumirCodigo(email)
                    val token = Database.criarSessao(usuario.id)
                    val atualizado = Database.buscarUsuarioPorId(usuario.id)!!
                    call.respond(HttpStatusCode.OK, SessaoResposta(token, atualizado.publico()))
                }

                post("/login") {
                    val req = call.receive<LoginRequest>()
                    val email = req.email.trim().lowercase()
                    if (!call.limitarAuth(email)) return@post
                    val generico = "E-mail ou senha inválidos."
                    // Teto de 1024 antes do PBKDF2: senhas gigantes não
                    // chegam a custar CPU, e a resposta é o 401 genérico.
                    if (!Senhas.aceitaNoLogin(req.senha)) {
                        call.respond(HttpStatusCode.Unauthorized, ErroResposta(generico))
                        return@post
                    }
                    val usuario = Database.buscarUsuarioPorEmail(email)
                    if (usuario == null) {
                        call.respond(HttpStatusCode.Unauthorized, ErroResposta(generico))
                        return@post
                    }
                    val senhaHash = Database.buscarSenhaHash(usuario.id)
                    if (senhaHash == null || !Senhas.verificar(req.senha, senhaHash)) {
                        call.respond(HttpStatusCode.Unauthorized, ErroResposta(generico))
                        return@post
                    }
                    if (!usuario.emailVerificado) {
                        // Reenvia o código (respeitando o intervalo de 60s)
                        // e pede a confirmação do e-mail. Se o reenvio
                        // falhar, a mensagem não pode afirmar que o código
                        // foi enviado.
                        val codigoSalvo = Database.buscarCodigo(email)
                        var falhaEnvio = false
                        if (podeReenviarCodigo(codigoSalvo)) {
                            falhaEnvio = call.falhaEnvioCodigo(email, gerarEEnviarCodigo(email)) != null
                        }
                        call.respond(
                            HttpStatusCode.Forbidden,
                            ErroResposta(
                                if (falhaEnvio) {
                                    "Confirme seu e-mail. Não foi possível enviar o código agora — tente reenviar em alguns minutos."
                                } else {
                                    "Confirme seu e-mail com o código enviado."
                                }
                            )
                        )
                        return@post
                    }
                    val token = Database.criarSessao(usuario.id)
                    call.respond(HttpStatusCode.OK, SessaoResposta(token, usuario.publico()))
                }

                post("/reenviar-codigo") {
                    val req = call.receive<ReenviarRequest>()
                    val email = req.email.trim().lowercase()
                    if (!call.limitarAuth(email)) return@post
                    // Resposta genérica de propósito: não revelar se o e-mail existe.
                    val generico = "Se houver um cadastro pendente para este e-mail, um novo código foi enviado."
                    val usuario = Database.buscarUsuarioPorEmail(email)
                    if (usuario == null || usuario.emailVerificado) {
                        call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico))
                        return@post
                    }
                    // Dilema resolvido a favor de avisar a falha: a resposta
                    // genérica existe para não revelar se o e-mail tem
                    // cadastro pendente, mas quem chama esta rota já está na
                    // tela de verificação — que só é alcançada após um
                    // cadastro/login com conta pendente — e o próprio
                    // registrar já revela a pendência ("Você já tinha um
                    // cadastro pendente."). Avisar a falha, portanto, não
                    // revela nada novo; não avisar deixaria o usuário
                    // esperando um código que nunca chega.
                    //
                    // A mensagem de sucesso continua genérica de propósito:
                    // o 429 de intervalo e o 502 de falha só aparecem para
                    // quem já provou (via registrar/login) que o cadastro
                    // pendente existe.
                    val codigoSalvo = Database.buscarCodigo(email)
                    if (!podeReenviarCodigo(codigoSalvo)) {
                        call.respond(
                            HttpStatusCode.TooManyRequests,
                            ErroResposta("Aguarde 60 segundos antes de pedir outro código.")
                        )
                        return@post
                    }
                    if (call.falhaEnvioCodigo(email, gerarEEnviarCodigo(email)) != null) {
                        call.respond(HttpStatusCode.BadGateway, ErroResposta(FALHA_ENVIO_CODIGO_MSG))
                        return@post
                    }
                    call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico))
                }

                post("/logout") {
                    call.exigirAuth() ?: return@post
                    call.tokenBearer()?.let { Database.revogarSessao(it) }
                    call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = "Sessão encerrada."))
                }

                get("/eu") {
                    val usuarioId = call.exigirAuth() ?: return@get
                    val usuario = Database.buscarUsuarioPorId(usuarioId)
                    if (usuario == null) {
                        call.respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
                    } else {
                        call.respond(usuario.publico())
                    }
                }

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
                    val state = OAuthState.gerar()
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
                    if (code.isNullOrBlank() || !OAuthState.consumir(state)) {
                        call.respond(HttpStatusCode.BadRequest, ErroResposta("Sessão de login inválida ou expirada. Tente novamente."))
                        return@get
                    }
                    val clientId = env("GOOGLE_CLIENT_ID")!!
                    val clientSecret = env("GOOGLE_CLIENT_SECRET")!!
                    try {
                        val googleUser = GoogleOAuth.trocarCodigo(
                            clientId, clientSecret, code, "${baseUrl()}/api/auth/google/callback"
                        )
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
                    val state = OAuthState.gerar()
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
                    if (code.isNullOrBlank() || !OAuthState.consumir(state)) {
                        call.respond(HttpStatusCode.BadRequest, ErroResposta("Sessão de login inválida ou expirada. Tente novamente."))
                        return@post
                    }
                    try {
                        val clientId = env("APPLE_CLIENT_ID")!!
                        val clientSecret = AppleOAuth.gerarClientSecret(
                            env("APPLE_TEAM_ID")!!,
                            env("APPLE_KEY_ID")!!,
                            clientId,
                            env("APPLE_PRIVATE_KEY")!!
                        )
                        val idToken = AppleOAuth.trocarCodigo(
                            clientId, clientSecret, code, "${baseUrl()}/api/auth/apple/callback"
                        )
                        val appleUser = AppleOAuth.validarIdToken(idToken, clientId)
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
            }

            // ------------------------- Rotas protegidas -------------------------
            // Tudo abaixo exige sessão válida (Authorization: Bearer <token>)
            // e só enxerga os registros do próprio usuário.
            get("/resumo") {
                val usuarioId = call.exigirAuth() ?: return@get
                call.respond(Database.obterResumo(usuarioId))
            }

            get("/registros") {
                val usuarioId = call.exigirAuth() ?: return@get
                val query = call.request.queryParameters["q"] ?: ""
                val status = call.request.queryParameters["status"] ?: "Todos"
                val sort = call.request.queryParameters["sort"] ?: "recentes"
                val (paginacao, erroPaginacao) = Paginacao.parse(
                    call.request.queryParameters["page"],
                    call.request.queryParameters["limit"]
                )
                if (erroPaginacao != null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta(erroPaginacao))
                    return@get
                }
                call.respond(Database.listar(query, status, sort, paginacao, usuarioId))
            }

            post("/registros") {
                val usuarioId = call.exigirAuth() ?: return@post
                val input = call.receive<RegistroInput>()
                val erro = Validacao.validar(input)
                if (erro != null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta(erro))
                    return@post
                }
                val criado = Database.inserir(input, usuarioId)
                call.respond(HttpStatusCode.Created, criado)
            }

            put("/registros/{id}") {
                val usuarioId = call.exigirAuth() ?: return@put
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta("ID inválido."))
                    return@put
                }
                val input = call.receive<RegistroInput>()
                val erro = Validacao.validar(input)
                if (erro != null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta(erro))
                    return@put
                }
                val atualizado = Database.atualizar(id, input, usuarioId)
                if (atualizado == null) {
                    call.respond(HttpStatusCode.NotFound, ErroResposta("Registro não encontrado."))
                } else {
                    call.respond(atualizado)
                }
            }

            delete("/registros/{id}") {
                val usuarioId = call.exigirAuth() ?: return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta("ID inválido."))
                    return@delete
                }
                if (Database.excluir(id, usuarioId)) {
                    call.respond(HttpStatusCode.OK, mapOf("ok" to true))
                } else {
                    call.respond(HttpStatusCode.NotFound, ErroResposta("Registro não encontrado."))
                }
            }

            get("/exportar-csv") {
                val usuarioId = call.exigirAuth() ?: return@get
                val bytes = Database.exportarCsvBytes(usuarioId)
                val filename = "clientes-vendas-${LocalDate.now()}.csv"
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, filename).toString()
                )
                call.respondBytes(bytes, ContentType.Text.CSV.withCharset(Charsets.UTF_8))
            }

            /**
             * Exporta os registros do usuário para Excel (.xlsx) de verdade,
             * com as mesmas colunas da exportação CSV — ver
             * [Database.exportarXlsxBytes] e [XlsxUtils.gerarPlanilha].
             */
            get("/exportar-xlsx") {
                val usuarioId = call.exigirAuth() ?: return@get
                val bytes = Database.exportarXlsxBytes(usuarioId)
                val filename = "clientes-vendas-${LocalDate.now()}.xlsx"
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, filename).toString()
                )
                call.respondBytes(
                    bytes,
                    ContentType("application", "vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                )
            }

            /**
             * Prévia da importação: analisa o arquivo como a importação
             * faria (mesmo parser, mesma detecção de delimitador, mesma
             * validação), mas NÃO importa nada. Devolve o delimitador
             * detectado, as colunas, as primeiras linhas e as contagens —
             * o frontend mostra essa tabela antes de o usuário confirmar.
             * Mesmos limites da importação: 2 MB e 5000 linhas de dados.
             */
            post("/importar-csv/preview") {
                val usuarioId = call.exigirAuth() ?: return@post
                val arquivo = call.receberArquivoImportacao() ?: return@post
                try {
                    val previa = Database.preverImportacaoCsvBytes(arquivo, usuarioId)
                    call.respond(previa)
                } catch (e: Database.CsvImportInvalido) {
                    val status = if (e.httpStatus == 413) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
                    call.respond(status, ErroResposta(e.message ?: "Arquivo CSV inválido."))
                }
            }

            /**
             * Importa registros de um CSV. Recebe o arquivo via
             * multipart/form-data, campo `arquivo`. Limites de segurança:
             * 2 MB e 5000 linhas de dados. O delimitador é detectado
             * automaticamente (`,`, `;`, tab ou `|`); o formato da
             * exportação (`;`) continua funcionando como antes. As linhas
             * válidas são importadas e as inválidas são reportadas com o
             * número da linha e o motivo — ver [Database.importarCsvBytes].
             */
            post("/importar-csv") {
                val usuarioId = call.exigirAuth() ?: return@post
                val arquivo = call.receberArquivoImportacao() ?: return@post
                try {
                    val resultado = Database.importarCsvBytes(arquivo, usuarioId)
                    call.respond(resultado)
                } catch (e: Database.CsvImportInvalido) {
                    val status = if (e.httpStatus == 413) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
                    call.respond(status, ErroResposta(e.message ?: "Arquivo CSV inválido."))
                }
            }
        }
    }
}

private fun appleConfigurado(): Boolean =
    env("APPLE_CLIENT_ID") != null && env("APPLE_TEAM_ID") != null &&
        env("APPLE_KEY_ID") != null && env("APPLE_PRIVATE_KEY") != null
