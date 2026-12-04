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
}
