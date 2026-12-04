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
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.LocalDate

@Serializable
data class ErroResposta(val erro: String)

fun main() {
    Database.init()

    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        configureApp()
    }.start(wait = true)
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
            get("/resumo") {
                call.respond(Database.obterResumo())
            }

            get("/registros") {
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
                call.respond(Database.listar(query, status, sort, paginacao))
            }

            post("/registros") {
                val input = call.receive<RegistroInput>()
                val erro = Validacao.validar(input)
                if (erro != null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta(erro))
                    return@post
                }
                val criado = Database.inserir(input)
                call.respond(HttpStatusCode.Created, criado)
            }

            put("/registros/{id}") {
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
                val atualizado = Database.atualizar(id, input)
                if (atualizado == null) {
                    call.respond(HttpStatusCode.NotFound, ErroResposta("Registro não encontrado."))
                } else {
                    call.respond(atualizado)
                }
            }

            delete("/registros/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                if (id == null) {
                    call.respond(HttpStatusCode.BadRequest, ErroResposta("ID inválido."))
                    return@delete
                }
                if (Database.excluir(id)) {
                    call.respond(HttpStatusCode.OK, mapOf("ok" to true))
                } else {
                    call.respond(HttpStatusCode.NotFound, ErroResposta("Registro não encontrado."))
                }
            }

            get("/exportar-csv") {
                val bytes = Database.exportarCsvBytes()
                val filename = "clientes-vendas-${LocalDate.now()}.csv"
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, filename).toString()
                )
                call.respondBytes(bytes, ContentType.Text.CSV.withCharset(Charsets.UTF_8))
            }

            post("/restaurar-exemplos") {
                // APAGA todos os registros e recria os exemplos. Sem ADMIN_TOKEN
                // configurado, o comportamento antigo é mantido (qualquer um
                // pode chamar), mas um warning é registrado. Com ADMIN_TOKEN,
                // só quem enviar o header X-Admin-Token correto pode chamar;
                // sem token -> 401, token errado -> 403, e nada é apagado.
                // O frontend (botão "Restaurar Dados Exemplo") chama sem
                // token, então com ADMIN_TOKEN configurado ele passa a
                // receber 401/403 e mostrar a mensagem de erro — ver README.
                val adminToken = System.getenv("ADMIN_TOKEN")?.takeIf { it.isNotBlank() }
                if (adminToken != null) {
                    val fornecido = call.request.header("X-Admin-Token")
                    if (fornecido == null) {
                        call.respond(
                            HttpStatusCode.Unauthorized,
                            ErroResposta("Autenticação necessária para restaurar os exemplos.")
                        )
                        return@post
                    }
                    if (fornecido != adminToken) {
                        call.respond(
                            HttpStatusCode.Forbidden,
                            ErroResposta("Token de administrador inválido.")
                        )
                        return@post
                    }
                } else {
                    call.application.environment.log.warn(
                        "ADMIN_TOKEN não configurado: POST /api/restaurar-exemplos está desprotegido e apaga todos os registros."
                    )
                }
                Database.restaurarExemplos()
                call.respond(HttpStatusCode.OK, mapOf("ok" to true))
            }
        }
    }
}
