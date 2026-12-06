package com.vendaflow

import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Testes da FASE 3 da auditoria — dados e lógica (itens 15–22).
 * Segue o padrão dos outros testes: DB_PATH temporário, nunca o banco
 * de produção; e-mails únicos por teste. A migração (itens 20–21) usa
 * um arquivo temporário próprio, construído à mão no esquema antigo.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DadosLogicaFase3Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("fase3-${System.nanoTime()}@exemplo.com", "hash-teste")

    private fun registro(
        nome: String,
        email: String,
        valorCentavos: Long,
        status: String,
        usuario: Long
    ) = Database.inserir(RegistroInput(nome, email, "11999999999", valorCentavos, status), usuario)

    // ------------------------- Item 15: dinheiro em centavos -------------------------

    @Test
    fun `paraCentavos arredonda meio para cima sobre o decimal`() {
        assertEquals(1990L, Dinheiro.paraCentavos(19.90))
        assertEquals(10L, Dinheiro.paraCentavos(0.10))
        assertEquals(20L, Dinheiro.paraCentavos(0.20))
        assertEquals(123456L, Dinheiro.paraCentavos(1234.56))
        assertEquals(99999999L, Dinheiro.paraCentavos(999999.99))
        // 2.675: o double é 2.67499999..., mas o decimal que ele
        // representa é 2.675 — meio para cima dá 268, não 267.
        assertEquals(268L, Dinheiro.paraCentavos(2.675))
        assertEquals(0L, Dinheiro.paraCentavos(0.0))
    }

    @Test
    fun `formatarPtBr formata centavos sem passar por Double`() {
        assertEquals("19,90", Dinheiro.formatarPtBr(1990L))
        assertEquals("0,10", Dinheiro.formatarPtBr(10L))
        assertEquals("0,00", Dinheiro.formatarPtBr(0L))
        assertEquals("1234,56", Dinheiro.formatarPtBr(123456L))
        assertEquals("999999,99", Dinheiro.formatarPtBr(99999999L))
    }

    @Test
    fun `soma de 0,10 com 0,20 e exata em centavos`() {
        val usuario = novoUsuario()
        registro("A", "a10@exemplo.com", 10L, "Concluída", usuario)
        registro("B", "b20@exemplo.com", 20L, "Concluída", usuario)
        val resumo = Database.obterResumo(usuario)
        assertEquals(30L, resumo.somaGeral)
        assertEquals(30L, resumo.receitaConcluida)
        // Em Double, 0.10 + 0.20 seria 0.30000000000000004.
        assertEquals(15L, resumo.ticketMedio)
    }

    @Test
    fun `ida e volta com valores reais nao exatos em binario`() {
        val usuario = novoUsuario()
        val valores = listOf(1990L, 10L, 20L, 123456L, 99999999L, 1L)
        valores.forEachIndexed { i, centavos ->
            registro("V$i", "v$i@exemplo.com", centavos, "Concluída", usuario)
        }
        val lidos = Database.listar("", "Todos", "nome-az", usuarioId = usuario).map { it.valor }
        assertEquals(valores.sorted(), lidos.sorted())
        // Edição mantém os centavos exatos.
        val primeiro = Database.listar("", "Todos", "nome-az", usuarioId = usuario).first()
        val atualizado = Database.atualizar(
            primeiro.id,
            RegistroInput(primeiro.nome, primeiro.email, primeiro.telefone, 1990L, "Concluída"),
            usuario
        )!!
        assertEquals(1990L, atualizado.valor)
    }

    @Test
    fun `exportar CSV formata centavos em pt-BR e reimportar devolve os mesmos centavos`() {
        val origem = novoUsuario()
        val destino = novoUsuario()
        registro("Ana", "ana@exemplo.com", 1990L, "Concluída", origem)
        registro("Beto", "beto@exemplo.com", 10L, "Pendente", origem)
        val csv = Database.exportarCsvBytes(origem).toString(Charsets.UTF_8)
        assertTrue(csv.contains("\"19,90\""), "CSV deveria ter 19,90: $csv")
        assertTrue(csv.contains("\"0,10\""), "CSV deveria ter 0,10: $csv")
        val resultado = Database.importarCsvBytes(csv.toByteArray(Charsets.UTF_8), destino)
        assertEquals(2, resultado.importados)
        assertEquals(0, resultado.ignorados)
        val valores = Database.listar("", "Todos", "nome-az", usuarioId = destino).map { it.valor }
        assertEquals(listOf(10L, 1990L), valores.sorted())
    }

    @Test
    fun `exportar xlsx grava o numero exato em reais a partir dos centavos`() {
        val usuario = novoUsuario()
        registro("Ana", "ana@exemplo.com", 1990L, "Concluída", usuario)
        val bytes = Database.exportarXlsxBytes(usuario)
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val linha = wb.getSheet("Registros").getRow(1)
            // Delta 0: o número gravado é exatamente o double de 19.9.
            assertEquals(19.9, linha.getCell(4).numericCellValue, 0.0)
        }
    }

    // ------------------------- Item 16: formatos ambiguos -------------------------

    @Test
    fun `importacao recusa valor ambiguo como erro da linha e importa o resto`() {
        val usuario = novoUsuario()
        val cabecalho = "\"ID\";\"Nome\";\"E-mail\";\"Telefone\";\"Valor (R$)\";\"Status\";\"Data de Cadastro\""
        val csv = listOf(
            cabecalho,
            "\"1\";\"Ana\";\"ana@exemplo.com\";\"11999999999\";\"1,234.56\";\"Concluída\";\"01/01/2020\"",
            "\"2\";\"Beto\";\"beto@exemplo.com\";\"11888888888\";\"1.234,56\";\"Concluída\";\"01/01/2020\""
        ).joinToString("\r\n").toByteArray(Charsets.UTF_8)
        val resultado = Database.importarCsvBytes(csv, usuario)
        assertEquals(1, resultado.importados)
        assertEquals(1, resultado.ignorados)
        assertEquals(2, resultado.erros.single().linha)
        assertTrue(resultado.erros.single().motivo.contains("Valor inválido"))
        assertEquals(123456L, Database.listar("", "Todos", "recentes", usuarioId = usuario).single().valor)
    }

    // ------------------------- Itens 17 e 18: ticket medio e faturamento -------------------------

    @Test
    fun `resumo exclui canceladas do ticket medio e inclui no faturamento bruto`() {
        val usuario = novoUsuario()
        registro("A", "a@exemplo.com", 10000L, "Concluída", usuario)
        registro("B", "b@exemplo.com", 20000L, "Concluída", usuario)
        registro("C", "c@exemplo.com", 5000L, "Pendente", usuario)
        registro("D", "d@exemplo.com", 99999L, "Cancelada", usuario)
        val resumo = Database.obterResumo(usuario)
        // Ticket médio: (10000 + 20000 + 5000) / 3 = 11666,67 → 11667.
        assertEquals(11667L, resumo.ticketMedio)
        // Faturamento bruto: inclui a Cancelada de 99999.
        assertEquals(134999L, resumo.somaGeral)
        assertEquals(30000L, resumo.receitaConcluida)
        assertEquals(2, resumo.qtdConcluida)
        assertEquals(4, resumo.totalRegistros)
        assertEquals(99999L, resumo.porStatus.first { it.status == "Cancelada" }.totalValor)
    }

    @Test
    fun `resumo sem registros tem ticket medio zero`() {
        val usuario = novoUsuario()
        val resumo = Database.obterResumo(usuario)
        assertEquals(0L, resumo.ticketMedio)
        assertEquals(0L, resumo.somaGeral)
        assertEquals(0, resumo.totalRegistros)
    }

    @Test
    fun `resumo so com canceladas tem ticket medio zero mas soma bruta cheia`() {
        val usuario = novoUsuario()
        registro("D", "d@exemplo.com", 5000L, "Cancelada", usuario)
        val resumo = Database.obterResumo(usuario)
        assertEquals(0L, resumo.ticketMedio)
        assertEquals(5000L, resumo.somaGeral)
    }

    // ------------------------- Item 19: e-mail unico -------------------------

    @Test
    fun `inserir o mesmo e-mail duas vezes so vinga uma`() {
        val usuario = novoUsuario()
        registro("Ana", "ana@exemplo.com", 1000L, "Pendente", usuario)
        assertFailsWith<Database.EmailDuplicadoException> {
            registro("Ana 2", "ana@exemplo.com", 2000L, "Pendente", usuario)
        }
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `e-mail com caixa diferente e duplicata`() {
        val usuario = novoUsuario()
        registro("Joao", "Joao@exemplo.com", 1000L, "Pendente", usuario)
        assertFailsWith<Database.EmailDuplicadoException> {
            registro("Joao 2", "joao@exemplo.com", 2000L, "Pendente", usuario)
        }
    }

    @Test
    fun `mesmo e-mail em outro usuario nao e duplicata`() {
        val a = novoUsuario()
        val b = novoUsuario()
        registro("Ana", "ana@exemplo.com", 1000L, "Pendente", a)
        registro("Ana", "ana@exemplo.com", 1000L, "Pendente", b)
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = a).size)
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = b).size)
    }

    @Test
    fun `atualizar para o e-mail de outro registro do mesmo usuario falha`() {
        val usuario = novoUsuario()
        val a = registro("Ana", "ana@exemplo.com", 1000L, "Pendente", usuario)
        registro("Beto", "beto@exemplo.com", 1000L, "Pendente", usuario)
        assertFailsWith<Database.EmailDuplicadoException> {
            Database.atualizar(
                a.id,
                RegistroInput("Ana", "beto@exemplo.com", "11999999999", 1000L, "Pendente"),
                usuario
            )
        }
        // Trocar só a caixa do próprio e-mail continua valendo.
        val atualizado = Database.atualizar(
            a.id,
            RegistroInput("Ana", "ANA@exemplo.com", "11999999999", 1000L, "Pendente"),
            usuario
        )!!
        assertEquals("ANA@exemplo.com", atualizado.email)
    }

    @Test
    fun `dois INSERTs concorrentes com o mesmo e-mail so um vinga`() {
        val usuario = novoUsuario()
        val prontos = CountDownLatch(2)
        val vai = CountDownLatch(1)
        val sucessos = AtomicInteger(0)
        val duplicatas = AtomicInteger(0)
        val threads = (1..2).map { i ->
            Thread {
                prontos.countDown()
                vai.await()
                try {
                    registro("Concorrente $i", "corrente@exemplo.com", 1000L, "Pendente", usuario)
                    sucessos.incrementAndGet()
                } catch (e: Database.EmailDuplicadoException) {
                    duplicatas.incrementAndGet()
                }
            }.also { it.start() }
        }
        prontos.await()
        vai.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals(1, sucessos.get())
        assertEquals(1, duplicatas.get())
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `duas importacoes concorrentes do mesmo arquivo nao duplicam nem abortam o lote`() {
        val usuario = novoUsuario()
        val cabecalho = "\"ID\";\"Nome\";\"E-mail\";\"Telefone\";\"Valor (R$)\";\"Status\";\"Data de Cadastro\""
        val csv = listOf(
            cabecalho,
            "\"1\";\"Ana\";\"ana@exemplo.com\";\"11999999999\";\"10,00\";\"Concluída\";\"01/01/2020\"",
            "\"2\";\"Beto\";\"beto@exemplo.com\";\"11888888888\";\"20,00\";\"Concluída\";\"01/01/2020\""
        ).joinToString("\r\n").toByteArray(Charsets.UTF_8)
        val prontos = CountDownLatch(2)
        val vai = CountDownLatch(1)
        val importados = AtomicInteger(0)
        val threads = (1..2).map {
            Thread {
                prontos.countDown()
                vai.await()
                // Não pode lançar: a duplicata da corrida vira erro de linha.
                importados.addAndGet(Database.importarCsvBytes(csv, usuario).importados)
            }.also { it.start() }
        }
        prontos.await()
        vai.countDown()
        threads.forEach { it.join(10_000) }
        assertEquals(2, importados.get())
        assertEquals(2, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    // ------------------------- Itens 20 e 21: migracao e orfaos -------------------------

    /** Constrói um banco no esquema ANTIGO (valor REAL, usuario_id anulável, sem versão). */
    private fun bancoAntigo(): File {
        val arquivo = File.createTempFile("vendi-migracao-fase3-", ".db")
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
                        valor REAL NOT NULL,
                        status TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        usuario_id INTEGER
                    )
                    """.trimIndent()
                )
                // 19.90 e 0.10: valores que em binário não são exatos.
                st.execute("INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES ('Ana', 'ana@exemplo.com', '11', 19.90, 'Concluída', 1, 1)")
                st.execute("INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES ('Beto', 'beto@exemplo.com', '11', 0.10, 'Pendente', 2, 1)")
                // Sem dono: vira órfão, não some.
                st.execute("INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES ('Orfao', 'orfao@exemplo.com', '11', 0.20, 'Pendente', 3, NULL)")
                // Duplicata legada do e-mail da Ana: vira órfã, não some.
                st.execute("INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES ('Duplicado', 'ana@exemplo.com', '11', 5.0, 'Pendente', 4, 1)")
            }
        }
        return arquivo
    }

    private fun contar(conn: java.sql.Connection, sql: String): Long =
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    @Test
    fun `migracao de banco antigo aplica em ordem e nao perde nenhuma linha`() {
        val arquivo = bancoAntigo()
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                Database.migrar(conn)
                assertEquals(Database.VERSAO_ESQUEMA_ATUAL, Database.lerVersaoEsquema(conn))

                // A coluna antiga saiu de uso e a nova tem os centavos certos.
                val colunas = conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA table_info(registros)").use { rs ->
                        val nomes = mutableListOf<String>()
                        while (rs.next()) nomes.add(rs.getString("name"))
                        nomes
                    }
                }
                assertTrue("valor" !in colunas, "a coluna valor REAL deveria ter saído")
                assertTrue("valor_centavos" in colunas)

                // Centavos: 19.90 → 1990, 0.10 → 10 (não 9 nem 11).
                val centavos = conn.createStatement().use { st ->
                    st.executeQuery("SELECT nome, valor_centavos FROM registros ORDER BY id").use { rs ->
                        val mapa = mutableMapOf<String, Long>()
                        while (rs.next()) mapa[rs.getString(1)] = rs.getLong(2)
                        mapa
                    }
                }
                assertEquals(1990L, centavos["Ana"])
                assertEquals(10L, centavos["Beto"])

                // Nenhuma linha some: 2 na principal + 2 órfãs = 4.
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros"))
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros_orfaos"))
                val motivos = conn.createStatement().use { st ->
                    st.executeQuery("SELECT nome, motivo FROM registros_orfaos ORDER BY id").use { rs ->
                        val mapa = mutableMapOf<String, String>()
                        while (rs.next()) mapa[rs.getString(1)] = rs.getString(2)
                        mapa
                    }
                }
                assertEquals("usuario_id NULL", motivos["Orfao"])
                assertEquals("e-mail duplicado", motivos["Duplicado"])
                // O órfão levou os centavos dele (0.20 → 20).
                assertEquals(
                    20L,
                    contar(conn, "SELECT valor_centavos FROM registros_orfaos WHERE nome = 'Orfao'")
                )

                // usuario_id agora é NOT NULL.
                val notNull = conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA table_info(registros)").use { rs ->
                        var resultado = false
                        while (rs.next()) {
                            if (rs.getString("name") == "usuario_id") resultado = rs.getInt("notnull") == 1
                        }
                        resultado
                    }
                }
                assertTrue(notNull, "usuario_id deveria ser NOT NULL após a migração")

                // FK ligada: registro com usuário inexistente falha.
                assertFailsWith<java.sql.SQLException> {
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id) " +
                                "VALUES ('Fantasma', 'fantasma@exemplo.com', '11', 100, 'Pendente', 9, 999999)"
                        )
                    }
                }
                // NOT NULL: registro sem usuário falha.
                assertFailsWith<java.sql.SQLException> {
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id) " +
                                "VALUES ('SemDono', 'semdono@exemplo.com', '11', 100, 'Pendente', 9, NULL)"
                        )
                    }
                }
                // Migrar de novo é idempotente: nada muda.
                Database.migrar(conn)
                assertEquals(Database.VERSAO_ESQUEMA_ATUAL, Database.lerVersaoEsquema(conn))
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros"))
                assertEquals(2L, contar(conn, "SELECT COUNT(*) FROM registros_orfaos"))
            }
        } finally {
            arquivo.delete()
        }
    }

    @Test
    fun `banco novo ja nasce na versao atual`() {
        val dbPath = System.getenv("DB_PATH") ?: return // só no vendi-test.sh
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            assertEquals(Database.VERSAO_ESQUEMA_ATUAL, Database.lerVersaoEsquema(conn))
        }
    }

    // ------------------------- Item 22: paginacao com total -------------------------

    @Test
    fun `listarPagina devolve o total filtrado e a pagina certa`() {
        val usuario = novoUsuario()
        registro("Ana", "ana@exemplo.com", 1000L, "Concluída", usuario)
        registro("Beto", "beto@exemplo.com", 1000L, "Concluída", usuario)
        registro("Cid", "cid@exemplo.com", 1000L, "Pendente", usuario)
        registro("Duda", "duda@exemplo.com", 1000L, "Pendente", usuario)
        registro("Elisa", "elisa@exemplo.com", 1000L, "Cancelada", usuario)

        val p1 = Database.listarPagina("", "Todos", "recentes", Paginacao(1, 2), usuario)
        assertEquals(5L, p1.total)
        assertEquals(2, p1.registros.size)
        assertEquals(1, p1.page)
        assertEquals(2, p1.limit)

        val p3 = Database.listarPagina("", "Todos", "recentes", Paginacao(3, 2), usuario)
        assertEquals(5L, p3.total)
        assertEquals(1, p3.registros.size)

        // O total respeita o filtro de status...
        val concluidas = Database.listarPagina("", "Concluída", "recentes", Paginacao(1, 10), usuario)
        assertEquals(2L, concluidas.total)
        assertEquals(2, concluidas.registros.size)
        // ...e a busca.
        val busca = Database.listarPagina("ana", "Todos", "recentes", Paginacao(1, 10), usuario)
        assertEquals(1L, busca.total)
        assertEquals("Ana", busca.registros.single().nome)
        // A contagem direta bate com a da página.
        assertEquals(5L, Database.contar("", "Todos", usuario))
        assertEquals(2L, Database.contar("", "Concluída", usuario))
        assertEquals(1L, Database.contar("ana", "Todos", usuario))
    }

    @Test
    fun `ultima pagina exatamente cheia ainda tem total certo`() {
        // A heurística antiga ("veio cheio = tem mais") errava aqui: 4
        // registros com limit 2 — a página 2 vem cheia, mas não há p. 3.
        val usuario = novoUsuario()
        repeat(4) { i -> registro("P$i", "p$i@exemplo.com", 1000L, "Pendente", usuario) }
        val p2 = Database.listarPagina("", "Todos", "recentes", Paginacao(2, 2), usuario)
        assertEquals(4L, p2.total)
        assertEquals(2, p2.registros.size)
        val p3 = Database.listarPagina("", "Todos", "recentes", Paginacao(3, 2), usuario)
        assertEquals(4L, p3.total)
        assertEquals(0, p3.registros.size)
    }
}
