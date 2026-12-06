package com.vendaflow

import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Geração do Excel de verdade (.xlsx) para GET /api/exportar-xlsx, com
 * Apache POI — o mesmo destino do csvtotable.com, mas com os dados do
 * app. As colunas são as mesmas da exportação CSV.
 *
 * - Cabeçalho em negrito, texto branco sobre o índigo da marca (#4f46e5).
 * - Valor como número (não texto): o formato `#,##0.00` é o código
 *   independente de localidade do xlsx — o Excel exibe os separadores
 *   conforme a localidade (em pt-BR, `1.234,56`), e a célula continua
 *   somável como número.
 * - Data como data (`dd/MM/yyyy`), não texto.
 * - Linhas zebradas (alternadas) e bordas finas, como nas tabelas do site.
 * - Colunas com largura fixa (o `autoSizeColumn` precisa de métricas de
 *   fonte do AWT, que podem não existir no servidor) e a linha do
 *   cabeçalho congelada.
 */
object XlsxUtils {
    val COLUNAS = listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro")

    /** Larguras das colunas em caracteres (aproximado). */
    private val LARGURAS = listOf(8, 30, 34, 18, 16, 16, 16)

    private fun cor(rgb: Triple<Int, Int, Int>): XSSFColor =
        XSSFColor(byteArrayOf(rgb.first.toByte(), rgb.second.toByte(), rgb.third.toByte()), null)

    private val INDIGO = Triple(0x4F, 0x46, 0xE5)
    private val ZEBRA = Triple(0xF1, 0xF5, 0xF9)
    private val BORDA = Triple(0xE2, 0xE8, 0xF0)

    fun gerarPlanilha(registros: List<RegistroVenda>): ByteArray {
        XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("Registros")

            val fonteCabecalho = wb.createFont().apply {
                bold = true
                color = org.apache.poi.ss.usermodel.IndexedColors.WHITE.index
            }
            val estiloCabecalho = wb.createCellStyle().apply {
                setFont(fonteCabecalho)
                setFillForegroundColor(cor(INDIGO))
                fillPattern = FillPatternType.SOLID_FOREGROUND
                alignment = HorizontalAlignment.CENTER
                aplicarBorda(this)
            }
            val estiloZebra = wb.createCellStyle().apply {
                setFillForegroundColor(cor(ZEBRA))
                fillPattern = FillPatternType.SOLID_FOREGROUND
                aplicarBorda(this)
            }
            val estiloNormal = wb.createCellStyle().apply { aplicarBorda(this) }
            val estiloValor = wb.createCellStyle().apply {
                dataFormat = wb.createDataFormat().getFormat("#,##0.00")
                aplicarBorda(this)
            }
            val estiloValorZebra = wb.createCellStyle().apply {
                dataFormat = wb.createDataFormat().getFormat("#,##0.00")
                setFillForegroundColor(cor(ZEBRA))
                fillPattern = FillPatternType.SOLID_FOREGROUND
                aplicarBorda(this)
            }
            val estiloData = wb.createCellStyle().apply {
                dataFormat = wb.createDataFormat().getFormat("dd/MM/yyyy")
                aplicarBorda(this)
            }
            val estiloDataZebra = wb.createCellStyle().apply {
                dataFormat = wb.createDataFormat().getFormat("dd/MM/yyyy")
                setFillForegroundColor(cor(ZEBRA))
                fillPattern = FillPatternType.SOLID_FOREGROUND
                aplicarBorda(this)
            }

            // Cabeçalho.
            val linhaCabecalho = sheet.createRow(0)
            for ((i, nome) in COLUNAS.withIndex()) {
                val celula = linhaCabecalho.createCell(i)
                celula.setCellValue(nome)
                celula.cellStyle = estiloCabecalho
            }

            // Dados.
            for ((indice, registro) in registros.withIndex()) {
                val zebra = indice % 2 == 1
                val linha = sheet.createRow(indice + 1)
                val estiloTexto = if (zebra) estiloZebra else estiloNormal
                val celulaId = linha.createCell(0)
                celulaId.setCellValue(registro.id.toDouble())
                celulaId.cellStyle = estiloTexto
                val celulaNome = linha.createCell(1)
                celulaNome.setCellValue(registro.nome)
                celulaNome.cellStyle = estiloTexto
                val celulaEmail = linha.createCell(2)
                celulaEmail.setCellValue(registro.email)
                celulaEmail.cellStyle = estiloTexto
                val celulaTelefone = linha.createCell(3)
                celulaTelefone.setCellValue(registro.telefone)
                celulaTelefone.cellStyle = estiloTexto
                val celulaValor = linha.createCell(4)
                celulaValor.setCellValue(registro.valor)
                celulaValor.cellStyle = if (zebra) estiloValorZebra else estiloValor
                val celulaStatus = linha.createCell(5)
                celulaStatus.setCellValue(registro.status)
                celulaStatus.cellStyle = estiloTexto
                val celulaData = linha.createCell(6)
                celulaData.setCellValue(Date(registro.createdAt))
                celulaData.cellStyle = if (zebra) estiloDataZebra else estiloData
            }

            for ((i, largura) in LARGURAS.withIndex()) {
                sheet.setColumnWidth(i, largura * 256)
            }
            sheet.createFreezePane(0, 1)

            val saida = ByteArrayOutputStream()
            wb.write(saida)
            return saida.toByteArray()
        }
    }

    /**
     * Lê um .xlsx e devolve as linhas como texto (primeira planilha,
     * primeira linha = cabeçalho), no mesmo formato que [CsvUtils.parse]
     * devolve — para a importação do OneDrive reaproveitar o pipeline de
     * validação do CSV ([Database.importarCsvBytes]).
     *
     * - Texto vira texto; número vira o decimal simples ("1234.56") que
     *   [CsvUtils.parseValor] entende; data vira "dd/MM/yyyy".
     * - Célula de fórmula usa o valor em cache; célula em branco vira "".
     * - Linhas totalmente vazias são ignoradas (como no parser de CSV).
     */
    fun lerPlanilha(bytes: ByteArray): List<List<String>> {
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheetAt(0) ?: return emptyList()
            val formatoData = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))
            val linhas = mutableListOf<List<String>>()
            for (linha in sheet) {
                val celulas = mutableListOf<String>()
                val ultima = linha.lastCellNum.toInt()
                for (i in 0 until ultima) {
                    val celula = linha.getCell(i)
                    celulas.add(
                        when {
                            celula == null -> ""
                            celula.cellType == CellType.FORMULA -> valorFormula(celula, formatoData)
                            else -> valorCelula(celula, formatoData)
                        }
                    )
                }
                // Ignora linhas totalmente vazias.
                if (celulas.any { it.isNotBlank() }) linhas.add(celulas)
            }
            return linhas
        }
    }

    private fun valorFormula(celula: org.apache.poi.ss.usermodel.Cell, formatoData: SimpleDateFormat): String {
        return when (celula.cachedFormulaResultType) {
            CellType.STRING -> celula.stringCellValue
            CellType.NUMERIC -> valorNumerico(celula, formatoData)
            CellType.BOOLEAN -> celula.booleanCellValue.toString()
            else -> ""
        }
    }

    private fun valorCelula(celula: org.apache.poi.ss.usermodel.Cell, formatoData: SimpleDateFormat): String {
        return when (celula.cellType) {
            CellType.STRING -> celula.stringCellValue
            CellType.NUMERIC -> valorNumerico(celula, formatoData)
            CellType.BOOLEAN -> celula.booleanCellValue.toString()
            else -> ""
        }
    }

    private fun valorNumerico(celula: org.apache.poi.ss.usermodel.Cell, formatoData: SimpleDateFormat): String {
        return if (DateUtil.isCellDateFormatted(celula)) {
            formatoData.format(celula.dateCellValue)
        } else {
            val valor = celula.numericCellValue
            // Inteiro sem casa decimal (ex.: o ID) sem ".0".
            if (valor == kotlin.math.floor(valor) && kotlin.math.abs(valor) < 9e15) {
                valor.toLong().toString()
            } else {
                valor.toString()
            }
        }
    }

    private fun aplicarBorda(estilo: XSSFCellStyle) {
        estilo.borderTop = BorderStyle.THIN
        estilo.borderBottom = BorderStyle.THIN
        estilo.borderLeft = BorderStyle.THIN
        estilo.borderRight = BorderStyle.THIN
        val corBorda = cor(BORDA)
        estilo.setTopBorderColor(corBorda)
        estilo.setBottomBorderColor(corBorda)
        estilo.setLeftBorderColor(corBorda)
        estilo.setRightBorderColor(corBorda)
    }
}
