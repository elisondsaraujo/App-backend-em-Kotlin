package com.vendaflow

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.time.LocalDate

/**
 * Rotas do OneDrive (Microsoft Graph) (extraido de Application.kt,
 * item 39 da auditoria): status, desconectar, exportar, listar,
 * previa e importar. A renovacao do refresh e seriada por usuario
 * (ver [obterAccessTokenMicrosoft]).
 */

fun Route.rotasMicrosoft() {
    // ------------------------- OneDrive (Microsoft Graph) -------------------------
    // Conexão de arquivos do usuário logado (não é login). Sem
    // conexão, 401 pedindo para conectar; refresh expirado, 401
    // pedindo reconexão (e a conexão morta é apagada); falha no
    // Graph, 502.
    get("/microsoft/status") {
        val usuarioId = call.exigirAuth() ?: return@get
        val conexao = Database.buscarConexaoMicrosoft(usuarioId)
        call.respond(
            MicrosoftStatusResposta(
                conectado = conexao != null,
                emailMicrosoft = conexao?.emailMicrosoft?.takeIf { it.isNotBlank() }
            )
        )
    }

    post("/microsoft/desconectar") {
        val usuarioId = call.exigirAuth() ?: return@post
        Database.removerConexaoMicrosoft(usuarioId)
        call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = "OneDrive desconectado."))
    }

    /**
     * Exporta os registros do usuário para o OneDrive como .xlsx
     * (o mesmo arquivo de GET /api/exportar-xlsx), na pasta
     * `Vendi` com o nome `registros-AAAA-MM-DD.xlsx`. Se já
     * existir um arquivo com o mesmo nome, é substituído.
     * Responde `{nome, webUrl, tamanho}`.
     */
    post("/exportar-onedrive") {
        val usuarioId = call.exigirAuth() ?: return@post
        val accessToken = call.accessTokenOneDrive(usuarioId) ?: return@post
        try {
            val bytes = Database.exportarXlsxBytes(usuarioId)
            val nome = "registros-${LocalDate.now()}.xlsx"
            val resultado = emIO {
                OneDrive.enviarArquivo(
                    accessToken,
                    nome,
                    bytes,
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                )
            }
            call.respond(
                ExportarOneDriveResposta(
                    nome = resultado.nome,
                    webUrl = resultado.webUrl,
                    tamanho = resultado.tamanho
                )
            )
        } catch (e: OneDrive.ErroOneDrive) {
            call.application.environment.log.warn("Falha ao exportar para o OneDrive: ${e.message}")
            call.respond(
                HttpStatusCode.BadGateway,
                ErroResposta("Não foi possível enviar o arquivo para o OneDrive. Tente novamente.")
            )
        }
    }

    /**
     * Lista os arquivos do OneDrive para o seletor de importação:
     * pastas e arquivos `.xlsx`/`.csv` da raiz (ou da pasta
     * `?pasta=<id>`), ou busca por nome (`?q=...`). Devolve
     * `[{id, nome, tamanho, pasta, modificadoEm, webUrl}]`.
     */
    get("/onedrive/arquivos") {
        val usuarioId = call.exigirAuth() ?: return@get
        val accessToken = call.accessTokenOneDrive(usuarioId) ?: return@get
        try {
            val arquivos = emIO {
                OneDrive.listarArquivos(
                    accessToken,
                    pastaId = call.request.queryParameters["pasta"],
                    busca = call.request.queryParameters["q"]
                )
            }
            call.respond(
                arquivos.map {
                    ArquivoOneDriveResposta(
                        it.id, it.nome, it.tamanho, it.pasta, it.modificadoEm, it.webUrl
                    )
                }
            )
        } catch (e: OneDrive.ErroOneDrive) {
            // Pasta inexistente (o id veio do seletor): erro do
            // cliente, não falha do servidor.
            if (e.status == 404) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Pasta não encontrada no OneDrive."))
                return@get
            }
            call.application.environment.log.warn("Falha ao listar o OneDrive: ${e.message}")
            call.respond(
                HttpStatusCode.BadGateway,
                ErroResposta("Não foi possível listar os arquivos do OneDrive. Tente novamente.")
            )
        }
    }

    /**
     * Prévia da importação de um arquivo do OneDrive: baixa o
     * arquivo (teto de 2 MB) e analisa como a importação faria
     * (mesma validação do CSV / do .xlsx), sem importar nada.
     * O corpo é `{itemId, nome}`; a resposta é a mesma da prévia
     * de CSV, com `formato`, `nomeArquivo` e `itemId`.
     */
    post("/onedrive/preview") {
        val usuarioId = call.exigirAuth() ?: return@post
        val req = call.receive<ImportarOneDriveRequest>()
        val formato = formatoArquivoOneDrive(req.nome)
        if (req.itemId.isBlank() || formato == null) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErroResposta("Escolha um arquivo .xlsx ou .csv do OneDrive.")
            )
            return@post
        }
        val accessToken = call.accessTokenOneDrive(usuarioId) ?: return@post
        try {
            val bytes = emIO { OneDrive.baixarArquivo(accessToken, req.itemId) }
            val previa = when (formato) {
                FormatoOneDrive.CSV -> Database.preverImportacaoCsvBytes(bytes, usuarioId)
                    .copy(nomeArquivo = req.nome, itemId = req.itemId)
                FormatoOneDrive.XLSX -> Database.preverImportacaoXlsxBytes(bytes, usuarioId, req.nome, req.itemId)
            }
            call.respond(previa)
        } catch (e: OneDrive.ArquivoGrandeDemais) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                ErroResposta(e.message ?: "O arquivo é muito grande (máximo 2 MB).")
            )
        } catch (e: Database.CsvImportInvalido) {
            val status = if (e.httpStatus == 413) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
            call.respond(status, ErroResposta(e.message ?: "Arquivo inválido."))
        } catch (e: OneDrive.ErroOneDrive) {
            call.application.environment.log.warn("Falha ao baixar do OneDrive: ${e.message}")
            call.respond(
                HttpStatusCode.BadGateway,
                ErroResposta("Não foi possível baixar o arquivo do OneDrive. Tente novamente.")
            )
        }
    }

    /**
     * Importa os registros de um arquivo do OneDrive: baixa o
     * arquivo (teto de 2 MB) e importa com o mesmo pipeline da
     * importação de CSV / .xlsx (mesma validação, mesmas regras
     * de duplicata, mesma transação). O corpo é `{itemId, nome}`.
     */
    post("/importar-onedrive") {
        val usuarioId = call.exigirAuth() ?: return@post
        val req = call.receive<ImportarOneDriveRequest>()
        val formato = formatoArquivoOneDrive(req.nome)
        if (req.itemId.isBlank() || formato == null) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErroResposta("Escolha um arquivo .xlsx ou .csv do OneDrive.")
            )
            return@post
        }
        val accessToken = call.accessTokenOneDrive(usuarioId) ?: return@post
        try {
            val bytes = emIO { OneDrive.baixarArquivo(accessToken, req.itemId) }
            val resultado = when (formato) {
                FormatoOneDrive.CSV -> Database.importarCsvBytes(bytes, usuarioId)
                FormatoOneDrive.XLSX -> Database.importarXlsxBytes(bytes, usuarioId)
            }
            call.respond(resultado)
        } catch (e: OneDrive.ArquivoGrandeDemais) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                ErroResposta(e.message ?: "O arquivo é muito grande (máximo 2 MB).")
            )
        } catch (e: Database.CsvImportInvalido) {
            val status = if (e.httpStatus == 413) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
            call.respond(status, ErroResposta(e.message ?: "Arquivo inválido."))
        } catch (e: OneDrive.ErroOneDrive) {
            call.application.environment.log.warn("Falha ao baixar do OneDrive: ${e.message}")
            call.respond(
                HttpStatusCode.BadGateway,
                ErroResposta("Não foi possível baixar o arquivo do OneDrive. Tente novamente.")
            )
        }
    }
}

