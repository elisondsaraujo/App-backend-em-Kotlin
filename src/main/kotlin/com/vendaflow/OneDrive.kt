package com.vendaflow

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URL
import java.net.URLEncoder

/**
 * Cliente do Microsoft Graph para os arquivos do OneDrive (conta
 * pessoal). Só arquivo inteiro: baixar e subir `.xlsx`/`.csv` — a API
 * de planilha (workbook, célula a célula) não suporta o OneDrive de
 * consumidor, só o corporativo/SharePoint.
 *
 * Tudo pelo executor HTTP unico (ver Http.kt) — nenhuma lib nova.
 * As chamadas HTTP passam por [ExecutorHttp], que é
 * injetável: os testes passam um executor falso (em memória) e o
 * servidor real usa [ExecutorHttpReal]. Sem essa costura, os testes
 * precisariam de um servidor HTTP local — e o sandbox desta VM bloqueia
 * TCP até para loopback no mesmo processo.
 *
 * - 429 (throttling do Graph): retenta UMA vez depois do `Retry-After`
 *   (teto de 10 s de espera); se o teto estourar ou o 429 persistir,
 *   lança [ErroOneDrive] e a rota responde 502 pedindo nova tentativa.
 * - Download: o Graph responde 302 para uma URL pré-assinada (válida
 *   ~1h). O redirecionamento é seguido manualmente, SEM o `Authorization`
 *   (a URL pré-assinada já é a autorização) e só para o caminho
 *   devolvido pelo Graph.
 * - Download com mais de 2 MB (o teto da importação) é recusado com
 *   [ArquivoGrandeDemais] — o executor real nem baixa tudo (checa o
 *   Content-Length e lê em blocos), e [baixarArquivo] confere o tamanho
 *   final de qualquer jeito.
 */
object OneDrive {
    /** Teto de download — o mesmo da importação de CSV (2 MB). */
    const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024

    /** Espera máxima no retry de 429 (o Graph pede para esperar). */
    private const val MAX_ESPERA_429_MS = 10_000L

    data class ArquivoOneDrive(
        val id: String,
        val nome: String,
        val tamanho: Long?,
        val pasta: Boolean,
        val modificadoEm: String?,
        val webUrl: String?
    )

    data class UploadResultado(val nome: String, val webUrl: String?, val tamanho: Long?)

    /** Falha ao falar com o Graph (status + detalhe) — a rota responde 502. */
    class ErroOneDrive(val status: Int, mensagem: String) : RuntimeException(mensagem)

    /** O arquivo do OneDrive passa do teto de 2 MB da importação. */
    class ArquivoGrandeDemais : RuntimeException("O arquivo é muito grande (máximo 2 MB).")

    /**
     * Compatibilidade: os testes e as rotas usam `OneDrive.ExecutorHttp`
     * e `OneDrive.RespostaHttp` — os tipos moram agora no cliente HTTP
     * unico (ver Http.kt, item 40b); estes aliases mantem os nomes.
     */
    typealias ExecutorHttp = com.vendaflow.ExecutorHttp
    typealias RespostaHttp = com.vendaflow.RespostaHttp

