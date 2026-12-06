package com.vendaflow

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Testes do cliente do Graph (ver OneDrive) com o executor HTTP injetado
 * — testa o caminho de verdade sem tocar na rede (o sandbox desta VM
 * bloqueia TCP até para loopback, então não há servidor falso). As
 * chamadas reais ao Graph só podem ser validadas depois que o usuário
 * criar o app no Azure e conectar o OneDrive.
 */
class OneDriveTest {

    /** Executor falso que devolve respostas enlatadas e registra as chamadas. */
    private class ExecutorFalso(
        private val handler: (metodo: String, url: String, token: String?, corpo: ByteArray?) -> OneDrive.RespostaHttp
    ) : OneDrive.ExecutorHttp {
        val chamadas = mutableListOf<Triple<String, String, String?>>()
        override fun executar(
            metodo: String,
            url: String,
            token: String?,
            corpo: ByteArray?,
            contentType: String?,
            limiteBytes: Int?
        ): OneDrive.RespostaHttp {
            chamadas.add(Triple(metodo, url, token))
            return handler(metodo, url, token, corpo)
        }
    }

    private fun respostaJson(status: Int, corpo: String): OneDrive.RespostaHttp =
        OneDrive.RespostaHttp(status, emptyMap(), corpo.toByteArray(Charsets.UTF_8))

    private fun listaRaiz(): String = """
        {"value":[
          {"id":"p1","name":"Vendi","folder":{},"webUrl":"https://example/1"},
          {"id":"f1","name":"registros-2026-12-06.xlsx","size":1234,"file":{},"webUrl":"https://example/2","lastModifiedDateTime":"2026-12-06T10:00:00Z"},
          {"id":"f2","name":"clientes.csv","size":567,"file":{},"webUrl":"https://example/3"},
          {"id":"f3","name":"foto.png","size":999,"file":{},"webUrl":"https://example/4"}
        ]}
    """.trimIndent()

