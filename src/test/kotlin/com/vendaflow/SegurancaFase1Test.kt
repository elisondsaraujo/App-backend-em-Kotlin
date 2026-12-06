package com.vendaflow

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.runBlocking
import org.apache.poi.openxml4j.util.ZipSecureFile
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes da FASE 1 da auditoria de segurança (itens 1–4, segurança alta).
 *
 * - Item 1: pré-sequestro de conta no cadastro pendente.
 * - Item 2: recuperar e trocar senha (as rotas HTTP são cobertas pelo e2e
 *   local — aqui vão as peças de banco e de código que as rotas usam).
 * - Item 3: upload lido por inteiro antes do limite de 2 MB — inclui o
 *   teste de confirmação [C] de que o Ktor não limita partes multipart
 *   por padrão.
 * - Item 4: importação .xlsx — limites do ZipSecureFile e teto de linhas
 *   aplicado durante a leitura (antes de materializar todas as linhas).
 *
 * Os testes de banco usam o DB_PATH definido na hora de rodar o JUnit (um
 * arquivo temporário), com e-mails únicos por teste — nunca tocam no
 * banco de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SegurancaFase1Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun emailUnico(prefixo: String) =
        "$prefixo-${System.nanoTime()}@exemplo.com"

    private fun novoUsuarioPendente(senha: String = "senha-antiga-123"): Pair<Long, String> {
        val email = emailUnico("pendente")
        val id = Database.criarUsuarioEmail(email, Senhas.hash(senha))
        return id to email
    }

    // ------------------------- Item 1: pré-sequestro de conta -------------------------

    @Test
    fun `item1 - atualizar senha revoga sessoes e so a senha nova vale`() {
        val (id, _) = novoUsuarioPendente("senha-antiga-123")
        val tokenAntigo = Database.criarSessao(id)
        assertNotNull(Database.buscarSessao(tokenAntigo))
        assertTrue(Senhas.verificar("senha-antiga-123", Database.buscarSenhaHash(id)!!))

        // É o que o ramo de cadastro pendente do /registrar faz agora:
        // grava o hash da senha nova e apaga as sessões existentes.
        Database.atualizarSenhaERevogarSessoes(id, Senhas.hash("senha-nova-456"))

        assertFalse(Senhas.verificar("senha-antiga-123", Database.buscarSenhaHash(id)!!))
        assertTrue(Senhas.verificar("senha-nova-456", Database.buscarSenhaHash(id)!!))
        assertNull(Database.buscarSessao(tokenAntigo))
        assertFalse(Database.existeSessao(tokenAntigo))
    }

    @Test
    fun `item1 - atualizarSenhaHash sozinha nao revoga sessoes (por isso existe a versao conjunta)`() {
        val (id, _) = novoUsuarioPendente()
        val token = Database.criarSessao(id)
        Database.atualizarSenhaHash(id, Senhas.hash("outra-senha-789"))
        // A sessão sobrevive: quem trocar a senha tem que usar
        // atualizarSenhaERevogarSessoes (ou revogar à parte).
        assertNotNull(Database.buscarSessao(token))
        assertTrue(Senhas.verificar("outra-senha-789", Database.buscarSenhaHash(id)!!))
    }

    @Test
    fun `item2 - trocar senha mantem a sessao atual e mata as outras`() {
        val email = emailUnico("troca")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha-atual-123"))
        Database.marcarEmailVerificado(id)
        val tokenAtual = Database.criarSessao(id)
        val tokenOutroAparelho = Database.criarSessao(id)

        // É o que POST /api/auth/trocar-senha faz: troca o hash e revoga
        // as outras sessões, mantendo a atual.
        Database.atualizarSenhaHash(id, Senhas.hash("senha-nova-456"))
        Database.revogarSessoesDoUsuarioExceto(id, tokenAtual)

        assertNotNull(Database.buscarSessao(tokenAtual))
        assertNull(Database.buscarSessao(tokenOutroAparelho))
        assertFalse(Database.existeSessao(tokenOutroAparelho))
        assertTrue(Senhas.verificar("senha-nova-456", Database.buscarSenhaHash(id)!!))
        assertFalse(Senhas.verificar("senha-atual-123", Database.buscarSenhaHash(id)!!))
    }

    @Test
    fun `item2 - redefinir senha revoga todas as sessoes`() {
        val email = emailUnico("redefinir")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha-antiga-123"))
        Database.marcarEmailVerificado(id)
        val token1 = Database.criarSessao(id)
        val token2 = Database.criarSessao(id)

        // É o que POST /api/auth/redefinir-senha faz no sucesso.
        Database.atualizarSenhaERevogarSessoes(id, Senhas.hash("senha-nova-456"))

        assertNull(Database.buscarSessao(token1))
        assertNull(Database.buscarSessao(token2))
        assertTrue(Senhas.verificar("senha-nova-456", Database.buscarSenhaHash(id)!!))
    }

    // ------------------------- Item 2: validação do código -------------------------

    @Test
    fun `item2 - validarCodigoVerificacao aceita o codigo certo`() {
        val email = emailUnico("codigo-ok")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        assertTrue(validarCodigoVerificacao(email, "123456"))
        // O código continua salvo até quem chamou consumir (uso único):
        // o consumo é responsabilidade da rota no sucesso.
        assertNotNull(Database.buscarCodigo(email))
        Database.consumirCodigo(email)
        assertNull(Database.buscarCodigo(email))
        assertFalse(validarCodigoVerificacao(email, "123456"))
    }

    @Test
    fun `item2 - codigo errado conta tentativa e 5 erros consomem o codigo`() {
        val email = emailUnico("codigo-errado")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        repeat(5) { assertFalse(validarCodigoVerificacao(email, "000000")) }
        assertEquals(5, Database.buscarCodigo(email)!!.tentativas)
        // Na 6ª tentativa o código é consumido (acabaram as tentativas).
        assertFalse(validarCodigoVerificacao(email, "123456"))
        assertNull(Database.buscarCodigo(email))
    }

    @Test
    fun `item2 - codigo expirado e recusado e apagado`() {
        val email = emailUnico("codigo-expirado")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() - 1000)
        assertFalse(validarCodigoVerificacao(email, "123456"))
        assertFalse(Database.existeCodigo(email))
    }

    @Test
    fun `item2 - codigo de outro e-mail nao vale`() {
        val emailA = emailUnico("codigo-a")
        val emailB = emailUnico("codigo-b")
        Database.salvarCodigo(emailA, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        assertFalse(validarCodigoVerificacao(emailB, "123456"))
        // E o código de A continua intacto (sem tentativa registrada).
        assertEquals(0, Database.buscarCodigo(emailA)!!.tentativas)
    }

    @Test
    fun `item2 - enviarCodigoRedefinicao em modo dev nao envia nada`() {
        if (!EnvioEmail.configurado()) {
            assertEquals(
                EnvioEmail.Resultado.ModoDev,
                EnvioEmail.enviarCodigoRedefinicao(emailUnico("redefinicao-dev"), "123456")
            )
        }
    }

    // ------------------------- Item 3 [C]: Ktor não limita multipart -------------------------

    @Test
    fun `item3 confirmacao C - toByteArray do Ktor consome a parte inteira sem limite`() = runBlocking {
        // O ramo antigo de receberArquivoImportacao lia a parte com
        // `parte.provider().toByteArray()` e só depois comparava com 2 MB.
        // Este teste prova a premissa: o Ktor NÃO impõe limite de tamanho
        // nas partes de arquivo do multipart por padrão — 5 MB entram e
        // 5 MB saem, sem erro. Ou seja, o servidor lia (e guardava) o
        // arquivo inteiro na memória antes de recusar com 413.
        val bytes = ByteArray(5 * 1024 * 1024) { 0x41 }
        val canal = ByteReadChannel(bytes)
        val lidos = canal.toByteArray()
        assertEquals(bytes.size, lidos.size)
        assertTrue(lidos.contentEquals(bytes))
    }

    @Test
    fun `item3 - teto de upload e 2 MB`() {
        assertEquals(2 * 1024 * 1024, MAX_ARQUIVO_IMPORTACAO_BYTES)
    }

    @Test
    fun `item3 - lerStreamComLimite le ate o teto e devolve os bytes`() {
        val bytes = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val lidos = lerStreamComLimite(ByteArrayInputStream(bytes))
        assertTrue(lidos.contentEquals(bytes))
    }

    @Test
    fun `item3 - lerStreamComLimite aceita exatamente o teto`() {
        val bytes = ByteArray(MAX_ARQUIVO_IMPORTACAO_BYTES) { 0x42 }
        val lidos = lerStreamComLimite(ByteArrayInputStream(bytes))
        assertEquals(bytes.size, lidos.size)
    }

    @Test
    fun `item3 - lerStreamComLimite aborta acima do teto sem ler tudo`() {
        val bytes = ByteArray(5 * 1024 * 1024) { 0x41 }
        val contador = ContadorInputStream(ByteArrayInputStream(bytes))
        assertFailsWith<ArquivoImportacaoGrandeDemais> {
            lerStreamComLimite(contador)
        }
        // Aborta durante o streaming: no máximo teto + 1 bloco (8 KiB)
        // foram lidos — os ~3 MB restantes nunca chegam à memória.
        assertTrue(
            contador.lidos <= MAX_ARQUIVO_IMPORTACAO_BYTES + 8192,
            "lerStreamComLimite leu ${contador.lidos} bytes de 5 MB antes de abortar"
        )
        assertTrue(contador.lidos > MAX_ARQUIVO_IMPORTACAO_BYTES)
    }

    /** Conta quantos bytes foram realmente lidos do stream. */
    private class ContadorInputStream(private val interno: InputStream) : InputStream() {
        var lidos = 0L
            private set

        override fun read(): Int {
            val b = interno.read()
            if (b >= 0) lidos++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = interno.read(b, off, len)
            if (n > 0) lidos += n
            return n
        }
    }

    // ------------------------- Item 4: .xlsx -------------------------

    @Test
    fun `item4 - limites do ZipSecureFile sao os configurados`() {
        XlsxUtils.aplicarLimitesZipSecureFile()
        assertEquals(0.02, ZipSecureFile.getMinInflateRatio())
        assertEquals(16L * 1024 * 1024, ZipSecureFile.getMaxEntrySize())
        assertEquals(16L * 1024 * 1024, ZipSecureFile.getMaxTextSize())
        assertEquals(100L, ZipSecureFile.getMaxFileCount())
    }

    @Test
    fun `item4 - lerPlanilha recusa arquivo acima de 2 MB antes de abrir`() {
        // Bytes inválidos de propósito: o teto de tamanho vem antes de
        // qualquer tentativa de abrir o workbook.
        val bytes = ByteArray(XlsxUtils.MAX_BYTES_ENTRADA + 1)
        assertFailsWith<XlsxUtils.ArquivoXlsxGrandeDemais> {
            XlsxUtils.lerPlanilha(bytes)
        }
    }

    @Test
    fun `item4 - zip bomb sintetico e rejeitado durante a descompressao`() {
        val bomba = zipBomb()
        // É uma bomba de verdade: 30 MB expandidos num arquivo pequeno.
        assertTrue(bomba.size < XlsxUtils.MAX_BYTES_ENTRADA, "a bomba deveria caber em 2 MB, tem ${bomba.size}")
        val erro = assertFailsWith<Exception> {
            XlsxUtils.lerPlanilha(bomba)
        }
        // O corte vem do ZipArchiveThresholdInputStream do POI, durante a
        // leitura da entrada — sem carregar os 30 MB expandidos.
        val mensagem = "${erro.message} ${erro.cause?.message}"
        assertTrue(mensagem.contains("Zip bomb"), "esperava 'Zip bomb' em: $mensagem")
    }

    @Test
    fun `item4 - lerPlanilha aborta acima de 5000 linhas durante a leitura`() {
        val bytes = xlsxComLinhas((1..5001).map { i ->
            listOf(999, "Pessoa $i", "pessoa$i@exemplo.com", "11999999999", 100.0, "Concluída", "01/01/2020")
        })
        val erro = assertFailsWith<XlsxUtils.LinhasXlsxDemais> {
            XlsxUtils.lerPlanilha(bytes)
        }
        // Aborta ao passar de 5001 linhas lidas (5000 dados + cabeçalho),
        // sem materializar a planilha inteira.
        assertEquals(5002, erro.totalLinhas)
    }

    @Test
    fun `item4 - planilha legitima de 5000 linhas com dados repetidos ainda e lida`() {
        // Guarda contra o ratio mínimo apertado demais: a exportação de
        // 5000 linhas com dados repetidos (pior caso de compressão) tem
        // que continuar passando — o ratio medido da entrada mais
        // compressível é 0.068 e o limite configurado é 0.02.
        val bytes = xlsxComLinhas((1..5000).map { i ->
            listOf(i, "Cliente Repetido Numero $i", "cliente$i@exemplo.com", "11999999999", 1234.56, "Concluída", "01/01/2020")
        })
        val linhas = XlsxUtils.lerPlanilha(bytes)
        assertEquals(5001, linhas.size)
    }

    // ------------------------- Apoio: .xlsx -------------------------

    private fun xlsxComLinhas(linhas: List<List<Any?>>): ByteArray {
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

    /**
     * Zip bomb sintético: um .xlsx válido cuja `sharedStrings.xml` foi
     * trocada por uma string única de 30 MB de 'A' repetido. Comprimido,
     * o arquivo continua pequeno (o DEFLATE esmaga o repetido); expandido,
     * passa longe do teto de 16 MB por entrada.
     */
    private fun zipBomb(): ByteArray {
        val base = xlsxComLinhas(
            listOf(listOf(1, "Ana", "ana@exemplo.com", "11999999999", 100.0, "Concluída", "01/01/2020"))
        )
        val bombaXml = "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"1\" uniqueCount=\"1\">" +
            "<si><t>${"A".repeat(30 * 1024 * 1024)}</t></si></sst>"
        val saida = ByteArrayOutputStream()
        ZipOutputStream(saida).use { zos ->
            ZipInputStream(ByteArrayInputStream(base)).use { zin ->
                var entrada = zin.nextEntry
                while (entrada != null) {
                    zos.putNextEntry(ZipEntry(entrada.name))
                    if (entrada.name == "xl/sharedStrings.xml") {
                        zos.write(bombaXml.toByteArray(Charsets.UTF_8))
                    } else {
                        zin.copyTo(zos)
                    }
                    zos.closeEntry()
                    entrada = zin.nextEntry
                }
            }
        }
        return saida.toByteArray()
    }
}
