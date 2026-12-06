package com.vendaflow

import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Testes da exportação para Excel (.xlsx) de verdade
 * (GET /api/exportar-xlsx, via [Database.exportarXlsxBytes]). O arquivo
 * gerado é lido de volta com o Apache POI: cabeçalho, valores e tipos
 * (número e data de verdade, não texto). Os testes de banco usam o
 * DB_PATH definido na hora de rodar o JUnit (um arquivo temporário),
 * com e-mails únicos por teste — nunca tocam no banco de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class XlsxTest {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("xlsx-${System.nanoTime()}@exemplo.com", "hash-teste")

    @Test
    fun `gera xlsx com cabecalho valores e tipos certos`() {
        val usuario = novoUsuario()
        Database.inserir(RegistroInput("Ana", "ana@exemplo.com", "11999999999", 123456L, "Concluída"), usuario)
        Database.inserir(RegistroInput("Beto", "beto@exemplo.com", "11888888888", 10000L, "Pendente"), usuario)

        val bytes = Database.exportarXlsxBytes(usuario)

        // Magic number PK (o .xlsx é um zip).
        assertEquals(0x50, bytes[0].toInt() and 0xFF)
        assertEquals(0x4B, bytes[1].toInt() and 0xFF)

        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheet("Registros")
            val cabecalho = sheet.getRow(0)
            assertEquals(
                listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro"),
                (0..6).map { cabecalho.getCell(it).stringCellValue }
            )
            // Cabeçalho em negrito, texto branco sobre o índigo da marca.
            val estiloCabecalho = cabecalho.getCell(0).cellStyle
            assertTrue(estiloCabecalho.font.bold)
            val corFundo = estiloCabecalho.fillForegroundColorColor as XSSFColor
            assertTrue(corFundo.rgb.contentEquals(byteArrayOf(0x4F, 0x46, 0xE5.toByte())))

            // Linhas por nome (a ordem é por data decrescente, não garantida aqui).
            val porNome = (1..2).associate { i ->
                val linha = sheet.getRow(i)
                linha.getCell(1).stringCellValue to linha
            }
            val ana = porNome.getValue("Ana")
            assertEquals("ana@exemplo.com", ana.getCell(2).stringCellValue)
            assertEquals(CellType.NUMERIC, ana.getCell(4).cellType)
            assertEquals(1234.56, ana.getCell(4).numericCellValue, 0.001)
            assertEquals("Concluída", ana.getCell(5).stringCellValue)
            assertTrue(DateUtil.isCellDateFormatted(ana.getCell(6)))

            val beto = porNome.getValue("Beto")
            assertEquals(100.0, beto.getCell(4).numericCellValue, 0.001)
            assertEquals("Pendente", beto.getCell(5).stringCellValue)
        }
    }

    @Test
    fun `exportacao sem registros gera so o cabecalho`() {
        val usuario = novoUsuario()
        val bytes = Database.exportarXlsxBytes(usuario)
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheet("Registros")
            assertEquals(1, sheet.physicalNumberOfRows)
            assertEquals("ID", sheet.getRow(0).getCell(0).stringCellValue)
        }
    }
}
