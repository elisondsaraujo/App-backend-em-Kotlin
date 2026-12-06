package com.vendaflow

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Testes da FASE 7 da auditoria (itens 39–42, qualidade do código).
 *
 * - Item 39: arquivos grandes divididos (Application.kt e Database.kt) —
 *   aqui vai a trava de regressão: nenhum arquivo de main passa de 600
 *   linhas (o critério da fase). O comportamento da divisão é coberto
 *   pela suíte inteira, que continua passando sem mudar nenhum teste.
 * - Item 40: (a) regex de e-mail única — [Validacao] usa
 *   [EmailUtil.sintaxeValida]; (b) cliente HTTP único — `HttpURLConnection`
 *   só existe em Http.kt e os seams de teste do OneDrive/MicrosoftOAuth
 *   continuam funcionando (OneDriveTest, MicrosoftOAuthTest).
 * - Item 41: logs pelo [Log] (níveis + silêncio em teste) e JSON da API
 *   sem pretty-print ([jsonResposta]).
 * - Item 42: os itens 1, 5, 12 e 16 já tinham cobertura das fases 1–3
 *   (ver o relatório da fase): item 1 em SegurancaFase1Test (2 testes)
 *   + e2e (re-registro com senha nova); item 5 em SegurancaFase2Test +
 *   PrivacidadeFase6Test (Microsoft); item 12 em SegurancaFase2Test
 *   (3 testes); item 16 em CsvUtilsTest + DadosLogicaFase3Test. Nenhum
 *   teste novo foi preciso para eles — os novos aqui cobrem a fase 7.
 *
 * Os testes de fonte (linhas, HttpURLConnection, regex) leem o
 * repositório a partir do diretório de trabalho do script de teste
 * (a raiz do repo); fora dele, são pulados com `assumeTrue`.
 */
class QualidadeFase7Test {

    private fun diretorioMain(): File {
        val dir = File("src/main/kotlin/com/vendaflow")
        assumeTrue(dir.isDirectory, "fora da raiz do repo — testes de fonte pulados")
        return dir
    }

    // ------------------------- Item 41: Log -------------------------

    private class HandlerCaptura : Handler() {
        val registros = mutableListOf<LogRecord>()
        override fun publish(record: LogRecord) {
            registros.add(record)
        }

        override fun flush() = Unit
        override fun close() = Unit
    }

    @AfterEach
    fun restaurarLog() {
        Log.silencioso = false
    }

    @Test
    fun `Log emite info aviso e erro no logger com vendaflow`() {
        val logger = Logger.getLogger("com.vendaflow")
        val captura = HandlerCaptura().also { it.level = Level.ALL }
        logger.addHandler(captura)
        try {
            Log.silencioso = false
            Log.info("info de teste")
            Log.aviso("aviso de teste")
            Log.erro("erro de teste")
            val niveis = captura.registros.map { it.level }
            assertTrue(Level.INFO in niveis, "info não chegou ao logger")
            assertTrue(Level.WARNING in niveis, "aviso não chegou ao logger")
            assertTrue(Level.SEVERE in niveis, "erro não chegou ao logger")
            val mensagens = captura.registros.map { it.message }
            assertTrue("info de teste" in mensagens)
            assertTrue("aviso de teste" in mensagens)
            assertTrue("erro de teste" in mensagens)
        } finally {
            logger.removeHandler(captura)
        }
    }

    @Test
    fun `Log silencioso suprime tudo`() {
        val logger = Logger.getLogger("com.vendaflow")
        val captura = HandlerCaptura().also { it.level = Level.ALL }
        logger.addHandler(captura)
        try {
            Log.silencioso = true
            Log.info("não deve aparecer")
            Log.aviso("não deve aparecer")
            Log.erro("não deve aparecer")
            assertTrue(captura.registros.isEmpty(), "log emitiu com silencioso=true")
        } finally {
            logger.removeHandler(captura)
        }
    }

    @Test
    fun `jsonResposta nao usa prettyPrint`() {
        val simples = jsonResposta.encodeToString(ErroResposta("x"))
        assertEquals("""{"erro":"x"}""", simples)
        assertFalse("\n" in simples, "JSON da API saiu pretty-printed")
        val original = MensagemResposta(ok = true, mensagem = "ok", emailEnviado = true)
        val composto = jsonResposta.encodeToString(original)
        assertFalse("\n" in composto, "JSON da API saiu pretty-printed")
        assertEquals(original, jsonResposta.decodeFromString<MensagemResposta>(composto))
    }

    // ------------------------- Item 40a: regex unica -------------------------

    @Test
    fun `Validacao e EmailUtil concordam sobre o e-mail`() {
        val emails = listOf(
            "ana@empresa.com.br",
            "a@b.co",
            "  a@b.com  ",
            "sem-arroba",
            "a@b",
            "@b.com",
            "a@.com",
            "a b@c.com",
            "",
            "a".repeat(148) + "@exemplo.com", // 160 caracteres: vale
            "a".repeat(149) + "@exemplo.com" // 161 caracteres: nao vale
        )
        for (email in emails) {
            val input = RegistroInput("Ana", email, "11999999999", 1000L, "Pendente")
            val validoPelaValidacao = Validacao.validar(input) == null
            val validoPeloEmailUtil = EmailUtil.sintaxeValida(email)
            assertEquals(
                validoPeloEmailUtil, validoPelaValidacao,
                "Validacao e EmailUtil divergem para '$email'"
            )
        }
        assertTrue(EmailUtil.sintaxeValida("ana@empresa.com.br"))
        assertFalse(EmailUtil.sintaxeValida("sem-arroba"))
        assertFalse(EmailUtil.sintaxeValida("a".repeat(149) + "@exemplo.com"))
    }

    @Test
    fun `regex de e-mail existe uma so vez no main`() {
        val dir = diretorioMain()
        val comRegex = dir.listFiles()
            ?.filter { it.name.endsWith(".kt") && "emailRegex" in it.readText() }
            ?.map { it.name } ?: emptyList()
        assertEquals(listOf("Auth.kt"), comRegex, "a regex de e-mail voltou a ser duplicada")
    }

    // ------------------------- Item 40b: HTTP unico -------------------------

    @Test
    fun `HttpURLConnection so existe em Http kt`() {
        val dir = diretorioMain()
        val comHttp = dir.listFiles()
            ?.filter { it.name.endsWith(".kt") && "HttpURLConnection" in it.readText() }
            ?.map { it.name } ?: emptyList()
        assertEquals(listOf("Http.kt"), comHttp, "outro cliente HttpURLConnection apareceu")
    }

    // ------------------------- Item 39: teto de linhas -------------------------

    @Test
    fun `nenhum arquivo de main passa de 600 linhas`() {
        val dir = diretorioMain()
        val grandes = dir.listFiles()
            ?.filter { it.name.endsWith(".kt") }
            ?.map { it.name to it.readLines().size }
            ?.filter { it.second > 600 } ?: emptyList()
        assertTrue(grandes.isEmpty(), "arquivos acima de 600 linhas: $grandes")
        val maior = dir.listFiles()
            ?.filter { it.name.endsWith(".kt") }
            ?.maxOfOrNull { it.readLines().size } ?: 0
        assertTrue(maior <= 600, "maior arquivo tem $maior linhas")
    }
}
