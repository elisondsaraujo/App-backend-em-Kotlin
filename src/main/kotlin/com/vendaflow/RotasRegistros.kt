package com.vendaflow

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.time.LocalDate

/**
 * Rotas protegidas de registros (extraido de Application.kt,
 * item 39 da auditoria): resumo, CRUD de /registros e as
 * exportacoes CSV e .xlsx. Tudo exige sessao valida e so enxerga
 * os registros do proprio usuario.
 */

fun Route.rotasRegistros() {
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
        // Item 22: a resposta é `{ registros, total, page, limit }`
        // — o total filtrado decide se há próxima página.
        // (`paginacao` é não-nula aqui: `parse` só devolve null
        // junto com erro, e o erro já retornou acima.)
        call.respond(Database.listarPagina(query, status, sort, paginacao!!, usuarioId))
    }

    post("/registros") {
        val usuarioId = call.exigirAuth() ?: return@post
        val input = call.receive<RegistroInput>()
        val erro = Validacao.validar(input)
        if (erro != null) {
            call.respond(HttpStatusCode.BadRequest, ErroResposta(erro))
            return@post
        }
        try {
            val criado = Database.inserir(input, usuarioId)
            call.respond(HttpStatusCode.Created, criado)
        } catch (e: Database.EmailDuplicadoException) {
            // Item 19: e-mail já cadastrado para este usuário.
            call.respond(HttpStatusCode.Conflict, ErroResposta("E-mail já cadastrado."))
        }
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
        try {
            val atualizado = Database.atualizar(id, input, usuarioId)
            if (atualizado == null) {
                call.respond(HttpStatusCode.NotFound, ErroResposta("Registro não encontrado."))
            } else {
                call.respond(atualizado)
            }
        } catch (e: Database.EmailDuplicadoException) {
            // Item 19: e-mail já cadastrado para este usuário.
            call.respond(HttpStatusCode.Conflict, ErroResposta("E-mail já cadastrado."))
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
}
