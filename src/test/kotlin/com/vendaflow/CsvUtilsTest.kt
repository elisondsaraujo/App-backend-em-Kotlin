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

    // ------------------------- parseValor -------------------------

    @Test
    fun `valor pt-BR com ponto de milhar e virgula decimal`() {
        assertEquals(1234.56, CsvUtils.parseValor("1.234,56"))
        assertEquals(1000000.0, CsvUtils.parseValor("1.000.000,00"))
        assertEquals(10.5, CsvUtils.parseValor("10,50"))
    }

    @Test
    fun `valor simples com ponto decimal`() {
        assertEquals(1234.56, CsvUtils.parseValor("1234.56"))
        assertEquals(100.0, CsvUtils.parseValor("100"))
    }

    @Test
    fun `valor invalido ou vazio devolve null`() {
        assertEquals(null, CsvUtils.parseValor(""))
        assertEquals(null, CsvUtils.parseValor("   "))
        assertEquals(null, CsvUtils.parseValor("abc"))
        assertEquals(null, CsvUtils.parseValor("12,34,56"))
    }
}
