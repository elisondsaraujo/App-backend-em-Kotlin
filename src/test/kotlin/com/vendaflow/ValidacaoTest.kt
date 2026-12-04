package com.vendaflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ValidacaoTest {

    private fun input(
        nome: String = "Ana Paula",
        email: String = "ana@example.com",
        telefone: String = "(11) 98765-4321",
        valor: Double = 100.0,
        status: String = "Pendente"
    ) = RegistroInput(nome, email, telefone, valor, status)

    @Test
    fun `input valido retorna null`() {
        assertNull(Validacao.validar(input()))
    }

    @Test
    fun `nome em branco e nome muito longo`() {
        assertEquals("O nome é obrigatório.", Validacao.validar(input(nome = "   ")))
        assertEquals(
            "O nome deve ter no máximo 120 caracteres.",
            Validacao.validar(input(nome = "a".repeat(121)))
        )
    }

    @Test
    fun `email invalido e email muito longo`() {
        assertEquals("Informe um e-mail válido.", Validacao.validar(input(email = "sem-arroba")))
        assertEquals("Informe um e-mail válido.", Validacao.validar(input(email = "a@b")))
        assertEquals(
            "Informe um e-mail válido.",
            Validacao.validar(input(email = "a".repeat(155) + "@exemplo.com"))
        )
    }

    @Test
    fun `telefone em branco e telefone muito longo`() {
        assertEquals("O telefone é obrigatório.", Validacao.validar(input(telefone = "")))
        assertEquals(
            "O telefone deve ter no máximo 30 caracteres.",
            Validacao.validar(input(telefone = "1".repeat(31)))
        )
    }

    @Test
    fun `valor negativo, infinito e muito alto`() {
        assertEquals("O valor não pode ser negativo.", Validacao.validar(input(valor = -1.0)))
        assertEquals("O valor não pode ser negativo.", Validacao.validar(input(valor = Double.NaN)))
        assertEquals("O valor não pode ser negativo.", Validacao.validar(input(valor = Double.POSITIVE_INFINITY)))
        assertEquals("Valor muito alto.", Validacao.validar(input(valor = 1_000_000_001.0)))
    }

    @Test
    fun `status fora da lista`() {
        assertEquals("Status inválido.", Validacao.validar(input(status = "Todos")))
        assertEquals("Status inválido.", Validacao.validar(input(status = "concluída")))
    }

    @Test
    fun `todos os status validos passam`() {
        for (status in Database.validStatuses) {
            assertNull(Validacao.validar(input(status = status)), "status $status deveria ser válido")
        }
    }
}
