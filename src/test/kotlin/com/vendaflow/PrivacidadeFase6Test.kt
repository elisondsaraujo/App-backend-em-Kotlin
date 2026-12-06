package com.vendaflow

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes da FASE 6 da auditoria — privacidade e hardening (itens
 * 35–38) + follow-up do item 5 (cookie de state no callback da
 * Microsoft). Segue o padrão dos outros testes: DB_PATH temporário,
 * nunca o banco de produção; e-mails únicos por teste. O comportamento
 * HTTP (headers nas respostas, DELETE /api/auth/conta, callback da
 * Microsoft) é coberto pelo e2e da fase 6 (vendi-e2e-fase6.py); aqui
 * ficam as unidades que o servidor não precisa para provar.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PrivacidadeFase6Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun emailUnico(prefixo: String) =
        "$prefixo-${System.nanoTime()}@exemplo.com"

    private fun contarOrfaosDo(usuarioId: Long): Long {
        val dbPath = System.getenv("DB_PATH") ?: return -1
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM registros_orfaos WHERE usuario_id = ?").use { ps ->
                ps.setLong(1, usuarioId)
                ps.executeQuery().use { rs ->
                    rs.next()
                    return rs.getLong(1)
                }
            }
        }
    }

    private fun inserirOrfao(usuarioId: Long?) {
        val dbPath = System.getenv("DB_PATH") ?: return
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            conn.prepareStatement(
                "INSERT INTO registros_orfaos (nome, email, telefone, valor_centavos, status, " +
                    "created_at, usuario_id, motivo, movido_em) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
            ).use { ps ->
                ps.setString(1, "Orfao")
                ps.setString(2, "orfao@exemplo.com")
                ps.setString(3, "11999999999")
                ps.setLong(4, 100)
                ps.setString(5, "Pendente")
                ps.setLong(6, 1)
                if (usuarioId == null) ps.setNull(7, java.sql.Types.INTEGER) else ps.setLong(7, usuarioId)
                ps.setString(8, "teste")
                ps.setLong(9, 1)
                ps.executeUpdate()
            }
        }
    }

    // ------------------------- Item 35: headers de segurança -------------------------

    @Test
    fun `item35 - todas as respostas trazem os cinco headers`() {
        val headers = cabecalhosSeguranca()
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("DENY", headers["X-Frame-Options"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        assertEquals("camera=(), microphone=(), geolocation=()", headers["Permissions-Policy"])
        assertTrue(headers.containsKey("Content-Security-Policy"))
    }

    @Test
    fun `item35 - CSP permite o que o frontend usa e restringe o resto`() {
        val csp = diretivasCsp()
        // O index.html tem <script> e <style> inline: sem unsafe-inline
        // o app quebra.
        assertTrue("script-src 'self' 'unsafe-inline'" in csp)
        assertTrue("style-src 'self' 'unsafe-inline'" in csp)
        // As duas fotos do Unsplash são os únicos hosts externos.
        assertTrue("img-src 'self' https://images.unsplash.com" in csp)
        assertFalse("data:" in csp)
        // Só a própria API.
        assertTrue("connect-src 'self'" in csp)
        // Nada de plugins, base injetada, form para fora ou iframe.
        assertTrue("object-src 'none'" in csp)
        assertTrue("base-uri 'self'" in csp)
        assertTrue("form-action 'self'" in csp)
        assertTrue("frame-ancestors 'none'" in csp)
        assertTrue("default-src 'self'" in csp)
        assertTrue("font-src 'self'" in csp)
    }

    // ------------------------- Item 36: excluir conta -------------------------

    @Test
    fun `item36 - excluirConta apaga todos os dados do usuario e nenhum de outro`() {
        val emailA = emailUnico("fase6-a")
        val emailB = emailUnico("fase6-b")
        val idA = Database.criarUsuarioEmail(emailA, "hash-a")
        val idB = Database.criarUsuarioEmail(emailB, "hash-b")
        Database.inserir(RegistroInput("Ana", "ana@exemplo.com", "11999999999", 1000, "Concluída"), idA)
        Database.inserir(RegistroInput("Beto", "beto@exemplo.com", "11999999999", 2000, "Pendente"), idA)
        Database.inserir(RegistroInput("Cid", "cid@exemplo.com", "11999999999", 3000, "Pendente"), idB)
        val tokenA = Database.criarSessao(idA)
        val tokenB = Database.criarSessao(idB)
        Database.salvarCodigo(emailA, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        Database.salvarCodigo(emailB, Codigos.hash("654321"), System.currentTimeMillis() + 600_000)
        Database.salvarConexaoMicrosoft(idA, "ms-a", "a@outlook.com", "cifra-a", System.currentTimeMillis() + 3600_000)
        Database.salvarConexaoMicrosoft(idB, "ms-b", "b@outlook.com", "cifra-b", System.currentTimeMillis() + 3600_000)
        inserirOrfao(idA)
        inserirOrfao(idB)

        assertTrue(Database.excluirConta(idA))

        // Tudo de A sumiu.
        assertNull(Database.buscarUsuarioPorId(idA))
        assertTrue(Database.listarPagina("", "Todos", "recentes", Paginacao(1, 10), idA).registros.isEmpty())
        assertNull(Database.buscarSessao(tokenA))
        assertNull(Database.buscarCodigo(emailA))
        assertNull(Database.buscarConexaoMicrosoft(idA))
        if (System.getenv("DB_PATH") != null) assertEquals(0, contarOrfaosDo(idA))
        // Tudo de B ficou.
        assertEquals(emailB, Database.buscarUsuarioPorId(idB)?.email)
        assertEquals(1, Database.listarPagina("", "Todos", "recentes", Paginacao(1, 10), idB).registros.size)
        assertEquals(idB, Database.buscarSessao(tokenB)?.usuarioId)
        assertEquals(Codigos.hash("654321"), Database.buscarCodigo(emailB)?.codigoHash)
        assertEquals("ms-b", Database.buscarConexaoMicrosoft(idB)?.microsoftUserId)
        if (System.getenv("DB_PATH") != null) assertEquals(1, contarOrfaosDo(idB))
    }

    @Test
    fun `item36 - excluirConta de usuario inexistente nao apaga nada`() {
        assertFalse(Database.excluirConta(Long.MAX_VALUE))
    }

    // ------------------------- Item 37: escopos -------------------------

    @Test
    fun `item37 - URL do Google nao pede mais access_type offline`() {
        val url = GoogleOAuth.urlAutorizacao("cid", "https://app/callback", "state-1")
        assertFalse("access_type" in url)
        assertFalse("offline" in url)
        // O fluxo continua pedindo só o necessário para o login.
        assertTrue("response_type=code" in url)
        assertTrue("openid" in url)
    }

    @Test
    fun `item37 - Microsoft mantem Files ReadWrite e offline_access (refresh usado)`() {
        assertTrue("Files.ReadWrite" in MicrosoftOAuth.ESCOPOS)
        assertTrue("offline_access" in MicrosoftOAuth.ESCOPOS)
        val url = MicrosoftOAuth.urlAutorizacao("cid", "https://app/callback", "state-1")
        assertTrue("Files.ReadWrite" in url)
        assertTrue("offline_access" in url)
    }

    // ------------------------- Item 38: nextLink -------------------------

    @Test
    fun `item38 - nextLink so e permitido no host do Graph`() {
        val base = "https://graph.microsoft.com/v1.0"
        assertTrue(OneDrive.nextLinkPermitido("https://graph.microsoft.com/v1.0/me/drive/root/children?\$skiptoken=abc", base))
        assertTrue(OneDrive.nextLinkPermitido("https://GRAPH.microsoft.com/v1.0/outra", base))
        assertFalse(OneDrive.nextLinkPermitido("https://evil.example/pagina", base))
        assertFalse(OneDrive.nextLinkPermitido("https://graph.microsoft.com.evil.example/pagina", base))
        assertFalse(OneDrive.nextLinkPermitido("nao-e-url", base))
        assertFalse(OneDrive.nextLinkPermitido("", base))
        // Base injetável (testes): o host da base é o permitido.
        assertTrue(OneDrive.nextLinkPermitido("https://graph.test/v1.0/proxima", "https://graph.test/v1.0"))
        assertFalse(OneDrive.nextLinkPermitido("https://graph.microsoft.com/v1.0/proxima", "https://graph.test/v1.0"))
    }

    private class ExecutorFalso(
        private val handler: (metodo: String, url: String, token: String?) -> OneDrive.RespostaHttp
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
            return handler(metodo, url, token)
        }
    }

    private fun respostaJson(status: Int, corpo: String): OneDrive.RespostaHttp =
        OneDrive.RespostaHttp(status, emptyMap(), corpo.toByteArray(Charsets.UTF_8))

    @Test
    fun `item38 - nextLink para host estranho recusa a paginacao sem enviar o Bearer`() {
        val executor = ExecutorFalso { _, url, _ ->
            if ("nextLink" in url) {
                // Nunca deveria ser alcançado: a paginação é recusada
                // antes de seguir o link estranho.
                respostaJson(200, """{"value":[]}""")
            } else {
                respostaJson(
                    200,
                    """{"value":[{"id":"f1","name":"primeiro.xlsx","size":1,"file":{},"webUrl":"https://example/1"}],"@odata.nextLink":"https://evil.example/roubar"}"""
                )
            }
        }
        val erro = assertFailsWith<OneDrive.ErroOneDrive> {
            runBlocking { OneDrive.listarArquivos("tok", executor = executor) }
        }
        assertEquals(502, erro.status)
        // O executor só foi chamado na URL do Graph: o Bearer nunca foi
        // enviado (nem a requisição feita) para o host estranho.
        assertEquals(1, executor.chamadas.size)
        assertTrue(executor.chamadas.single().second.startsWith("https://graph.microsoft.com/"))
    }

    @Test
    fun `item38 - nextLink do Graph segue normalmente com o Bearer`() {
        val executor = ExecutorFalso { _, url, _ ->
            if ("nextLink" in url) {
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
        assertEquals(2, executor.chamadas.size)
        assertEquals("tok", executor.chamadas[1].third)
        assertTrue(executor.chamadas[1].second.startsWith("https://graph.microsoft.com/"))
    }

    // ------------------------- Follow-up do item 5: Microsoft -------------------------

    @Test
    fun `item5-microsoft - callback sem cookie rejeita e nao consome o state`() {
        val state = Tokens.gerar()
        OAuthState.registrarComExpiracao(state, System.currentTimeMillis() + 600_000, 42L)
        assertNull(conferirStateMicrosoft(null, state))
        assertTrue(OAuthState.contem(state))
        assertNull(conferirStateMicrosoft("", state))
        assertTrue(OAuthState.contem(state))
    }

    @Test
    fun `item5-microsoft - callback com cookie divergente rejeita e nao consome o state`() {
        val state = Tokens.gerar()
        OAuthState.registrarComExpiracao(state, System.currentTimeMillis() + 600_000, 42L)
        assertNull(conferirStateMicrosoft("state-de-outro-fluxo", state))
        assertTrue(OAuthState.contem(state))
    }

    @Test
    fun `item5-microsoft - callback com cookie correto devolve o usuario e consome o state`() {
        val state = Tokens.gerar()
        OAuthState.registrarComExpiracao(state, System.currentTimeMillis() + 600_000, 42L)
        assertEquals(42L, conferirStateMicrosoft(state, state))
        assertFalse(OAuthState.contem(state))
        // Reutilizar o state não funciona.
        assertNull(conferirStateMicrosoft(state, state))
    }

    @Test
    fun `item5-microsoft - state expirado rejeita mesmo com cookie correto`() {
        val state = Tokens.gerar()
        OAuthState.registrarComExpiracao(state, System.currentTimeMillis() - 1000, 42L)
        assertNull(conferirStateMicrosoft(state, state))
    }
}
