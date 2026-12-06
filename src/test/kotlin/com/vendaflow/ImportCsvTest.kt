package com.vendaflow

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Testes da importação de CSV (POST /api/importar-csv, via
 * [Database.importarCsvBytes]). A rota HTTP em si é coberta pelo e2e
 * local (auth 401, limite de 2 MB); aqui vão a lógica de importação e
 * os limites que não dependem do HTTP. Os testes de banco usam o
 * DB_PATH definido na hora de rodar o JUnit (um arquivo temporário),
 * com e-mails únicos por teste — nunca tocam no banco de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ImportCsvTest {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun novoUsuario() =
        Database.criarUsuarioEmail("import-${System.nanoTime()}@exemplo.com", "hash-teste")

    private fun csv(vararg linhas: String, cabecalho: String = CABECALHO_COMPLETO): ByteArray {
        val texto = (listOf(cabecalho) + linhas).joinToString("\r\n")
        return texto.toByteArray(Charsets.UTF_8)
    }

    private fun linha(
        nome: String = "Ana",
        email: String = "ana@exemplo.com",
        telefone: String = "11999999999",
        valor: String = "1.234,56",
        status: String = "Concluída",
        id: String = "999",
        data: String = "01/01/2020"
    ): String = "\"$id\";\"$nome\";\"$email\";\"$telefone\";\"$valor\";\"$status\";\"$data\""

    companion object {
        const val CABECALHO_COMPLETO =
            "\"ID\";\"Nome\";\"E-mail\";\"Telefone\";\"Valor (R$)\";\"Status\";\"Data de Cadastro\""
    }

    // ------------------------- Round-trip exportar → importar -------------------------

    @Test
    fun `round-trip exportar e importar no mesmo formato`() {
        val origem = novoUsuario()
        val destino = novoUsuario()
        Database.inserir(RegistroInput("Ana; \"Maria\"", "ana@exemplo.com", "11999999999", 1234.56, "Concluída"), origem)
        Database.inserir(RegistroInput("Beto", "beto@exemplo.com", "11888888888", 100.0, "Pendente"), origem)

        val exportado = Database.exportarCsvBytes(origem)
        val resultado = Database.importarCsvBytes(exportado, destino)

        assertEquals(2, resultado.importados)
        assertEquals(0, resultado.ignorados)
        assertTrue(resultado.erros.isEmpty())
        val importados = Database.listar("", "Todos", "nome-az", usuarioId = destino)
        assertEquals(listOf("Ana; \"Maria\"", "Beto"), importados.map { it.nome })
        assertEquals(1234.56, importados.first { it.nome.startsWith("Ana") }.valor, 0.001)
        // Nada foi importado no usuário de origem (além dos 2 que já tinha).
        assertEquals(2, Database.listar("", "Todos", "recentes", usuarioId = origem).size)
    }

    @Test
    fun `ID e Data de Cadastro do arquivo sao ignorados`() {
        val usuario = novoUsuario()
        val antes = System.currentTimeMillis()
        val resultado = Database.importarCsvBytes(
            csv(linha(id = "999", data = "01/01/2020")),
            usuario
        )
        assertEquals(1, resultado.importados)
        val registro = Database.listar("", "Todos", "recentes", usuarioId = usuario).single()
        assertTrue(registro.id != 999L)
        assertTrue(registro.createdAt >= antes)
    }

    @Test
    fun `cabecalho fora de ordem e com maiusculas diferentes funciona`() {
        val usuario = novoUsuario()
        val cabecalho = "\"status\";\"VALOR (R$)\";\"telefone\";\"E-MAIL\";\"nome\""
        val resultado = Database.importarCsvBytes(
            csv("\"Concluída\";\"10,50\";\"11999999999\";\"ana@exemplo.com\";\"Ana\"", cabecalho = cabecalho),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
        val registro = Database.listar("", "Todos", "recentes", usuarioId = usuario).single()
        assertEquals("Ana", registro.nome)
        assertEquals(10.5, registro.valor, 0.001)
    }

    // ------------------------- Importação parcial -------------------------

    @Test
    fun `linhas invalidas sao puladas e reportadas com o numero da linha`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csv(
                linha(nome = "Ana", email = "ana@exemplo.com"),
                linha(nome = "Beto", email = "nao-e-email"),
                linha(nome = "Cid", email = "cid@exemplo.com", valor = "-5,00"),
                linha(nome = "Duda", email = "duda@exemplo.com", status = "Inventado"),
                linha(nome = "", email = "ela@exemplo.com"),
                linha(nome = "Fabi", email = "fabi@exemplo.com", valor = "abc")
            ),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(5, resultado.ignorados)
        assertEquals(listOf(3, 4, 5, 6, 7), resultado.erros.map { it.linha })
        assertTrue(resultado.erros.any { it.motivo == "Informe um e-mail válido." })
        assertTrue(resultado.erros.any { it.motivo == "O valor não pode ser negativo." })
        assertTrue(resultado.erros.any { it.motivo == "Status inválido." })
        assertTrue(resultado.erros.any { it.motivo == "O nome é obrigatório." })
        assertTrue(resultado.erros.any { it.motivo.startsWith("Valor inválido:") })
        assertEquals(1, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `valor aceita pt-BR e formato simples`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csv(
                linha(nome = "Ana", email = "ana@exemplo.com", valor = "1.234,56"),
                linha(nome = "Beto", email = "beto@exemplo.com", valor = "1234.56"),
                linha(nome = "Cid", email = "cid@exemplo.com", valor = "100")
            ),
            usuario
        )
        assertEquals(3, resultado.importados)
        val valores = Database.listar("", "Todos", "nome-az", usuarioId = usuario).map { it.valor }
        assertEquals(listOf(1234.56, 1234.56, 100.0), valores)
    }

    // ------------------------- Duplicatas -------------------------

    @Test
    fun `e-mail ja cadastrado para o usuario e erro da linha`() {
        val usuario = novoUsuario()
        Database.inserir(RegistroInput("Ana", "ana@exemplo.com", "11999999999", 10.0, "Concluída"), usuario)
        val resultado = Database.importarCsvBytes(
            csv(
                linha(nome = "Ana 2", email = "ANA@exemplo.com"),
                linha(nome = "Beto", email = "beto@exemplo.com")
            ),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(1, resultado.ignorados)
        assertEquals(2, resultado.erros.single().linha)
        assertTrue(resultado.erros.single().motivo.contains("E-mail já cadastrado"))
        assertEquals(2, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `e-mail repetido dentro do arquivo so importa a primeira linha`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csv(
                linha(nome = "Ana", email = "ana@exemplo.com"),
                linha(nome = "Ana 2", email = "ana@exemplo.com")
            ),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(1, resultado.ignorados)
        assertEquals(3, resultado.erros.single().linha)
    }

    @Test
    fun `mesmo e-mail em outro usuario nao e duplicata`() {
        val usuarioA = novoUsuario()
        val usuarioB = novoUsuario()
        Database.inserir(RegistroInput("Ana", "ana@exemplo.com", "11999999999", 10.0, "Concluída"), usuarioA)
        val resultado = Database.importarCsvBytes(csv(linha()), usuarioB)
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
    }

    // ------------------------- Arquivo inválido -------------------------

    @Test
    fun `coluna obrigatoria faltando nomeia a coluna`() {
        val usuario = novoUsuario()
        val semStatus = "\"ID\";\"Nome\";\"E-mail\";\"Telefone\";\"Valor (R$)\";\"Data de Cadastro\""
        val erro = assertFailsWith<Database.CsvImportInvalido> {
            Database.importarCsvBytes(csv(linha(), cabecalho = semStatus), usuario)
        }
        assertEquals(400, erro.httpStatus)
        assertTrue(erro.message!!.contains("Status"))
    }

    @Test
    fun `arquivo vazio e so com cabecalho respondem 400`() {
        val usuario = novoUsuario()
        val vazio = assertFailsWith<Database.CsvImportInvalido> {
            Database.importarCsvBytes(byteArrayOf(), usuario)
        }
        assertEquals(400, vazio.httpStatus)
        val soCabecalho = assertFailsWith<Database.CsvImportInvalido> {
            Database.importarCsvBytes(csv(), usuario)
        }
        assertEquals(400, soCabecalho.httpStatus)
    }

    @Test
    fun `mais de 5000 linhas responde 413 e nada e importado`() {
        val usuario = novoUsuario()
        val linhas = (1..5001).map { i ->
            linha(nome = "Cliente $i", email = "c$i@exemplo.com")
        }
        val erro = assertFailsWith<Database.CsvImportInvalido> {
            Database.importarCsvBytes(csv(*linhas.toTypedArray()), usuario)
        }
        assertEquals(413, erro.httpStatus)
        assertEquals(0, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `lista de erros e limitada a 50 mas o total vai em ignorados`() {
        val usuario = novoUsuario()
        val linhas = (1..60).map { i ->
            linha(nome = "Cliente $i", email = "nao-e-email-$i")
        }
        val resultado = Database.importarCsvBytes(csv(*linhas.toTypedArray()), usuario)
        assertEquals(0, resultado.importados)
        assertEquals(60, resultado.ignorados)
        assertEquals(50, resultado.erros.size)
    }

    @Test
    fun `arquivo com BOM e so com LF importa normal`() {
        val usuario = novoUsuario()
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val texto = "$CABECALHO_COMPLETO\n" + linha(nome = "Ana", email = "ana@exemplo.com")
        val resultado = Database.importarCsvBytes(bom + texto.toByteArray(Charsets.UTF_8), usuario)
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
    }

    // ------------------------- Detecção de delimitador na importação -------------------------

    private fun linhaDelim(
        delimitador: String,
        nome: String = "Ana",
        email: String = "ana@exemplo.com",
        telefone: String = "11999999999",
        valor: String = "1.234,56",
        status: String = "Concluída",
        id: String = "999",
        data: String = "01/01/2020"
    ): String = listOf(id, nome, email, telefone, valor, status, data)
        .joinToString(delimitador) { "\"$it\"" }

    private fun cabecalhoDelim(delimitador: String): String =
        listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro")
            .joinToString(delimitador) { "\"$it\"" }

    private fun csvDelim(delimitador: String, vararg linhas: String): ByteArray {
        val texto = (listOf(cabecalhoDelim(delimitador)) + linhas).joinToString("\r\n")
        return texto.toByteArray(Charsets.UTF_8)
    }

    @Test
    fun `importa CSV com virgula`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csvDelim(",", linhaDelim(","), linhaDelim(",", nome = "Beto", email = "beto@exemplo.com")),
            usuario
        )
        assertEquals(2, resultado.importados)
        assertEquals(0, resultado.ignorados)
        assertEquals(2, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `importa CSV com tab`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csvDelim("\t", linhaDelim("\t")),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
    }

    @Test
    fun `importa CSV com pipe`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csvDelim("|", linhaDelim("|")),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
    }

    @Test
    fun `ponto e virgula dentro de aspas nao confunde a deteccao de virgula`() {
        val usuario = novoUsuario()
        val resultado = Database.importarCsvBytes(
            csvDelim(",", linhaDelim(",", nome = "Ana; Maria")),
            usuario
        )
        assertEquals(1, resultado.importados)
        assertEquals("Ana; Maria", Database.listar("", "Todos", "recentes", usuarioId = usuario)[0].nome)
    }

    // ------------------------- Prévia da importação -------------------------

    @Test
    fun `previa devolve delimitador colunas linhas e contagens sem importar nada`() {
        val usuario = novoUsuario()
        val previa = Database.preverImportacaoCsvBytes(
            csv(
                linha(),
                linha(nome = "Beto", email = "beto@exemplo.com"),
                linha(nome = "", email = "ruim@exemplo.com")
            ),
            usuario
        )
        assertEquals(";", previa.delimitador)
        assertEquals(listOf("Nome", "E-mail", "Telefone", "Valor (R$)", "Status"), previa.colunas)
        assertEquals(3, previa.totalLinhas)
        assertEquals(2, previa.validas)
        assertEquals(1, previa.invalidas)
        assertEquals(1, previa.erros.size)
        assertEquals(4, previa.erros[0].linha)
        assertEquals(3, previa.linhas.size)
        assertEquals("Ana", previa.linhas[0][0])
        assertEquals("ana@exemplo.com", previa.linhas[0][1])
        // Nada foi importado.
        assertEquals(0, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `previa detecta virgula e mapeia as colunas`() {
        val usuario = novoUsuario()
        val previa = Database.preverImportacaoCsvBytes(
            csvDelim(",", linhaDelim(",")),
            usuario
        )
        assertEquals(",", previa.delimitador)
        assertEquals(1, previa.totalLinhas)
        assertEquals(1, previa.validas)
        assertEquals(0, previa.invalidas)
        assertEquals("1.234,56", previa.linhas[0][3])
    }

    @Test
    fun `previa mostra no maximo 10 linhas e 10 erros`() {
        val usuario = novoUsuario()
        val linhas = (1..12).map { i -> linha(nome = "Cliente $i", email = "nao-e-email-$i") }
        val previa = Database.preverImportacaoCsvBytes(csv(*linhas.toTypedArray()), usuario)
        assertEquals(12, previa.totalLinhas)
        assertEquals(0, previa.validas)
        assertEquals(12, previa.invalidas)
        assertEquals(10, previa.linhas.size)
        assertEquals(10, previa.erros.size)
        assertEquals(0, Database.listar("", "Todos", "recentes", usuarioId = usuario).size)
    }

    @Test
    fun `previa de arquivo vazio responde 400`() {
        val usuario = novoUsuario()
        val erro = assertFailsWith<Database.CsvImportInvalido> {
            Database.preverImportacaoCsvBytes(byteArrayOf(), usuario)
        }
        assertEquals(400, erro.httpStatus)
    }
}