/**
 * A renovação do refresh precisa ser atômica: sem o lock, duas
 * requisições concorrentes renovariam com o MESMO refresh — a segunda
 * receberia invalid_grant (o token já foi rotacionado) e a conexão
 * seria apagada como "expirada", mesmo tendo acabado de ser usada
 * (duplo clique, duas abas).
 *
 * Item 25: o lock é POR USUÁRIO ([TravasPorUsuario]), não global — a
 * renovação do refresh de um usuário não bloqueia a de outro nem as
 * demais rotas (o lock global antigo segurava ainda um HTTP dentro).
 * A renovação do MESMO usuário continua serializada, e a conexão é
 * lida do banco DENTRO do lock, como antes: quem espera o lock relê
 * o refresh já rotacionado, em vez de renovar com o instantâneo antigo
 * (que a Microsoft já invalidou). As entradas sem uso são removidas
 * do mapa (ver TravasPorUsuario) para ele não crescer sem fim.
 */
private val travasRefreshMicrosoft = TravasPorUsuario()

/** Configuração do OneDrive removida depois da conexão (ou nunca definida). */
private class MicrosoftNaoConfigurado :
    RuntimeException("OneDrive não configurado. Defina MICROSOFT_CLIENT_ID, MICROSOFT_CLIENT_SECRET e MICROSOFT_TOKEN_KEY (ver README).")

