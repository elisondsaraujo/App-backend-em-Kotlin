package com.vendaflow

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ValidacaoTest {

    private fun input(
        nome: String = "Ana Paula",
        email: String = "ana@example.com",
        telefone: String = "(11) 98765-4321",
        valor: Long = 10000L,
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
    fun `valor negativo e muito alto`() {
        // Long não tem NaN nem infinito: o JSON inválido nem chega aqui
        // (400 de JSON inválido na rota) — o que a validação vê é o sinal
        // e o teto, em centavos (R$ 1.000.000.000 = 100.000.000.000).
        assertEquals("O valor não pode ser negativo.", Validacao.validar(input(valor = -1L)))
        assertEquals("Valor muito alto.", Validacao.validar(input(valor = 100_000_000_001L)))
        assertNull(Validacao.validar(input(valor = 100_000_000_000L)))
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
