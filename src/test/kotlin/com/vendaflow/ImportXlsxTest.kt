package com.vendaflow

import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes da importação de .xlsx (OneDrive, via
 * [Database.importarXlsxBytes] e [XlsxUtils.lerPlanilha]) e da tabela
 * `conexoes_microsoft`. A rota HTTP em si é coberta pelo e2e local
 * (auth 401, sem conexão 401); aqui vão a lógica e os limites. Os
 * testes de banco usam o DB_PATH definido na hora de rodar o JUnit (um
 * arquivo temporário), com e-mails únicos por teste — nunca tocam no
 * banco de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ImportXlsxTest {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("xlsx-import-${System.nanoTime()}@exemplo.com", "hash-teste")

    private fun xlsxComLinhas(vararg linhas: List<Any?>): ByteArray {
        val cabecalho = listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro")
        XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("Registros")
            val linhaCabecalho = sheet.createRow(0)
            cabecalho.forEachIndexed { i, nome -> linhaCabecalho.createCell(i).setCellValue(nome) }
            linhas.forEachIndexed { indice, valores ->
                val linha = sheet.createRow(indice + 1)
                valores.forEachIndexed { i, valor ->
                    val celula = linha.createCell(i)
                    when (valor) {
                        is String -> celula.setCellValue(valor)
                        is Double -> celula.setCellValue(valor)
                        is Int -> celula.setCellValue(valor.toDouble())
                        null -> celula.setCellValue("")
                    }
                }
            }
            val saida = ByteArrayOutputStream()
            wb.write(saida)
            return saida.toByteArray()
        }
    }

    private fun linhaValida(
        nome: String = "Ana",
        email: String = "ana@exemplo.com",
        telefone: String = "11999999999",
        valor: Any? = 1234.56,
        status: String = "Concluída"
    ): List<Any?> = listOf(999, nome, email, telefone, valor, status, "01/01/2020")

    // ------------------------- Leitura do .xlsx -------------------------

    @Test
    fun `lerPlanilha devolve cabecalho e linhas como texto`() {
        val bytes = xlsxComLinhas(
            linhaValida(),
            linhaValida("Beto", "beto@exemplo.com", "11888888888", 100.0, "Pendente")
        )
        val linhas = XlsxUtils.lerPlanilha(bytes)
        assertEquals(3, linhas.size)
        assertEquals(
            listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro"),
            linhas[0]
        )
        assertEquals("Ana", linhas[1][1])
        assertEquals("1234.56", linhas[1][4])
        assertEquals("100", linhas[2][4])
    }

    @Test
    fun `lerPlanilha ignora linhas totalmente vazias`() {
        val bytes = xlsxComLinhas(linhaValida(), listOf(null, null, null, null, null, null, null))
        val linhas = XlsxUtils.lerPlanilha(bytes)
        assertEquals(2, linhas.size)
    }

    // ------------------------- Round-trip exportar → importar -------------------------

    @Test
    fun `round-trip exportar xlsx e importar no mesmo formato`() {
        val origem = novoUsuario()
        val destino = novoUsuario()
        Database.inserir(RegistroInput("Ana", "ana@exemplo.com", "11999999999", 1234.56, "Concluída"), origem)
        Database.inserir(RegistroInput("Beto", "beto@exemplo.com", "11888888888", 100.0, "Pendente"), origem)

        val exportado = Database.exportarXlsxBytes(origem)
        // O .xlsx é um zip (magic number PK).
        assertEquals(0x50, exportado[0].toInt() and 0xFF)
        assertEquals(0x4B, exportado[1].toInt() and 0xFF)

        val resultado = Database.importarXlsxBytes(exportado, destino)
        assertEquals(2, resultado.importados)
        assertEquals(0, resultado.ignorados)
        val importados = Database.listar("", "Todos", "nome-az", usuarioId = destino)
        assertEquals(listOf("Ana", "Beto"), importados.map { it.nome })
        assertEquals(1234.56, importados.first { it.nome == "Ana" }.valor, 0.001)
        // ID e data do arquivo são ignorados: ID novo e data atual.
        assertTrue(importados.all { it.id != 999L })
    }

    @Test
    fun `previa do xlsx nao importa nada`() {
        val destino = novoUsuario()
        val bytes = xlsxComLinhas(linhaValida(), linhaValida("Beto", "beto@exemplo.com"))
        val previa = Database.preverImportacaoXlsxBytes(bytes, destino, "registros.xlsx", "item-1")
        assertEquals("xlsx", previa.formato)
        assertEquals("registros.xlsx", previa.nomeArquivo)
        assertEquals("item-1", previa.itemId)
        assertEquals(2, previa.totalLinhas)
        assertEquals(2, previa.validas)
        assertEquals(0, previa.invalidas)
        assertEquals(0, Database.listar("", "Todos", "recentes", usuarioId = destino).size)
    }

    // ------------------------- Importação parcial -------------------------

    @Test
    fun `linhas invalidas do xlsx sao puladas e reportadas`() {
        val usuario = novoUsuario()
        val resultado = Database.importarXlsxBytes(
            xlsxComLinhas(
                linhaValida(),
                linhaValida("Beto", "nao-e-email"),
                linhaValida("Cid", "cid@exemplo.com", valor = -5.0),
                linhaValida("Duda", "duda@exemplo.com", status = "Inventado")
            ),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(3, resultado.ignorados)
        assertEquals(listOf(3, 4, 5), resultado.erros.map { it.linha })
    }

    @Test
    fun `email duplicado no xlsx e erro da linha`() {
        val usuario = novoUsuario()
        Database.inserir(RegistroInput("Zé", "ze@exemplo.com", "11777777777", 10.0, "Concluída"), usuario)
        val resultado = Database.importarXlsxBytes(
            xlsxComLinhas(
                linhaValida(),
                linhaValida("Ana 2", "ana@exemplo.com"),
                linhaValida("Zé 2", "ze@exemplo.com")
            ),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(2, resultado.ignorados)
    }

    @Test
    fun `xlsx com mais de 5000 linhas responde 413`() {
        val usuario = novoUsuario()
        val linhas = (1..5001).map { i ->
            linhaValida("Pessoa $i", "pessoa$i@exemplo.com")
        }
        val bytes = xlsxComLinhas(*linhas.toTypedArray())
        val erro = assertFailsWith<Database.CsvImportInvalido> {
            Database.importarXlsxBytes(bytes, usuario)
        }
        assertEquals(413, erro.httpStatus)
    }

    @Test
    fun `xlsx vazio ou ilegivel responde 400`() {
        val usuario = novoUsuario()
        assertFailsWith<Database.CsvImportInvalido> {
            Database.importarXlsxBytes("nao-e-um-xlsx".toByteArray(Charsets.UTF_8), usuario)
        }
        XSSFWorkbook().use { wb ->
            wb.createSheet("Registros")
            val saida = ByteArrayOutputStream()
            wb.write(saida)
            assertFailsWith<Database.CsvImportInvalido> {
                Database.importarXlsxBytes(saida.toByteArray(), usuario)
            }
        }
    }

    // ------------------------- Tabela conexoes_microsoft -------------------------

    @Test
    fun `salvar buscar atualizar e remover conexao do OneDrive`() {
        val usuario = novoUsuario()
        assertNull(Database.buscarConexaoMicrosoft(usuario))

        Database.salvarConexaoMicrosoft(
            usuario, "ms-123", "elison@outlook.com", "v1\$iv\$cifra", System.currentTimeMillis() + 3600_000
        )
        val conexao = Database.buscarConexaoMicrosoft(usuario)!!
        assertEquals("ms-123", conexao.microsoftUserId)
        assertEquals("elison@outlook.com", conexao.emailMicrosoft)
        assertEquals("v1\$iv\$cifra", conexao.refreshTokenCriptografado)

        // Salvar de novo substitui (uma conexão por usuário).
        Database.salvarConexaoMicrosoft(
            usuario, "ms-123", "elison@outlook.com", "v1\$iv2\$cifra2", System.currentTimeMillis() + 7200_000
        )
        assertEquals("v1\$iv2\$cifra2", Database.buscarConexaoMicrosoft(usuario)!!.refreshTokenCriptografado)

        // Rotação do refresh.
        Database.atualizarRefreshMicrosoft(usuario, "v1\$iv3\$cifra3", System.currentTimeMillis() + 3600_000)
        assertEquals("v1\$iv3\$cifra3", Database.buscarConexaoMicrosoft(usuario)!!.refreshTokenCriptografado)

        Database.removerConexaoMicrosoft(usuario)
        assertNull(Database.buscarConexaoMicrosoft(usuario))
    }
}
