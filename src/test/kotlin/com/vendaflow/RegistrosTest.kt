package com.vendaflow

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Testes de atualização de registros (PUT /api/registros/{id}, via
 * [Database.atualizar]) — a base da edição inline na tabela. A rota HTTP
 * em si é coberta pelo e2e local (auth 401, isolamento 404, validação
 * 400); aqui vão a lógica de atualização e o isolamento por usuário.
 * Segue o padrão dos outros testes: DB_PATH temporário, nunca o banco
 * de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistrosTest {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("reg-${System.nanoTime()}@exemplo.com", "hash-teste")

    @Test
    fun `atualizar devolve o registro com os novos valores`() {
        val usuario = novoUsuario()
        val criado = Database.inserir(
            RegistroInput("Ana", "ana@exemplo.com", "11999999999", 100.0, "Pendente"), usuario
        )
        val atualizado = Database.atualizar(
            criado.id,
            RegistroInput("Ana Maria", "ana.maria@exemplo.com", "11888888888", 1234.56, "Concluída"),
            usuario
        )
        assertNotNull(atualizado)
        assertEquals("Ana Maria", atualizado.nome)
        assertEquals("ana.maria@exemplo.com", atualizado.email)
        assertEquals("11888888888", atualizado.telefone)
        assertEquals(1234.56, atualizado.valor, 0.001)
        assertEquals("Concluída", atualizado.status)
        // A lista reflete a atualização.
        val lista = Database.listar("", "Todos", "recentes", usuarioId = usuario)
        assertEquals(1, lista.size)
        assertEquals("Ana Maria", lista[0].nome)
    }

    @Test
    fun `atualizar registro de outro usuario devolve null`() {
        val a = novoUsuario()
        val b = novoUsuario()
        val criado = Database.inserir(
            RegistroInput("Beto", "beto@exemplo.com", "11999999999", 50.0, "Pendente"), a
        )
        assertNull(
            Database.atualizar(
                criado.id,
                RegistroInput("Invadido", "x@exemplo.com", "11999999999", 1.0, "Pendente"), b
            )
        )
        // O registro de A continua intacto.
        val lista = Database.listar("", "Todos", "recentes", usuarioId = a)
        assertEquals(1, lista.size)
        assertEquals("Beto", lista[0].nome)
    }

    @Test
    fun `atualizar id inexistente devolve null`() {
        val usuario = novoUsuario()
        assertNull(
            Database.atualizar(
                999999999L,
                RegistroInput("X", "x@exemplo.com", "11999999999", 1.0, "Pendente"), usuario
            )
        )
    }

    @Test
    fun `atualizar apara espacos de nome e email`() {
        val usuario = novoUsuario()
        val criado = Database.inserir(
            RegistroInput("Ana", "ana@exemplo.com", "11999999999", 100.0, "Pendente"), usuario
        )
        val atualizado = Database.atualizar(
            criado.id,
            RegistroInput("  Ana Maria  ", "  ana@exemplo.com  ", "11999999999", 100.0, "Pendente"),
            usuario
        )
        assertNotNull(atualizado)
        assertEquals("Ana Maria", atualizado.nome)
        assertEquals("ana@exemplo.com", atualizado.email)
    }
}
