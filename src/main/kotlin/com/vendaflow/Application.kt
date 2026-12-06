package com.vendaflow

import io.ktor.http.*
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.system.exitProcess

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
data class EsqueciSenhaRequest(val email: String)

@Serializable
data class RedefinirSenhaRequest(val email: String, val codigo: String, val novaSenha: String)

@Serializable
data class TrocarSenhaRequest(val senhaAtual: String, val novaSenha: String)

/**
 * Corpo de DELETE /api/auth/conta (item 36): conta de e-mail+senha
 * confirma com a senha atual; conta OAuth (sem senha) confirma com a
 * palavra EXCLUIR. Os dois campos são opcionais no JSON — a rota usa
 * o que vale para o provider da conta.
 */
@Serializable
data class ExcluirContaRequest(val senha: String? = null, val confirmacao: String? = null)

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
data class AuthConfig(val google: Boolean, val apple: Boolean, val email: Boolean, val microsoft: Boolean)

/** Resposta de registrar/reenviar (o kotlinx-serialization não aceita
 *  Map com valores de tipos diferentes). */
@Serializable
data class MensagemResposta(val ok: Boolean, val mensagem: String, val emailEnviado: Boolean = false)

/** Resposta de GET /api/microsoft/status. */
@Serializable
data class MicrosoftStatusResposta(val conectado: Boolean, val emailMicrosoft: String? = null)

/** Resposta de GET /api/auth/microsoft: a URL de autorização da Microsoft. */
@Serializable
data class UrlAutorizacaoResposta(val url: String)

/** Resposta de POST /api/exportar-onedrive. */
@Serializable
data class ExportarOneDriveResposta(val nome: String, val webUrl: String?, val tamanho: Long?)

/** Um arquivo ou pasta do OneDrive (GET /api/onedrive/arquivos). */
@Serializable
data class ArquivoOneDriveResposta(
    val id: String,
    val nome: String,
    val tamanho: Long?,
    val pasta: Boolean,
    val modificadoEm: String?,
    val webUrl: String?
)

/** Corpo de POST /api/onedrive/preview e POST /api/importar-onedrive. */
@Serializable
data class ImportarOneDriveRequest(val itemId: String, val nome: String = "")

fun main() {
    // Item 32 — fail-fast de produção ANTES de abrir o banco: sem
    // APP_BASE_URL, o OAuth aponta para localhost e o login com
    // Google/Apple quebra em silêncio (ver [erroConfigProducao]).
    val emProducao = ehProducao(System.getenv("RAILWAY_ENVIRONMENT"))
    erroConfigProducao(env("APP_BASE_URL"), emProducao)?.let { mensagem ->
        Log.erro(mensagem)
        exitProcess(1)
    }
    Database.init()

    // Item 32 — aviso visível do remetente padrão do Resend (não é
    // fail-fast: a produção atual funciona com ele — ver [EnvioEmail]).
    if (EnvioEmail.usaRemetentePadrao()) Log.aviso(EnvioEmail.avisoRemetentePadrao())

    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureApp()
    }.start(wait = true)
}

internal fun env(nome: String): String? = System.getenv(nome)?.takeIf { it.isNotBlank() }

/**
 * Item 32 — critério de "produção" para o fail-fast de [APP_BASE_URL]:
 * o Railway injeta `RAILWAY_ENVIRONMENT` (ex.: `production`) em todo
 * deploy. Dev local não tem essa variável — lá, a falta de
 * `APP_BASE_URL` só cai no `http://localhost:$PORT`, que é o certo.
 * Um ambiente de preview/staging no Railway também falha aqui, de
 * propósito: o OAuth apontando para localhost estaria igualmente
 * quebrado lá. Função pura para ser testável sem mexer no ambiente.
 */
fun ehProducao(railwayEnvironment: String?): Boolean =
    !railwayEnvironment.isNullOrBlank()

/**
 * Item 32 — mensagem de falha quando o app roda em produção sem
 * `APP_BASE_URL`, ou null quando está tudo certo. Sem a base pública, o
 * `redirect_uri` do Google/Apple vira `http://localhost:$PORT/...` — o
 * provedor rejeita a URI (não está na lista de autorizadas) e o login
 * OAuth morre sem nenhum erro no log do app. Falar alto na inicialização
 * é melhor que descobrir pelo usuário. Em dev, null: localhost é o
 * comportamento certo lá.
 */
fun erroConfigProducao(appBaseUrl: String?, emProducao: Boolean): String? {
    if (!emProducao || !appBaseUrl.isNullOrBlank()) return null
    return "ERRO: APP_BASE_URL não definida em produção (RAILWAY_ENVIRONMENT presente). " +
        "Sem ela, o login com Google/Apple aponta para http://localhost e não funciona. " +
        "Defina APP_BASE_URL com a URL pública do app nas variáveis do Railway " +
        "(ex.: https://app-backend-em-kotlin-production.up.railway.app)."
}

/** Base pública do app (para as URIs de redirecionamento do OAuth). */
internal fun baseUrl(): String {
    val configurada = env("APP_BASE_URL")
    if (configurada != null) return configurada.trimEnd('/')
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    return "http://localhost:$port"
}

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

internal fun ApplicationCall.tokenBearer(): String? =
    tokenDeAuthorization(request.headers[HttpHeaders.Authorization])

