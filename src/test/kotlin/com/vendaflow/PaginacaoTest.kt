package com.vendaflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaginacaoTest {

    @Test
    fun `sem parametros usa padroes`() {
        val (p, erro) = Paginacao.parse(null, null)
        assertNull(erro)
        assertEquals(Paginacao(1, 100), p)
        assertEquals(0L, p!!.offset)
    }

    @Test
    fun `parametros validos e offset`() {
        val (p, erro) = Paginacao.parse("3", "20")
        assertNull(erro)
        assertEquals(Paginacao(3, 20), p)
        assertEquals(40L, p!!.offset)
    }

    @Test
    fun `limite maximo e 200`() {
        val (p, erro) = Paginacao.parse("1", "200")
        assertNull(erro)
        assertEquals(200, p!!.limit)
    }

    @Test
    fun `pagina zero negativa e nao numerica sao invalidas`() {
        for (raw in listOf("0", "-1", "abc", "1.5")) {
            val (p, erro) = Paginacao.parse(raw, null)
            assertNull(p, "page=$raw deveria ser inválida")
            assertEquals("Página inválida. Use um valor maior ou igual a 1.", erro)
        }
    }

    @Test
    fun `limite zero acima de 200 e nao numerico sao invalidos`() {
        for (raw in listOf("0", "-5", "201", "abc")) {
            val (p, erro) = Paginacao.parse(null, raw)
            assertNull(p, "limit=$raw deveria ser inválido")
            assertEquals("Limite inválido. Use um valor entre 1 e 200.", erro)
        }
    }

    @Test
    fun `parametros em branco usam padroes`() {
        val (p, erro) = Paginacao.parse("", "  ")
        assertNull(erro)
        assertEquals(Paginacao(1, 100), p)
    }

    @Test
    fun `offset e Long e pagina absurda nao volta para a primeira`() {
        val (p, erro) = Paginacao.parse("2147483647", "200")
        assertNull(erro)
        assertEquals(429496729200L, p!!.offset)
        assertTrue(p.offset > 0)
    }
}
