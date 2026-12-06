package com.vendaflow

import io.ktor.http.*
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Rotas de importacao de CSV (extraido de Application.kt, item 39
 * da auditoria): previa e importacao, com o teto de 2 MB aplicado
 * DURANTE a leitura do stream (ver [lerStreamComLimite]).
 */

/**
 * Teto de upload da importação (2 MB), aplicado DURANTE a leitura do
 * stream (item 3 da auditoria) — ver [lerStreamComLimite]. O mesmo teto
 * vale para o download do OneDrive ([OneDrive.MAX_DOWNLOAD_BYTES]) e para
 * a abertura do .xlsx ([XlsxUtils.MAX_BYTES_ENTRADA]).
 */
const val MAX_ARQUIVO_IMPORTACAO_BYTES = 2 * 1024 * 1024

/** Bloco de leitura do upload (8 KiB): o teto é checado a cada bloco. */
private const val BLOCO_LEITURA_UPLOAD_BYTES = 8192

/**
 * O upload passou do teto durante o streaming — a rota responde 413.
 * (Não é [Database.CsvImportInvalido]: o arquivo ainda estava sendo
 * lido quando o teto estourou.)
 */
class ArquivoImportacaoGrandeDemais :
    RuntimeException("O arquivo é muito grande (máximo 2 MB).")

/**
 * Lê um stream em blocos de 8 KiB e aborta com
 * [ArquivoImportacaoGrandeDemais] assim que o acumulado passa de
 * [limiteBytes] — sem guardar o arquivo inteiro em memória e sem ler o
 * resto do stream. No máximo `limite + 8 KiB` chegam a ser lidos.
 *
 * O ramo antigo lia a parte inteira com `toByteArray()` e só depois
 * comparava com 2 MB: o Ktor não limita partes multipart por padrão
 * (ver o teste de confirmação em SegurancaFase1Test), então um arquivo
 * de 100 MB era consumido inteiro na memória antes do 413.
 */
fun lerStreamComLimite(
    stream: InputStream,
    limiteBytes: Long = MAX_ARQUIVO_IMPORTACAO_BYTES.toLong()
): ByteArray {
    val saida = ByteArrayOutputStream()
    val buffer = ByteArray(BLOCO_LEITURA_UPLOAD_BYTES)
    var total = 0L
    while (true) {
        val lidos = stream.read(buffer)
        if (lidos < 0) break
        total += lidos
        if (total > limiteBytes) throw ArquivoImportacaoGrandeDemais()
        saida.write(buffer, 0, lidos)
    }
    return saida.toByteArray()
}

/**
 * Lê o arquivo de importação do multipart (campo `arquivo`), com o limite
 * de 2 MB aplicado DURANTE o streaming (ver [lerStreamComLimite]).
 * Devolve null quando não há arquivo válido — nesse caso a resposta de
 * erro já foi enviada. Usado pela importação e pela prévia, para não
 * duplicar a leitura do multipart.
 */
private suspend fun ApplicationCall.receberArquivoImportacao(): ByteArray? {
    val arquivo = try {
        val multipart = receiveMultipart()
        var bytes: ByteArray? = null
        multipart.forEachPart { parte ->
            try {
                if (parte is PartData.FileItem && parte.name == "arquivo") {
                    bytes = lerStreamComLimite(parte.provider().toInputStream())
                }
            } finally {
                parte.release()
            }
        }
        bytes
    } catch (e: ArquivoImportacaoGrandeDemais) {
        respond(HttpStatusCode.PayloadTooLarge, ErroResposta("O arquivo é muito grande (máximo 2 MB)."))
        return null
    } catch (e: Exception) {
        application.environment.log.warn("Importação CSV: multipart inválido", e)
        respond(HttpStatusCode.BadRequest, ErroResposta("Envie um arquivo CSV no campo \"arquivo\"."))
        return null
    }
    if (arquivo == null || arquivo.isEmpty()) {
        respond(HttpStatusCode.BadRequest, ErroResposta("Selecione um arquivo CSV para importar."))
        return null
    }
    return arquivo
}

fun Route.rotasImportacao() {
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