    /**
     * Executor real do Graph: o executor unico, com as conversoes de
     * erro do OneDrive. Falha de rede (IOException: DNS, SSL, timeout)
     * vira [ErroOneDrive] 502 — sem isso, a rota devolveria 500
     * generico, pois so captura [ErroOneDrive]. O teto de bytes vira
     * [ArquivoGrandeDemais] (413 na rota). As duas conversoes viviam
     * no executor antigo; o socket em si esta em Http.kt.
     */
    object ExecutorHttpReal : ExecutorHttp {
        override fun executar(
            metodo: String,
            url: String,
            token: String?,
            corpo: ByteArray?,
            contentType: String?,
            limiteBytes: Int?
        ): RespostaHttp = try {
            com.vendaflow.ExecutorHttpReal.executar(metodo, url, token, corpo, contentType, limiteBytes)
        } catch (e: java.io.IOException) {
            throw ErroOneDrive(502, "Falha de rede ao falar com o OneDrive: ${e.message}")
        } catch (e: LimiteRespostaExcedido) {
            throw ArquivoGrandeDemais()
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Executa a chamada e, em 429, espera o `Retry-After` (teto de 10 s)
     * e tenta UMA vez. Recebe a chamada como lambda para os testes
     * contarem as tentativas sem socket.
     *
     * Item 24: a espera é [delay], não `Thread.sleep` — a função é
     * suspensa e a thread do event loop fica livre durante a espera (o
     * `sleep` antigo a prendia por até 10 s). Mesma semântica: uma
     * retentativa, mesmo teto de 10 s.
     *
     * Pública (não `internal`) para os testes poderem exercitá-la: o
     * script de teste compila main e teste separadamente, sem friend path.
     */
    suspend fun comRetry429(executarUmaVez: () -> RespostaHttp): RespostaHttp {
        var resposta = executarUmaVez()
        if (resposta.status == 429) {
            val esperarSeg = resposta.cabecalhos.entries
                .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.firstOrNull()?.toLongOrNull() ?: 1
            val esperarMs = (esperarSeg * 1000).coerceAtMost(MAX_ESPERA_429_MS)
            if (esperarMs > 0) delay(esperarMs)
            resposta = executarUmaVez()
        }
        return resposta
    }

    private fun jsonDe(resposta: RespostaHttp, url: String): JsonObject {
        if (resposta.status !in 200..299) {
            val detalhe = String(resposta.corpo, Charsets.UTF_8).take(300)
            throw ErroOneDrive(resposta.status, "OneDrive respondeu HTTP ${resposta.status} em $url: $detalhe")
        }
        return try {
            json.parseToJsonElement(String(resposta.corpo, Charsets.UTF_8)) as JsonObject
        } catch (e: Exception) {
            throw ErroOneDrive(resposta.status, "OneDrive devolveu uma resposta inválida em $url.")
        }
    }

    private fun arquivoDe(obj: JsonObject): ArquivoOneDrive? {
        val id = obj["id"]?.jsonPrimitive?.content ?: return null
        val nome = obj["name"]?.jsonPrimitive?.content ?: return null
        return ArquivoOneDrive(
            id = id,
            nome = nome,
            tamanho = obj["size"]?.jsonPrimitive?.longOrNull,
            pasta = obj.containsKey("folder"),
            modificadoEm = obj["lastModifiedDateTime"]?.jsonPrimitive?.content,
            webUrl = obj["webUrl"]?.jsonPrimitive?.content
        )
    }

    private suspend fun listarJson(
        url: String,
        token: String,
        executor: ExecutorHttp,
        graphBaseUrl: String
    ): List<ArquivoOneDrive> {
        // Segue @odata.nextLink (a lista vem paginada): sem isso, pastas
        // com mais de 100 arquivos escondiam o resto sem aviso. Teto de
        // 500 itens para a listagem não baixar o OneDrive inteiro.
        val todos = mutableListOf<ArquivoOneDrive>()
        var proxima: String? = url
        while (proxima != null && todos.size < 500) {
            val resposta = comRetry429 { executor.executar("GET", proxima!!, token, null, null, null) }
            val corpo = jsonDe(resposta, proxima)
            val itens = corpo["value"]?.jsonArray ?: JsonArray(emptyList())
            todos += itens.mapNotNull { it.jsonObject.let(::arquivoDe) }
            proxima = corpo["@odata.nextLink"]?.jsonPrimitive?.contentOrNull
            // Item 38 — o nextLink é seguido COM o Bearer: antes de
            // seguir, o host tem que ser o do Graph. Um nextLink para
            // outro host receberia o token de acesso (vazamento) — a
            // paginação é RECUSADA com erro claro, em vez de seguir sem
            // o token: a URL pré-assinada do Graph já é o mecanismo
            // para hosts externos (ver baixarSeguindoRedirects), e um
            // nextLink fora do Graph não é um caso legítimo — a
            // listagem sem o Bearer responderia 401 de qualquer jeito.
            if (proxima != null && !nextLinkPermitido(proxima, graphBaseUrl)) {
                throw ErroOneDrive(
                    502,
                    "OneDrive devolveu um link de paginação para outro host; paginação recusada."
                )
            }
        }
        return todos
    }

    /**
     * Item 38 — o `@odata.nextLink` só pode ser seguido quando o host é
     * o do Graph (a base configurada/injetável — o padrão é
     * `graph.microsoft.com`). A comparação é só do host (sem o caminho):
     * o Graph devolve o nextLink com o caminho da próxima página, e o
     * caminho varia. URL inválida ou host divergente → false (a
     * paginação é recusada — ver [listarJson]).
     *
     * Pública para os testes poderem exercitá-la sem executor falso.
     */
    fun nextLinkPermitido(nextLink: String, graphBaseUrl: String): Boolean {
        return try {
            val hostLink = URL(nextLink).host.lowercase()
            val hostBase = URL(graphBaseUrl).host.lowercase()
            hostLink.isNotBlank() && hostLink == hostBase
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Lista os arquivos da pasta ([pastaId] = id da pasta, ou null para a
     * raiz) ou busca por nome ([busca] não vazio). Só devolve pastas e
     * arquivos `.xlsx`/`.csv` — o resto não é importável pelo app.
     */
    suspend fun listarArquivos(
        accessToken: String,
        pastaId: String? = null,
        busca: String? = null,
        executor: ExecutorHttp = ExecutorHttpReal,
        graphBaseUrl: String = "https://graph.microsoft.com/v1.0"
    ): List<ArquivoOneDrive> {
        val seletor = "id,name,size,lastModifiedDateTime,folder,file,webUrl"
        val url = when {
            !busca.isNullOrBlank() -> {
                // Aspa simples dobra em literal OData (''): sem isso, a
                // busca com apóstrofo quebra a sintaxe do search(q='...')
                // e o Graph responde 400.
                val termo = busca.trim().replace("'", "''")
                val q = URLEncoder.encode(termo, "UTF-8")
                "$graphBaseUrl/me/drive/root/search(q='$q')?\$select=$seletor&\$top=50"
            }
            pastaId.isNullOrBlank() -> "$graphBaseUrl/me/drive/root/children?\$select=$seletor&\$top=100"
            else -> "$graphBaseUrl/me/drive/items/${URLEncoder.encode(pastaId, "UTF-8")}/children?\$select=$seletor&\$top=100"
        }
        return listarJson(url, accessToken, executor, graphBaseUrl).filter { item ->
            item.pasta || item.nome.lowercase().endsWith(".xlsx") || item.nome.lowercase().endsWith(".csv")
        }
    }

    /**
     * Segue os redirects do download manualmente: a primeira chamada leva
     * o Bearer; as seguintes (URL pré-assinada do Graph) NÃO levam, para
     * o token não vazar para outro host. Recebe a busca como lambda para
     * os testes simularem o 302 sem socket.
     */
    internal suspend fun baixarSeguindoRedirects(
        buscar: suspend (String, String?) -> RespostaHttp,
        urlInicial: String,
        token: String
    ): ByteArray {
        var resposta = buscar(urlInicial, token)
        var redirecionamentos = 0
        while (resposta.status in listOf(301, 302, 303, 307, 308) && redirecionamentos < 5) {
            val destino = resposta.cabecalhos.entries
                .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                ?.value?.firstOrNull()
                ?: throw ErroOneDrive(resposta.status, "OneDrive respondeu redirect sem Location.")
            if (!destino.startsWith("http://") && !destino.startsWith("https://")) {
                throw ErroOneDrive(resposta.status, "OneDrive respondeu redirect para URL inválida.")
            }
            resposta = buscar(destino, null)
            redirecionamentos++
        }
        if (resposta.status !in 200..299) {
            val detalhe = String(resposta.corpo, Charsets.UTF_8).take(300)
            throw ErroOneDrive(resposta.status, "OneDrive respondeu HTTP ${resposta.status} ao baixar o arquivo: $detalhe")
        }
        return resposta.corpo
    }

    /**
     * Baixa o conteúdo de um arquivo do OneDrive. O Graph responde 302
     * para uma URL pré-assinada; o redirecionamento é seguido sem o
     * `Authorization`. Acima de 2 MB, lança [ArquivoGrandeDemais].
     */
    suspend fun baixarArquivo(
        accessToken: String,
        itemId: String,
        executor: ExecutorHttp = ExecutorHttpReal,
        graphBaseUrl: String = "https://graph.microsoft.com/v1.0"
    ): ByteArray {
        val url = "$graphBaseUrl/me/drive/items/${URLEncoder.encode(itemId, "UTF-8")}/content"
        val bytes = baixarSeguindoRedirects(
            { destino, token -> comRetry429 { executor.executar("GET", destino, token, null, null, MAX_DOWNLOAD_BYTES) } },
            url,
            accessToken
        )
        if (bytes.size > MAX_DOWNLOAD_BYTES) throw ArquivoGrandeDemais()
        return bytes
    }

    /**
     * Sobe um arquivo para o OneDrive (PUT simples; os exports do Vendi
     * têm KBs). O arquivo vai para `/Vendi/<nome>` e, se já existir um
     * arquivo com o mesmo nome, é substituído
     * (`@microsoft.graph.conflictBehavior=replace`).
     */
    suspend fun enviarArquivo(
        accessToken: String,
        nome: String,
        bytes: ByteArray,
        contentType: String,
        executor: ExecutorHttp = ExecutorHttpReal,
        graphBaseUrl: String = "https://graph.microsoft.com/v1.0"
    ): UploadResultado {
        val caminho = URLEncoder.encode(nome, "UTF-8").replace("+", "%20")
        val url = "$graphBaseUrl/me/drive/root:/Vendi/$caminho:/content?@microsoft.graph.conflictBehavior=replace"
        val resposta = comRetry429 { executor.executar("PUT", url, accessToken, bytes, contentType, null) }
        val corpo = jsonDe(resposta, url)
        return UploadResultado(
            nome = corpo["name"]?.jsonPrimitive?.content ?: nome,
            webUrl = corpo["webUrl"]?.jsonPrimitive?.content,
            tamanho = corpo["size"]?.jsonPrimitive?.longOrNull
        )
    }
}
