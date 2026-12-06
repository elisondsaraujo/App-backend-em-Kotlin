package com.vendaflow

import kotlin.test.Test
import kotlin.test.assertEquals

class CsvUtilsTest {

    @Test
    fun `texto simples fica entre aspas`() {
        assertEquals("\"Ana\"", CsvUtils.cell("Ana"))
    }

    @Test
    fun `aspas internas sao duplicadas`() {
        assertEquals("\"Ele disse \"\"oi\"\"\"", CsvUtils.cell("Ele disse \"oi\""))
    }

    @Test
    fun `ponto e virgula e quebra de linha nao quebram a celula`() {
        assertEquals("\"a;b\"", CsvUtils.cell("a;b"))
        assertEquals("\"a\nb\"", CsvUtils.cell("a\nb"))
    }

    @Test
    fun `celula vazia`() {
        assertEquals("\"\"", CsvUtils.cell(""))
    }

    // ------------------------- Parser (formato da exportação) -------------------------

    @Test
    fun `parse simples com ponto e virgula`() {
        assertEquals(
            listOf(listOf("Ana", "ana@exemplo.com", "11999999999")),
            CsvUtils.parse("\"Ana\";\"ana@exemplo.com\";\"11999999999\"")
        )
    }

    @Test
    fun `parse aceita celulas sem aspas`() {
        assertEquals(listOf(listOf("Ana", "ana@exemplo.com")), CsvUtils.parse("Ana;ana@exemplo.com"))
    }

    @Test
    fun `ponto e virgula dentro de aspas nao separa`() {
        assertEquals(
            listOf(listOf("Ana; Maria", "ana@exemplo.com")),
            CsvUtils.parse("\"Ana; Maria\";\"ana@exemplo.com\"")
        )
    }

    @Test
    fun `aspas duplicadas viram uma aspa`() {
        assertEquals(
            listOf(listOf("Ele disse \"oi\"", "x")),
            CsvUtils.parse("\"Ele disse \"\"oi\"\"\";\"x\"")
        )
    }

    @Test
    fun `quebra de linha dentro de aspas faz parte do valor`() {
        assertEquals(
            listOf(listOf("linha1\nlinha2", "x"), listOf("a", "b")),
            CsvUtils.parse("\"linha1\nlinha2\";\"x\"\r\n\"a\";\"b\"")
        )
    }

    @Test
    fun `CRLF e LF sao quebras de linha`() {
        assertEquals(
            listOf(listOf("a", "b"), listOf("c", "d")),
            CsvUtils.parse("\"a\";\"b\"\r\n\"c\";\"d\"\n")
        )
    }

    @Test
    fun `BOM no inicio e ignorado`() {
        assertEquals(
            listOf(listOf("Nome", "E-mail"), listOf("Ana", "ana@exemplo.com")),
            CsvUtils.parse("\uFEFF\"Nome\";\"E-mail\"\r\n\"Ana\";\"ana@exemplo.com\"")
        )
    }

    @Test
    fun `linhas vazias sao ignoradas e a ultima sem quebra entra`() {
        assertEquals(
            listOf(listOf("a", "b"), listOf("c", "d")),
            CsvUtils.parse("\"a\";\"b\"\r\n\r\n\"c\";\"d\"")
        )
    }

    @Test
    fun `arquivo vazio nao tem linhas`() {
        assertEquals(emptyList(), CsvUtils.parse(""))
        assertEquals(emptyList(), CsvUtils.parseBytes(byteArrayOf()))
    }