    @Test
    fun `listar raiz devolve pastas e arquivos xlsx e csv`() {
        val executor = ExecutorFalso { _, url, _, _ ->
            assertTrue(url.endsWith("/me/drive/root/children?\$select=id,name,size,lastModifiedDateTime,folder,file,webUrl&\$top=100"))
            respostaJson(200, listaRaiz())
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", executor = executor) }
        // A foto.png não é importável e é filtrada.
        assertEquals(listOf("Vendi", "registros-2026-12-06.xlsx", "clientes.csv"), arquivos.map { it.nome })
        assertTrue(arquivos[0].pasta)
        assertFalse(arquivos[1].pasta)
        assertEquals(1234L, arquivos[1].tamanho)
        assertEquals("tok", executor.chamadas.single().third)
    }

    @Test
    fun `buscar por nome usa o endpoint de search`() {
        val executor = ExecutorFalso { _, url, _, _ ->
            assertTrue("/me/drive/root/search(q='registros')" in url)
            respostaJson(
                200,
                """{"value":[{"id":"f9","name":"registros-2026-12-06.xlsx","size":10,"file":{},"webUrl":"https://example/9"}]}"""
            )
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", busca = "registros", executor = executor) }
        assertEquals(listOf("registros-2026-12-06.xlsx"), arquivos.map { it.nome })
    }

    @Test
    fun `listar pasta usa o id da pasta`() {
        val executor = ExecutorFalso { _, url, _, _ ->
            assertTrue(url.endsWith("/me/drive/items/p1/children?\$select=id,name,size,lastModifiedDateTime,folder,file,webUrl&\$top=100"))
            respostaJson(200, """{"value":[]}""")
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", pastaId = "p1", executor = executor) }
        assertTrue(arquivos.isEmpty())
    }

    @Test
    fun `baixar segue o 302 sem Authorization e devolve os bytes`() {
        val conteudo = "conteudo-do-arquivo".toByteArray(Charsets.UTF_8)
        val executor = ExecutorFalso { _, url, token, _ ->
            when {
                url.endsWith("/me/drive/items/f1/content") -> {
                    // Primeira chamada: com Bearer, o Graph responde 302.
                    assertEquals("tok", token)
                    OneDrive.RespostaHttp(302, mapOf("Location" to listOf("https://assinado.example/arquivo")), ByteArray(0))
                }
                url == "https://assinado.example/arquivo" -> {
                    // A URL pré-assinada não recebe o Bearer: sem ele, os
                    // bytes; com ele, o token vazaria para outro host.
                    assertEquals(null, token)
                    OneDrive.RespostaHttp(200, emptyMap(), conteudo)
                }
                else -> respostaJson(404, """{"error":"nao esperado"}""")
            }
        }
        val bytes = runBlocking { OneDrive.baixarArquivo("tok", "f1", executor = executor) }
        assertEquals("conteudo-do-arquivo", bytes.toString(Charsets.UTF_8))
        assertEquals(2, executor.chamadas.size)
    }

    @Test
    fun `baixar arquivo maior que 2 MB e recusado`() {
        val executor = ExecutorFalso { _, _, _, _ ->
            OneDrive.RespostaHttp(200, emptyMap(), ByteArray(OneDrive.MAX_DOWNLOAD_BYTES + 1))
        }
        assertFailsWith<OneDrive.ArquivoGrandeDemais> {
            runBlocking { OneDrive.baixarArquivo("tok", "f1", executor = executor) }
        }
    }

    @Test
    fun `baixar arquivo inexistente vira ErroOneDrive 404`() {
        val executor = ExecutorFalso { _, _, _, _ ->
            respostaJson(404, """{"error":{"code":"itemNotFound"}}""")
        }
        val erro = assertFailsWith<OneDrive.ErroOneDrive> {
            runBlocking { OneDrive.baixarArquivo("tok", "f1", executor = executor) }
        }
        assertEquals(404, erro.status)
    }

    @Test
    fun `429 com Retry-After retenta uma vez e funciona`() {
        var chamadas = 0
        val executor = ExecutorFalso { _, _, _, _ ->
            chamadas++
            if (chamadas == 1) {
                OneDrive.RespostaHttp(429, mapOf("Retry-After" to listOf("0")), """{"error":"throttled"}""".toByteArray(Charsets.UTF_8))
            } else {
                respostaJson(200, """{"value":[]}""")
            }
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", executor = executor) }
        assertTrue(arquivos.isEmpty())
        assertEquals(2, chamadas)
    }

    @Test
    fun `listar segue nextLink e junta as paginas`() {
        var chamadas = 0
        val executor = ExecutorFalso { _, url, _, _ ->
            chamadas++
            if (url.contains("nextLink")) {
                respostaJson(
                    200,
                    """{"value":[{"id":"f2","name":"segundo.csv","size":2,"file":{},"webUrl":"https://example/2"}]}"""
                )
            } else {
                respostaJson(
                    200,
                    """{"value":[{"id":"f1","name":"primeiro.xlsx","size":1,"file":{},"webUrl":"https://example/1"}],"@odata.nextLink":"https://graph.microsoft.com/v1.0/nextLink"}"""
                )
            }
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", executor = executor) }
        assertEquals(listOf("primeiro.xlsx", "segundo.csv"), arquivos.map { it.nome })
        assertEquals(2, chamadas)
    }

    @Test
    fun `buscar com apostrofo dobra a aspa no literal OData`() {
        val executor = ExecutorFalso { _, url, _, _ ->
            assertTrue("search(q='o%27%27brien')" in url)
            respostaJson(200, """{"value":[]}""")
        }
        val arquivos = runBlocking { OneDrive.listarArquivos("tok", busca = "o'brien", executor = executor) }
        assertTrue(arquivos.isEmpty())
    }

    @Test
    fun `baixar com redirect para URL invalida vira ErroOneDrive`() {
        val executor = ExecutorFalso { _, _, _, _ ->
            OneDrive.RespostaHttp(302, mapOf("Location" to listOf("/caminho/relativo")), ByteArray(0))
        }
        assertFailsWith<OneDrive.ErroOneDrive> {
            runBlocking { OneDrive.baixarArquivo("tok", "f1", executor = executor) }
        }
    }

    @Test
    fun `enviar arquivo devolve nome webUrl e tamanho`() {
        val executor = ExecutorFalso { metodo, url, _, corpo ->
            assertEquals("PUT", metodo)
            assertTrue(url.endsWith("/me/drive/root:/Vendi/registros-2026-12-06.xlsx:/content?@microsoft.graph.conflictBehavior=replace"))
            assertTrue(corpo != null && corpo.isNotEmpty())
            respostaJson(
                201,
                """{"id":"novo","name":"registros-2026-12-06.xlsx","size":${corpo.size},"webUrl":"https://example/novo"}"""
            )
        }
        val resultado = runBlocking {
            OneDrive.enviarArquivo(
                "tok", "registros-2026-12-06.xlsx", "bytes".toByteArray(Charsets.UTF_8),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                executor = executor
            )
        }
        assertEquals("registros-2026-12-06.xlsx", resultado.nome)
        assertEquals("https://example/novo", resultado.webUrl)
        assertEquals(5L, resultado.tamanho)
    }
}
