package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente HTTP único do app (item 40b da auditoria).
 *
 * Antes havia três clientes diferentes fazendo a mesma coisa com
 * `HttpURLConnection`: o [HttpJson] (Google/Apple/Microsoft), o
 * `ExecutorHttpReal` do OneDrive e o POST direto do Resend em
 * [EnvioEmail]. Os três agora passam por este executor — uma só
 * implementação de socket, timeouts, leitura com limite e fechamento
 * de stream.
 *
 * - [ExecutorHttp] é a chamada crua injetável (os testes do OneDrive
 *   passam um executor falso; o servidor real usa [ExecutorHttpReal]).
 * - [HttpJson] é a camada JSON sobre ele (Google/Apple/Microsoft).
 * - [EnvioEmail] usa o executor direto para o POST do Resend.
 *
 * O executor cru NÃO converte falha de rede em erro de domínio: a
 * `IOException` (DNS, SSL, timeout) passa direto e quem chama decide
 * o que ela vira — o OneDrive converte para `ErroOneDrive` 502 no seu
 * `ExecutorHttpReal` (ver OneDrive.kt) e o Resend vira `Falha` em
 * [EnvioEmail]. O [LimiteRespostaExcedido] é o mesmo princípio para o
 * teto de bytes: o OneDrive o converte para `ArquivoGrandeDemais`.
 *
 * Timeouts: 15 s para conectar e 30 s para ler (os do OneDrive). O
 * [HttpJson] usava 15 s de leitura antes — agora espera até 30 s: só
 * uma tolerância maior, nenhuma chamada que funcionava passa a falhar.
 * Redirects NÃO são seguidos automaticamente (como no OneDrive): o
 * download do Graph segue o 302 manualmente, sem o `Authorization`.
 */
data class RespostaHttp(
    val status: Int,
    val cabecalhos: Map<String, List<String>>,
    val corpo: ByteArray
)

/** Uma chamada HTTP crua. Injetável para testes (padrão: [ExecutorHttpReal]). */
fun interface ExecutorHttp {
    fun executar(
        metodo: String,
        url: String,
        token: String?,
        corpo: ByteArray?,
        contentType: String?,
        limiteBytes: Int?
    ): RespostaHttp
}

/** A resposta passou do [ExecutorHttp.executar] `limiteBytes`. */
class LimiteRespostaExcedido :
    RuntimeException("A resposta passa do limite de bytes.")

/**
 * Executor real: HttpURLConnection, sem libs novas.
 *
 * - `token` vira `Authorization: Bearer <token>` (null = sem header).
 * - `limiteBytes` recusa antes de baixar tudo (Content-Length maior
 *   que o teto) e aborta a leitura em blocos assim que passa do teto
 *   ([LimiteRespostaExcedido]).
 * - O corpo é lido por inteiro (sucesso ou erro) e o stream é fechado:
 *   sem isso, a conexão não volta ao pool e o socket fica aberto.
 */
object ExecutorHttpReal : ExecutorHttp {
    override fun executar(
        metodo: String,
        url: String,
        token: String?,
        corpo: ByteArray?,
        contentType: String?,
        limiteBytes: Int?
    ): RespostaHttp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = metodo
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            if (corpo != null) {
                doOutput = true
                setRequestProperty("Content-Length", corpo.size.toString())
            }
        }
        if (corpo != null) conn.outputStream.use { it.write(corpo) }
        val status = conn.responseCode
        val cabecalhos = conn.headerFields.filterKeys { it != null }
        // Content-Length maior que o teto: recusa antes de baixar tudo.
        val tamanhoDeclarado = cabecalhos.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.firstOrNull()?.toLongOrNull()
        if (limiteBytes != null && tamanhoDeclarado != null && tamanhoDeclarado > limiteBytes) {
            throw LimiteRespostaExcedido()
        }
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val corpoResposta = if (stream == null) {
            ByteArray(0)
        } else if (limiteBytes == null) {
            stream.readBytes()
        } else {
            // Lê em blocos e para assim que passar do teto, sem baixar o resto.
            val saida = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val lidos = stream.read(buffer)
                if (lidos < 0) break
                total += lidos
                if (total > limiteBytes) throw LimiteRespostaExcedido()
                saida.write(buffer, 0, lidos)
            }
            saida.toByteArray()
        }
        return RespostaHttp(status, cabecalhos, corpoResposta)
    }
}

/**
 * Chamadas JSON sobre o executor único (Google/Apple/Microsoft).
 *
 * Mesma API de antes (`postForm`, `getComBearer`, `get`) e mesmo erro
 * (`RuntimeException("HTTP <status> em <url>: <trecho>")` fora de
 * 2xx) — quem injetava `HttpJson::postForm`/`HttpJson::getComBearer`
 * (ver MicrosoftOAuth) continua funcionando sem mudar nada.
 */
object HttpJson {
    private val json = Json { ignoreUnknownKeys = true }

    private fun executarJson(
        metodo: String,
        url: String,
        token: String?,
        corpo: ByteArray?,
        contentType: String?
    ): JsonObject {
        val resposta = ExecutorHttpReal.executar(metodo, url, token, corpo, contentType, null)
        val corpoTexto = String(resposta.corpo, Charsets.UTF_8)
        if (resposta.status !in 200..299) {
            throw RuntimeException("HTTP ${resposta.status} em $url: ${corpoTexto.take(300)}")
        }
        return json.parseToJsonElement(corpoTexto) as JsonObject
    }

    fun postForm(url: String, campos: Map<String, String>): JsonObject =
        executarJson(
            "POST",
            url,
            null,
            FormUrl.encode(campos).toByteArray(Charsets.UTF_8),
            "application/x-www-form-urlencoded"
        )

    fun getComBearer(url: String, token: String): JsonObject =
        executarJson("GET", url, token, null, null)

    fun get(url: String): JsonObject =
        executarJson("GET", url, null, null, null)
}