/**
 * Troca o refresh token guardado pela conexão do usuário por um access
 * token novo. Devolve null quando não há conexão. O refresh rotaciona a
 * cada uso e o novo é salvo criptografado.
 *
 * A conexão é lida do banco DENTRO do lock: quem espera o lock relê o
 * refresh já rotacionado, em vez de renovar com o instantâneo antigo
 * (que a Microsoft já invalidou). Lança [MicrosoftOAuth.TokenExpirado]
 * quando o refresh morreu (90 dias sem uso, senha trocada, acesso
 * revogado ou chave trocada), [MicrosoftNaoConfigurado] quando as
 * variáveis sumiram e [OneDrive.ErroOneDrive] quando a renovação falha
 * por rede ou erro do provedor.
 */
private suspend fun obterAccessTokenMicrosoft(usuarioId: Long): String? {
    return travasRefreshMicrosoft.comTrava(usuarioId) {
        val conexao = Database.buscarConexaoMicrosoft(usuarioId) ?: return@comTrava null
        val clientId = env("MICROSOFT_CLIENT_ID") ?: throw MicrosoftNaoConfigurado()
        val clientSecret = env("MICROSOFT_CLIENT_SECRET") ?: throw MicrosoftNaoConfigurado()
        val chave = env("MICROSOFT_TOKEN_KEY") ?: throw MicrosoftNaoConfigurado()
        val refresh = try {
            Criptografia.descriptografar(conexao.refreshTokenCriptografado, chave)
        } catch (e: IllegalArgumentException) {
            // Chave trocada ou dado inválido: a conexão não serve mais.
            throw MicrosoftOAuth.TokenExpirado()
        }
        // Item 24: a renovação é HTTPS bloqueante e roda no IO — sem
        // prender a thread que segura o lock (o Mutex é suspenso, não
        // bloqueia thread; o HTTP dentro dele roda no pool de IO).
        val tokens = try {
            emIO { MicrosoftOAuth.renovarRefreshToken(clientId, clientSecret, refresh) }
        } catch (e: MicrosoftOAuth.TokenExpirado) {
            throw e
        } catch (e: RuntimeException) {
            throw OneDrive.ErroOneDrive(502, "Não foi possível renovar a conexão com o OneDrive: ${e.message}")
        }
        val novoRefresh = tokens.refreshToken ?: refresh
        Database.atualizarRefreshMicrosoft(
            usuarioId,
            Criptografia.criptografar(novoRefresh, chave),
            System.currentTimeMillis() + tokens.expiraEmSegundos * 1000
        )
        tokens.accessToken
    }
}

/**
 * Resolve o access token do OneDrive do usuário: exige a conexão e
 * renova o refresh. Responde o erro e retorna null quando não há
 * conexão (401), o refresh morreu (401 + apaga a conexão morta), a
 * renovação falhou por rede/provedor (502) ou a configuração sumiu
 * (501) — nunca 500 genérico.
 */
private suspend fun ApplicationCall.accessTokenOneDrive(usuarioId: Long): String? {
    return try {
        obterAccessTokenMicrosoft(usuarioId) ?: run {
            respond(HttpStatusCode.Unauthorized, ErroResposta("Conecte o OneDrive para continuar."))
            null
        }
    } catch (e: MicrosoftOAuth.TokenExpirado) {
        Database.removerConexaoMicrosoft(usuarioId)
        respond(
            HttpStatusCode.Unauthorized,
            ErroResposta("A conexão com o OneDrive expirou. Conecte o OneDrive novamente.")
        )
        null
    } catch (e: MicrosoftNaoConfigurado) {
        respond(HttpStatusCode.NotImplemented, ErroResposta(e.message ?: "OneDrive não configurado."))
        null
    } catch (e: OneDrive.ErroOneDrive) {
        application.environment.log.warn("Falha ao renovar a conexão com o OneDrive: ${e.message}")
        respond(
            HttpStatusCode.BadGateway,
            ErroResposta("Não foi possível renovar a conexão com o OneDrive. Tente novamente.")
        )
        null
    }
}

/** Formato de um arquivo do OneDrive pelo nome (para escolher o pipeline de importação). */
private enum class FormatoOneDrive { CSV, XLSX }

private fun formatoArquivoOneDrive(nome: String): FormatoOneDrive? = when {
    nome.lowercase().endsWith(".csv") -> FormatoOneDrive.CSV
    nome.lowercase().endsWith(".xlsx") -> FormatoOneDrive.XLSX
    else -> null
}