    @Test
    fun `parseBytes remove o BOM em bytes`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val resto = "\"a\";\"b\"".toByteArray(Charsets.UTF_8)
        assertEquals(listOf(listOf("a", "b")), CsvUtils.parseBytes(bom + resto))
    }

    // ------------------------- parseValor (centavos, item 16) -------------------------

    @Test
    fun `valor pt-BR com ponto de milhar e virgula decimal vira centavos`() {
        assertEquals(123456L, CsvUtils.parseValor("1.234,56"))
        assertEquals(100000000L, CsvUtils.parseValor("1.000.000,00"))
        assertEquals(1050L, CsvUtils.parseValor("10,50"))
        assertEquals(1050L, CsvUtils.parseValor("10,5"))
        assertEquals(1990L, CsvUtils.parseValor("19,90"))
        assertEquals(10L, CsvUtils.parseValor("0,10"))
    }

    @Test
    fun `valor simples com ponto decimal vira centavos`() {
        assertEquals(123456L, CsvUtils.parseValor("1234.56"))
        assertEquals(10000L, CsvUtils.parseValor("100"))
        assertEquals(10L, CsvUtils.parseValor("0.10"))
        assertEquals(10L, CsvUtils.parseValor("0.1"))
    }

    @Test
    fun `valor invalido ou vazio devolve null`() {
        assertEquals(null, CsvUtils.parseValor(""))
        assertEquals(null, CsvUtils.parseValor("   "))
        assertEquals(null, CsvUtils.parseValor("abc"))
        assertEquals(null, CsvUtils.parseValor("12,34,56"))
    }

    @Test
    fun `formatos ambiguos sao recusados em vez de convertidos`() {
        // 1,234.56: vírgula de milhar + ponto decimal (ambíguo com pt-BR).
        assertEquals(null, CsvUtils.parseValor("1,234.56"))
        // Separadores misturados ou duplicados.
        assertEquals(null, CsvUtils.parseValor("1.234.56"))
        assertEquals(null, CsvUtils.parseValor("1,234,56"))
        assertEquals(null, CsvUtils.parseValor("12,34.56"))
        // 1.234: 3 casas após o ponto — ambíguo com o milhar pt-BR
        // (antes era lido como 1,234 sem erro).
        assertEquals(null, CsvUtils.parseValor("1.234"))
        // Mais de 2 casas decimais não cabem em centavos.
        assertEquals(null, CsvUtils.parseValor("1234,567"))
        assertEquals(null, CsvUtils.parseValor("1234.567"))
        assertEquals(null, CsvUtils.parseValor("1234."))
        assertEquals(null, CsvUtils.parseValor("R$ 1.234,56"))
    }

    @Test
    fun `sinal negativo e preservado para a validacao recusar`() {
        assertEquals(-500L, CsvUtils.parseValor("-5,00"))
        assertEquals(-500L, CsvUtils.parseValor("-5.00"))
    }

    // ------------------------- Detecção de delimitador -------------------------

    @Test
    fun `detecta virgula`() {
        assertEquals(',', CsvUtils.detectarDelimitador("\"Nome\",\"E-mail\"\r\n\"Ana\",\"ana@exemplo.com\""))
    }

    @Test
    fun `detecta ponto e virgula`() {
        assertEquals(';', CsvUtils.detectarDelimitador("\"Nome\";\"E-mail\"\r\n\"Ana\";\"ana@exemplo.com\""))
    }

    @Test
    fun `detecta tab`() {
        assertEquals('\t', CsvUtils.detectarDelimitador("Nome\tE-mail\nAna\tana@exemplo.com"))
    }

    @Test
    fun `detecta pipe`() {
        assertEquals('|', CsvUtils.detectarDelimitador("Nome|E-mail\nAna|ana@exemplo.com"))
    }

    @Test
    fun `delimitador dentro de aspas nao conta`() {
        // `;` dentro do nome entre aspas não vence a vírgula real, e vice-versa.
        assertEquals(',', CsvUtils.detectarDelimitador("\"Ana; Maria\",\"ana@exemplo.com\"\n\"Beto\",\"beto@exemplo.com\""))
        assertEquals(';', CsvUtils.detectarDelimitador("\"Ana, Maria\";\"ana@exemplo.com\"\n\"Beto\";\"beto@exemplo.com\""))
    }

    @Test
    fun `cabecalho com aspas e candidato entre aspas nos valores`() {
        assertEquals(',', CsvUtils.detectarDelimitador("\"Nome\",\"E-mail\"\r\n\"Ana; Maria\",\"ana@exemplo.com\"\r\n\"Beto\",\"beto@exemplo.com\""))
    }

    @Test
    fun `empate cai para ponto e virgula`() {
        assertEquals(';', CsvUtils.detectarDelimitador("a;b,c\nd;e,f"))
    }

    @Test
    fun `uma coluna so cai para ponto e virgula`() {
        assertEquals(';', CsvUtils.detectarDelimitador("Nome\nAna\nBeto"))
    }

    @Test
    fun `arquivo vazio cai para ponto e virgula`() {
        assertEquals(';', CsvUtils.detectarDelimitador(""))
    }

    // ------------------------- Parser com outros delimitadores -------------------------

    @Test
    fun `parse com virgula`() {
        assertEquals(
            listOf(listOf("Ana", "ana@exemplo.com"), listOf("Beto", "beto@exemplo.com")),
            CsvUtils.parse("\"Ana\",\"ana@exemplo.com\"\n\"Beto\",\"beto@exemplo.com\"", ',')
        )
    }

    @Test
    fun `parse com tab`() {
        assertEquals(
            listOf(listOf("Ana", "ana@exemplo.com")),
            CsvUtils.parse("Ana\tana@exemplo.com", '\t')
        )
    }

    @Test
    fun `parse com pipe e virgula dentro de aspas nao separa`() {
        assertEquals(
            listOf(listOf("Ana, Maria", "ana@exemplo.com")),
            CsvUtils.parse("\"Ana, Maria\"|\"ana@exemplo.com\"", '|')
        )
    }

    @Test
    fun `parse sem delimitador continua ponto e virgula`() {
        assertEquals(listOf(listOf("a", "b")), CsvUtils.parse("\"a\";\"b\""))
    }
}
