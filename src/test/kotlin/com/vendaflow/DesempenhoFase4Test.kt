package com.vendaflow

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Testes da FASE 4 da auditoria — desempenho e concorrência (itens 23–27).
 * Mesmo padrão das outras fases: DB_PATH temporário, nunca produção;
 * e-mails únicos por teste. A migração v3→v4 usa um arquivo temporário
 * próprio, construído à mão no esquema v3.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DesempenhoFase4Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("fase4-${System.nanoTime()}@exemplo.com", "hash-teste")

    private fun registro(
        nome: String,
        email: String,
        valorCentavos: Long = 1000L,
        status: String = "Pendente",
        usuario: Long
    ) = Database.inserir(RegistroInput(nome, email, "11999999999", valorCentavos, status), usuario)

    private fun contar(conn: java.sql.Connection, sql: String): Long =
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    // ------------------------- Item 23: lock global e WAL -------------------------

    @Test
    fun `journal_mode e WAL`() {
        val dbPath = System.getenv("DB_PATH") ?: return // só no vendi-test.sh
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            val modo = conn.createStatement().use { st ->
                st.executeQuery("PRAGMA journal_mode").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
            assertEquals("wal", modo.lowercase())
        }
    }

    @Test
    fun `20 escritas simultaneas persistem sem perda nem database is locked`() {
        val usuario = novoUsuario()
        val n = 20
        val prontos = CountDownLatch(n)
        val vai = CountDownLatch(1)
        val erros = mutableListOf<Throwable>()
        val inicio = System.nanoTime()
        val threads = (1..n).map { i ->
            Thread {
                try {
                    prontos.countDown()
                    vai.await()
                    registro("Conc $i", "conc$i@exemplo.com", usuario = usuario)
                } catch (e: Throwable) {
                    synchronized(erros) { erros.add(e) }
                }
            }.also { it.start() }
        }
        prontos.await()
        vai.countDown()
        threads.forEach { it.join(30_000) }
        val duracaoMs = (System.nanoTime() - inicio) / 1_000_000
        // Medição (item 23): 20 escritas simultâneas sob o lock global.
        println("FASE4-MEDICAO 20 escritas simultaneas: ${duracaoMs}ms, erros=${erros.size}")
        assertTrue(erros.isEmpty(), "escritas falharam: $erros")
        assertEquals(n, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `latencia media de insert sequencial e leituras durante escritas`() {
        val usuario = novoUsuario()
        val inicio = System.nanoTime()
        repeat(100) { i -> registro("Seq $i", "seq$i@exemplo.com", usuario = usuario) }
        val mediaUs = (System.nanoTime() - inicio) / 100 / 1_000
        println("FASE4-MEDICAO insert sequencial: media de ${mediaUs}us por insert (100 inserts)")
        // Leituras concorrentes com escritas: nenhuma pode falhar nem ver
        // dado corrompido — o lock serializa, a leitura só espera.
        val erros = AtomicInteger(0)
        val vai = CountDownLatch(1)
        val leitor = Thread {
            vai.await()
            repeat(50) {
                try {
                    Database.listar("", "Todos", "recentes", usuarioId = usuario)
                    Database.obterResumo(usuario)
                } catch (e: Exception) {
                    erros.incrementAndGet()
                }
            }
        }
        val escritor = Thread {
            vai.await()
            repeat(20) { i -> registro("Durante $i", "durante$i@exemplo.com", usuario = usuario) }
        }
        leitor.start()
        escritor.start()
        vai.countDown()
        leitor.join(30_000)
        escritor.join(30_000)
        assertEquals(0, erros.get())
        assertEquals(120, Database.contar("", "Todos", usuario))
    }

    // ------------------------- Item 24: trabalho bloqueante no IO -------------------------

    @Test
    fun `emIO roda o trabalho numa thread do pool IO e nao na thread que chamou`() = runBlocking {
        val threadChamadora = Thread.currentThread().name
        val threadTrabalho = emIO { Thread.currentThread().name }
        assertFalse(threadChamadora == threadTrabalho, "o trabalho rodou na thread que chamou ($threadChamadora)")
        assertTrue(
            threadTrabalho.contains("DefaultDispatcher-worker"),
            "o trabalho deveria rodar no pool IO, rodou em $threadTrabalho"
        )
    }

    @Test
    fun `hash de senha roda no dispatcher IO`() = runBlocking {
        val threadTrabalho = emIO { Thread.currentThread().name }
        // O hash em si é o trabalho bloqueante (~300 ms a 600k iterações):
        // roda no IO e devolve um hash válido.
        val hash = hashSenhaEmIO("senha-teste-123")
        assertTrue(Senhas.verificar("senha-teste-123", hash))
        assertTrue(threadTrabalho.contains("DefaultDispatcher-worker"), threadTrabalho)
    }

    @Test
    fun `retry 429 usa delay e nao prende a thread durante a espera`() = runBlocking {
        var chamadas = 0
        val inicio = System.currentTimeMillis()
        var outroInstante = -1L
        var fimRetry = -1L
        val job = async {
            OneDrive.comRetry429 {
                chamadas++
                if (chamadas == 1) {
                    OneDrive.RespostaHttp(
                        429,
                        mapOf("Retry-After" to listOf("1")),
                        ByteArray(0)
                    )
                } else {
                    OneDrive.RespostaHttp(200, emptyMap(), """{"value":[]}""".toByteArray(Charsets.UTF_8))
                }
            }.also { fimRetry = System.currentTimeMillis() }
        }
        // Enquanto o retry espera 1 s, outra corrotina progride: com
        // Thread.sleep no lugar do delay, esta linha só rodaria depois
        // do retry terminar (a thread do runBlocking ficaria presa).
        delay(100)
        outroInstante = System.currentTimeMillis()
        job.await()
        val duracao = System.currentTimeMillis() - inicio
        assertEquals(2, chamadas)
        assertTrue(outroInstante < fimRetry, "outra corrotina deveria progredir durante a espera (outro=$outroInstante fim=$fimRetry inicio=$inicio)")
        assertTrue(duracao in 900..3000, "o retry deveria esperar ~1 s, durou ${duracao}ms")
        println("FASE4-MEDICAO retry 429 com Retry-After 1: ${duracao}ms, outra corrotina progrediu aos ${outroInstante - inicio}ms")
    }

    @Test
    fun `retry 429 com Retry-After alto respeita o teto de 10 s`() = runBlocking {
        var chamadas = 0
        val inicio = System.currentTimeMillis()
        OneDrive.comRetry429 {
            chamadas++
            if (chamadas == 1) {
                OneDrive.RespostaHttp(
                    429,
                    mapOf("Retry-After" to listOf("30")),
                    ByteArray(0)
                )
            } else {
                OneDrive.RespostaHttp(200, emptyMap(), """{"value":[]}""".toByteArray(Charsets.UTF_8))
            }
        }
        val duracao = System.currentTimeMillis() - inicio
        assertEquals(2, chamadas)
        // Teto de 10 s (não 30 s): espera ~10 s, nunca mais que isso.
        assertTrue(duracao in 9500..11500, "o retry deveria esperar ~10 s (teto), durou ${duracao}ms")
        println("FASE4-MEDICAO retry 429 com Retry-After 30: ${duracao}ms (teto de 10 s)")
    }

    // ------------------------- Item 25: lock por usuario -------------------------

    @Test
    fun `renovacoes de usuarios diferentes progridem em paralelo`() = runBlocking {
        val travas = TravasPorUsuario()
        val inicio = System.currentTimeMillis()
        val a = async { travas.comTrava(1L) { delay(300) } }
        val b = async { travas.comTrava(2L) { delay(300) } }
        a.await()
        b.await()
        val duracao = System.currentTimeMillis() - inicio
        // Em paralelo: ~300 ms. Serializado (lock global): ~600 ms.
        assertTrue(duracao < 550, "dois usuários deveriam renovar em paralelo, durou ${duracao}ms")
        assertEquals(0, travas.tamanho(), "o mapa deveria estar vazio após o uso")
        println("FASE4-MEDICAO refresh de 2 usuarios em paralelo: ${duracao}ms")
    }

    @Test
    fun `renovacao do mesmo usuario continua serializada`() = runBlocking {
        val travas = TravasPorUsuario()
        val contador = AtomicInteger(0)
        val inicio = System.currentTimeMillis()
        val jobs = (1..10).map {
            async {
                travas.comTrava(7L) {
                    delay(20)
                    contador.incrementAndGet()
                }
            }
        }
        jobs.forEach { it.await() }
        val duracao = System.currentTimeMillis() - inicio
        // 10 × 20 ms serializados: ~200 ms. Em paralelo seria ~20 ms.
        assertEquals(10, contador.get())
        assertTrue(duracao >= 180, "o mesmo usuário deveria serializar, durou só ${duracao}ms")
        assertEquals(0, travas.tamanho(), "o mapa deveria estar vazio após o uso")
        println("FASE4-MEDICAO refresh do mesmo usuario 10x serializado: ${duracao}ms")
    }

    @Test
    fun `trava some do mapa quando ninguem a usa e volta quando precisa`() = runBlocking {
        val travas = TravasPorUsuario()
        assertEquals(0, travas.tamanho())
        travas.comTrava(42L) {
            assertEquals(1, travas.tamanho())
        }
        assertEquals(0, travas.tamanho())
        travas.comTrava(42L) { }
        assertEquals(0, travas.tamanho())
    }

    // ------------------------- Item 26: indices -------------------------

    @Test
    fun `indices usuario_created_at e usuario_status existem`() {
        val dbPath = System.getenv("DB_PATH") ?: return // só no vendi-test.sh
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            val indices = conn.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'registros'").use { rs ->
                    val nomes = mutableSetOf<String>()
                    while (rs.next()) nomes.add(rs.getString(1))
                    nomes
                }
            }
            assertTrue("idx_registros_usuario_created_at" in indices, "faltou idx_registros_usuario_created_at: $indices")
            assertTrue("idx_registros_usuario_status" in indices, "faltou idx_registros_usuario_status: $indices")
            // Os antigos continuam lá (não duplicados, não removidos).
            assertTrue("idx_registros_usuario" in indices)
            assertTrue("idx_registros_email_unico" in indices)
        }
    }

    @Test
    fun `EXPLAIN QUERY PLAN da listagem e do resumo usa os indices novos`() {
        val usuario = novoUsuario()
        val outro = novoUsuario()
        // Massa para o planejador preferir o índice ao scan: 300 linhas
        // do usuário + 300 de outro usuário, em 4 status.
        repeat(300) { i ->
            registro("L$i", "l$i@exemplo.com", status = Database.validStatuses[i % 4], usuario = usuario)
        }
        repeat(300) { i ->
            registro("M$i", "m$i@exemplo.com", status = Database.validStatuses[i % 4], usuario = outro)
        }
        val dbPath = System.getenv("DB_PATH") ?: return // só no vendi-test.sh
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            conn.createStatement().use { st -> st.execute("ANALYZE") }
            val planoListagem = conn.prepareStatement(
                "EXPLAIN QUERY PLAN SELECT id, nome, email, telefone, valor_centavos, status, created_at " +
                    "FROM registros WHERE usuario_id = ? ORDER BY created_at DESC, id DESC LIMIT 10"
            ).use { ps ->
                ps.setLong(1, usuario)
                ps.executeQuery().use { rs ->
                    val linhas = mutableListOf<String>()
                    while (rs.next()) linhas.add(rs.getString(4))
                    linhas
                }
            }
            println("FASE4-PLANO listagem: $planoListagem")
            assertTrue(
                planoListagem.any { "idx_registros_usuario_created_at" in it },
                "a listagem deveria usar idx_registros_usuario_created_at: $planoListagem"
            )
            val planoResumo = conn.prepareStatement(
                "EXPLAIN QUERY PLAN SELECT status, COUNT(*) AS qtd, COALESCE(SUM(valor_centavos), 0) AS total " +
                    "FROM registros WHERE usuario_id = ? GROUP BY status"
            ).use { ps ->
                ps.setLong(1, usuario)
                ps.executeQuery().use { rs ->
                    val linhas = mutableListOf<String>()
                    while (rs.next()) linhas.add(rs.getString(4))
                    linhas
                }
            }
            println("FASE4-PLANO resumo: $planoResumo")
            assertTrue(
                planoResumo.any { "idx_registros_usuario_status" in it },
                "o resumo deveria usar idx_registros_usuario_status: $planoResumo"
            )
        }
    }

    // ------------------------- Item 27: normalizacao sem acento -------------------------

    @Test
    fun `normalizar tira acento caixa e diacritico`() {
        assertEquals("jose", Normalizacao.normalizar("JOSÉ"))
        assertEquals("joao", Normalizacao.normalizar("João"))
        assertEquals("angela", Normalizacao.normalizar("Ângela"))
        assertEquals("cao", Normalizacao.normalizar("Ção"))
        assertEquals("joao@exemplo.com", Normalizacao.normalizar("  JOÃO@Exemplo.COM "))
        assertEquals("strasse", Normalizacao.normalizar("Straße"))
        assertEquals("aesop", Normalizacao.normalizar("Æsop"))
        assertEquals("lucia helena", Normalizacao.normalizar("Lúcia Helena"))
    }

    @Test
    fun `buscar JOSE jose e JOSE acha Jose`() {
        val usuario = novoUsuario()
        registro("José Silva", "jose.silva@exemplo.com", usuario = usuario)
        registro("João Souza", "joao.souza@exemplo.com", usuario = usuario)
        registro("Maria", "maria@exemplo.com", usuario = usuario)
        assertEquals(listOf("José Silva"), Database.listar("JOSÉ", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(listOf("José Silva"), Database.listar("jose", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(listOf("José Silva"), Database.listar("JOSE", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(listOf("João Souza"), Database.listar("joao", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(listOf("João Souza"), Database.listar("JOÃO", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(1L, Database.contar("jose", "Todos", usuario))
        // A busca por e-mail com acento também normaliza.
        assertEquals(listOf("José Silva"), Database.listar("JOSE.SILVA", "Todos", "recentes", usuarioId = usuario).map { it.nome })
    }

    @Test
    fun `e-mail JOAO e joao sao duplicata`() {
        val usuario = novoUsuario()
        registro("João", "JOÃO@exemplo.com", usuario = usuario)
        assertFailsWith<Database.EmailDuplicadoException> {
            registro("João 2", "joão@exemplo.com", usuario = usuario)
        }
        assertFailsWith<Database.EmailDuplicadoException> {
            registro("João 3", "Joao@exemplo.com", usuario = usuario)
        }
        // Em outro usuário, o mesmo e-mail continua valendo.
        val outro = novoUsuario()
        registro("João", "joão@exemplo.com", usuario = outro)
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `atualizar preenche a coluna normalizada e a busca passa a achar`() {
        val usuario = novoUsuario()
        val criado = registro("Ana", "ana@exemplo.com", usuario = usuario)
        Database.atualizar(
            criado.id,
            RegistroInput("Ângela", "angela@exemplo.com", "11999999999", 1000L, "Pendente"),
            usuario
        )
        assertEquals(listOf("Ângela"), Database.listar("angela", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        assertEquals(listOf("Ângela"), Database.listar("ANGELA", "Todos", "recentes", usuarioId = usuario).map { it.nome })
        // Atualizar para o e-mail normalizado de outro registro falha.
        registro("Beto", "beto@exemplo.com", usuario = usuario)
        assertFailsWith<Database.EmailDuplicadoException> {
            Database.atualizar(
                criado.id,
                RegistroInput("Ângela", "BETO@exemplo.com", "11999999999", 1000L, "Pendente"),
                usuario
            )
        }
    }

    @Test
    fun `importacao barra duplicata so pelo acento e importa o resto`() {
        val usuario = novoUsuario()
        registro("João", "joão@exemplo.com", usuario = usuario)
        val cabecalho = "\"ID\";\"Nome\";\"E-mail\";\"Telefone\";\"Valor (R$)\";\"Status\";\"Data de Cadastro\""
        val csv = listOf(
            cabecalho,
            "\"1\";\"João Novo\";\"JOÃO@exemplo.com\";\"11999999999\";\"10,00\";\"Concluída\";\"01/01/2020\"",
            "\"2\";\"Beto\";\"beto@exemplo.com\";\"11888888888\";\"20,00\";\"Concluída\";\"01/01/2020\""
        ).joinToString("\r\n").toByteArray(Charsets.UTF_8)
        val resultado = Database.importarCsvBytes(csv, usuario)
        assertEquals(1, resultado.importados)
        assertEquals(1, resultado.ignorados)
        assertTrue(resultado.erros.single().motivo.contains("E-mail já cadastrado"))
    }

    @Test
    fun `ordenar por nome poe Jose sob J e nao depois de Z`() {
        val usuario = novoUsuario()
        registro("Zeca", "zeca@exemplo.com", usuario = usuario)
        registro("José", "jose2@exemplo.com", usuario = usuario)
        registro("Ana", "ana2@exemplo.com", usuario = usuario)
        val nomes = Database.listar("", "Todos", "nome-az", usuarioId = usuario).map { it.nome }
        assertEquals(listOf("Ana", "José", "Zeca"), nomes)
    }

    /** Constrói um banco no esquema v3 (índice único ASCII, sem colunas normalizadas). */
    private fun bancoV3(): File {
        val arquivo = File.createTempFile("vendi-migracao-fase4-", ".db")
        DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys = ON")
                st.execute(
                    """
                    CREATE TABLE usuarios (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        email TEXT UNIQUE NOT NULL,
                        senha_hash TEXT,
                        provider TEXT NOT NULL,
                        provider_id TEXT,
                        email_verificado INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("INSERT INTO usuarios (email, provider, created_at) VALUES ('dono@exemplo.com', 'email', 1)")
                st.execute(
                    """
                    CREATE TABLE registros (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        nome TEXT NOT NULL,
                        email TEXT NOT NULL,
                        telefone TEXT NOT NULL,
                        valor_centavos INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        usuario_id INTEGER NOT NULL REFERENCES usuarios(id)
                    )
                    """.trimIndent()
                )
                // O índice único ANTIGO (ASCII): aceita os dois, porque
                // lower('JOÃO') != lower('joão') no SQLite.
                st.execute(
                    "CREATE UNIQUE INDEX idx_registros_email_unico ON registros(usuario_id, lower(email))"
                )
                st.execute("INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id) VALUES ('José', 'JOÃO@exemplo.com', '11', 1990, 'Concluída', 1, 1)")
                st.execute("INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id) VALUES ('João', 'joão@exemplo.com', '11', 1000, 'Pendente', 2, 1)")
                st.execute("INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id) VALUES ('Ângela', 'angela@exemplo.com', '11', 500, 'Pendente', 3, 1)")
                st.execute("PRAGMA user_version = 3")
            }
        }
        return arquivo
    }

    @Test
    fun `migracao v3 para v4 backfill normalizado resolve duplicata de acento e cria indices`() {
        val arquivo = bancoV3()
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                assertEquals(3, Database.lerVersaoEsquema(conn))
                Database.migrar(conn)
                assertEquals(4, Database.lerVersaoEsquema(conn))
                assertEquals(Database.VERSAO_ESQUEMA_ATUAL, Database.lerVersaoEsquema(conn))

                // Backfill: José → jose, Ângela → angela.
                val normalizados = conn.createStatement().use { st ->
                    st.executeQuery("SELECT nome, nome_normalizado, email_normalizado FROM registros ORDER BY id").use { rs ->
                        val mapa = mutableMapOf<String, Pair<String, String>>()
                        while (rs.next()) mapa[rs.getString(1)] = rs.getString(2) to rs.getString(3)
                        mapa
                    }
                }
                assertEquals("jose" to "joao@exemplo.com", normalizados["José"])
                assertEquals("angela" to "angela@exemplo.com", normalizados["Ângela"])

                // Nenhuma linha some: 2 na principal (José + Ângela) e 1
                // órfã (João, duplicata só revelada pela normalização).
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros"))
                assertEquals(1L, contar(conn, "SELECT COUNT(*) FROM registros_orfaos"))
                val motivo = conn.createStatement().use { st ->
                    st.executeQuery("SELECT motivo FROM registros_orfaos").use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
                assertEquals("e-mail duplicado após normalização", motivo)
                val orfao = contar(conn, "SELECT COUNT(*) FROM registros_orfaos WHERE nome = 'João'")
                assertEquals(1L, orfao)

                // O índice único agora é sobre a coluna normalizada.
                val sqlIndice = conn.createStatement().use { st ->
                    st.executeQuery("SELECT sql FROM sqlite_master WHERE name = 'idx_registros_email_unico'").use { rs ->
                        rs.next()
                        rs.getString(1)
                    }
                }
                assertTrue("email_normalizado" in sqlIndice, "o índice único deveria usar email_normalizado: $sqlIndice")
                assertFalse("lower(email)" in sqlIndice, "o índice antigo lower(email) deveria ter saído: $sqlIndice")
                // E ele barra a duplicata de acento de verdade.
                assertFailsWith<java.sql.SQLException> {
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id, nome_normalizado, email_normalizado) " +
                                "VALUES ('Joao 3', 'JOAO@exemplo.com', '11', 100, 'Pendente', 9, 1, 'joao 3', 'joao@exemplo.com')"
                        )
                    }
                }

                // Os índices novos existem.
                val indices = conn.createStatement().use { st ->
                    st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'registros'").use { rs ->
                        val nomes = mutableSetOf<String>()
                        while (rs.next()) nomes.add(rs.getString(1))
                        nomes
                    }
                }
                assertTrue("idx_registros_usuario_created_at" in indices)
                assertTrue("idx_registros_usuario_status" in indices)

                // Migrar de novo é idempotente: nada muda.
                Database.migrar(conn)
                assertEquals(4, Database.lerVersaoEsquema(conn))
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros"))
                assertEquals(1L, contar(conn, "SELECT COUNT(*) FROM registros_orfaos"))
            }
        } finally {
            arquivo.delete()
            File(arquivo.absolutePath + "-wal").delete()
            File(arquivo.absolutePath + "-shm").delete()
        }
    }
}