/**
 * Guarda das rotas protegidas: valida o `Authorization: Bearer <token>`.
 * Responde 401 e retorna null quando não há sessão válida.
 */
internal suspend fun ApplicationCall.exigirAuth(): Long? {
    val token = tokenBearer()
    val sessao = token?.let { Database.buscarSessao(it) }
    if (sessao == null) {
        respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
        return null
    }
    return sessao.usuarioId
}

/**
 * Item 24 — trabalho bloqueante fora do event loop.
 *
 * O Ktor/Netty atende as requisições em poucas threads de evento: um
 * PBKDF2 (~250–400 ms), uma consulta DNS de MX (até ~6 s com retries),
 * um envio de e-mail ou uma chamada HTTPS ao Google/Apple/Microsoft/
 * Graph (até 15–30 s de timeout) prendia uma delas e atrasava TODAS
 * as outras requisições — inclusive o /health. Esses trabalhos rodam
 * em [Dispatchers.IO], que tem um pool próprio para bloqueio, e o
 * handler só retoma quando terminam. Semântica inalterada: mesmos
 * timeouts, tentativas e resultados.
 *
 * Públicas (não `internal`) para os testes poderem exercitá-las: o
 * script de teste compila main e teste separadamente, sem friend path.
 *
 * NÃO foi movido: o acesso ao SQLite (Database), que é local e
 * custa ~2 ms por escrita (média de 100 inserts: 2065 µs, medido na
 * fase 4 — ver o comentário de withConnection em Database.kt); mover
 * cada consulta seria churn em todas as rotas sem ganho. O
 * `Thread.sleep` do retry 429 do Graph virou `delay` em
 * OneDrive.comRetry429 (a função é suspensa e a espera não prende
 * thread nenhuma).
 */
suspend fun <T> emIO(bloco: suspend () -> T): T =
    withContext(Dispatchers.IO) { bloco() }

/** Hash PBKDF2 no dispatcher IO (item 24). */
suspend fun hashSenhaEmIO(senha: String): String = emIO { Senhas.hash(senha) }

/** Verificação PBKDF2 no dispatcher IO (item 24). */
suspend fun verificarSenhaEmIO(senha: String, hash: String): Boolean =
    emIO { Senhas.verificar(senha, hash) }

/** Hash falso de equalização de tempo no dispatcher IO (item 24). */
suspend fun hashFalsoEmIO(senha: String) = emIO { Senhas.hashFalso(senha) }

/** Consulta DNS de MX no dispatcher IO (item 24). */
suspend fun verificarDominioEmIO(email: String): EmailUtil.DominioStatus =
    emIO { EmailUtil.verificarDominio(email) }

/**
 * JSON das respostas da API (item 41 da auditoria).
 *
 * `prettyPrint = false`: o JSON pretty-printed anterior custava bytes
 * em TODA resposta sem nenhum uso — nenhum cliente precisa dele (o
 * frontend faz `response.json()`). Não há flag de dev para manter o
 * `true` em desenvolvimento, então é `false` sempre. Pública (não
 * `internal`) para os testes poderem exercitá-la: o script de teste
 * compila main e teste separadamente, sem friend path.
 */
val jsonResposta = Json {
    prettyPrint = false
    ignoreUnknownKeys = true
}

fun Application.configureApp() {
    install(ContentNegotiation) {
        json(jsonResposta)
    }

    // Item 35 — headers de segurança em TODAS as respostas (incluindo
    // o index.html estático e as rotas /api/*): o interceptor roda na
    // fase Call, antes do roteamento, então cobre também os erros do
    // StatusPages e os redirects do OAuth. Ver CabecalhosSeguranca.kt
    // para o conteúdo de cada header e a justificativa da CSP.
    intercept(ApplicationCallPipeline.Call) {
        cabecalhosSeguranca().forEach { (nome, valor) ->
            call.response.headers.append(nome, valor)
        }
        proceed()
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
        /**
         * Item 31 — o /health agora checa o banco (`SELECT 1`): 200 só
         * quando o banco responde; 503 `{"status": "unavailable"}` quando
         * não responde, sem vazar o motivo. O Railway usa este caminho
         * como healthcheck do deploy (`healthcheckPath` no railway.json)
         * e o Dockerfile tem o HEALTHCHECK apontando para cá. Sem
         * autenticação, como um healthcheck pede.
         */
        get("/health") {
            if (Database.ping()) call.respond(mapOf("status" to "ok"))
            else call.respond(
                HttpStatusCode.ServiceUnavailable,
                mapOf("status" to "unavailable")
            )
        }
        staticResources("/", "static")

        route("/api") {
            rotasAuthEmail()
            rotasAuthOAuth()
            rotasRegistros()
            rotasImportacao()
            rotasMicrosoft()
        }
    }
}

internal fun appleConfigurado(): Boolean =
    env("APPLE_CLIENT_ID") != null && env("APPLE_TEAM_ID") != null &&
        env("APPLE_KEY_ID") != null && env("APPLE_PRIVATE_KEY") != null

/** OneDrive configurado: client id + secret + chave do refresh token. */
internal fun microsoftConfigurado(): Boolean =
    env("MICROSOFT_CLIENT_ID") != null && env("MICROSOFT_CLIENT_SECRET") != null &&
        env("MICROSOFT_TOKEN_KEY") != null

internal fun microsoftRedirectUri(): String = "${baseUrl()}/api/auth/microsoft/callback"
