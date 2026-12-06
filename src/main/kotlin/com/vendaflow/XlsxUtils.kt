package com.vendaflow

import org.apache.poi.openxml4j.util.ZipSecureFile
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

    /**
     * Limites anti-zip-bomb na leitura de .xlsx (item 4 da auditoria).
     *
     * O POI carrega o workbook inteiro na memória (DOM) e o teto de 5000
     * linhas só valia depois — um .xlsx pequeno e muito compressível
     * (zip bomb) podia expandir para centenas de MB antes de qualquer
     * checagem. Os limites do [ZipSecureFile] são JVM-globais e valem
     * para toda leitura de zip do POI neste processo (a exportação só
     * escreve, não lê zip — não é afetada); são aplicados em [init] e
     * reaplicados no início de [lerPlanilha] (idempotente).
     *
     * - [MIN_INFLATE_RATIO] = 0.02 (no máximo 50:1 de expansão; o padrão
     *   do POI é 0.01 = 100:1). Medido na exportação legítima de 5000
     *   linhas com dados repetidos (pior caso de compressão): a entrada
     *   mais compressível, `sharedStrings.xml`, tem ratio 0.068 (~15:1)
     *   e `sheet1.xml` 0.096 (~10:1) — 0.02 deixa ~3,4x de folga e corta
     *   pela metade a expansão máxima que o padrão permitiria.
     * - [MAX_ENTRY_SIZE_BYTES] = 16 MiB por entrada do zip (o padrão é
     *   4 GiB, isto é, sem teto efetivo). A maior entrada de uma
     *   importação legítima de 5000 linhas é `sheet1.xml` com ~1,5 MiB
     *   expandido — 16 MiB é ~10x de folga. O corte acontece DURANTE a
     *   leitura da entrada (o POI lança IOException "Zip bomb detected"),
     *   sem carregar a entrada inteira.
     * - [MAX_TEXT_SIZE_BYTES] = 16 MiB: teto da extração de texto do POI
     *   (`POIXMLTextExtractor`); o caminho de importação não usa esse
     *   extrator, mas o valor fica alinhado ao teto por entrada para o
     *   caso de um uso futuro.
     * - [MAX_FILE_COUNT] = 100 entradas por zip (o padrão é 1000): um
     *   .xlsx válido tem ~10 entradas.
     * - `graceEntrySize` fica no padrão (100 KiB): entradas menores que
     *   isso não passam pela checagem de ratio — irrelevante para o teto
     *   absoluto por entrada.
     *
     * Junto com o teto de 2 MB do arquivo ([MAX_BYTES_ENTRADA], aplicado
     * antes de abrir o workbook — ver [lerPlanilha]), a expansão total
     * fica limitada por `min(arquivo / ratio, entradas × 16 MiB)` e cada
     * entrada, sozinha, por 16 MiB.
     */
    const val MIN_INFLATE_RATIO = 0.02
    const val MAX_ENTRY_SIZE_BYTES = 16L * 1024 * 1024
    const val MAX_TEXT_SIZE_BYTES = 16L * 1024 * 1024
    const val MAX_FILE_COUNT = 100L

    /** Teto do arquivo de entrada — o mesmo da importação (2 MB). */
    const val MAX_BYTES_ENTRADA = 2 * 1024 * 1024

    /** A entrada passa do teto de 2 MB (defesa em profundidade: o teto
     *  principal já é aplicado durante o upload/download — ver o item 3). */
    class ArquivoXlsxGrandeDemais :
        RuntimeException("O arquivo é muito grande (máximo 2 MB).")

    /** A planilha tem mais linhas que o teto da importação. */
    class LinhasXlsxDemais(val totalLinhas: Int) :
        RuntimeException("A planilha tem mais de ${Database.MAX_IMPORT_LINHAS} registros.")

    /** Aplica os limites acima no [ZipSecureFile] (idempotente). */
    fun aplicarLimitesZipSecureFile() {
        ZipSecureFile.setMinInflateRatio(MIN_INFLATE_RATIO)
        ZipSecureFile.setMaxEntrySize(MAX_ENTRY_SIZE_BYTES)
        ZipSecureFile.setMaxTextSize(MAX_TEXT_SIZE_BYTES)
        ZipSecureFile.setMaxFileCount(MAX_FILE_COUNT)
    }

    init {
        aplicarLimitesZipSecureFile()
    }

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
                // Número exato em reais a partir dos centavos (item 15):
                // `centavos / 100.0` é o double mais próximo do valor
                // decimal (19,90 vira o double de 19.9, somável no Excel).
                celulaValor.setCellValue(Dinheiro.paraReais(registro.valor))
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
     *
     * Limites (item 4 da auditoria), aplicados ANTES de abrir o workbook
     * e DURANTE a leitura — não depois de carregar tudo:
     * - arquivo acima de 2 MB ([MAX_BYTES_ENTRADA]) é recusado antes do
     *   `XSSFWorkbook` (o teto principal já vale no upload, durante o
     *   streaming, e no download do OneDrive; aqui é defesa em
     *   profundidade para quem chamar [lerPlanilha] direto);
     * - os limites do [ZipSecureFile] (ver [aplicarLimitesZipSecureFile])
     *   cortam a descompressão durante a leitura do zip;
     * - o teto de linhas ([Database.MAX_IMPORT_LINHAS] + 1 de cabeçalho)
     *   aborta a iteração assim que é ultrapassado — as linhas já lidas
     *   são no máximo 5001, em vez de materializar a planilha inteira.
     *   O `XSSFWorkbook` em si ainda é um DOM em memória, mas o tamanho
     *   dele já está limitado pelos dois tetos acima.
     */
    fun lerPlanilha(bytes: ByteArray): List<List<String>> {
        if (bytes.size > MAX_BYTES_ENTRADA) throw ArquivoXlsxGrandeDemais()
        aplicarLimitesZipSecureFile()
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            val sheet = wb.getSheetAt(0) ?: return emptyList()
            val formatoData = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))
            val linhas = mutableListOf<List<String>>()
            val maxLinhas = Database.MAX_IMPORT_LINHAS + 1 // dados + cabeçalho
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
                if (celulas.any { it.isNotBlank() }) {
                    linhas.add(celulas)
                    if (linhas.size > maxLinhas) throw LinhasXlsxDemais(linhas.size)
                }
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
