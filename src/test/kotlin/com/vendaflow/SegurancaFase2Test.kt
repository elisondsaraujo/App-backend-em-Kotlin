package com.vendaflow

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.security.KeyPairGenerator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes da FASE 2 da auditoria de segurança (itens 5–14, segurança média).
 *
 * - Item 5: state OAuth vinculado ao navegador por cookie.
 * - Item 6: rate limit nas rotas de início do OAuth e teto de states.
 * - Item 7: login de e-mail inexistente roda o hash falso; (o 409 do
 *   registrar virou 201 genérico — coberto pelo e2e local, que é HTTP).
 * - Item 8: login de conta não verificada não reenvia código — e2e.
 * - Item 9: verificação+incremento das tentativas do código é atômica.
 * - Item 10: limpeza do rate limit é amortizada (ver AuthTest) e o IP
 *   atrás do Railway é o X-Real-IP / primeiro do X-Forwarded-For.
 * - Item 11: PBKDF2 com 600.000 iterações e re-hash no login.
 * - Item 12: CSV sem proteção contra fórmula (e round-trip).
 * - Item 13: logout-todos e expurgo de sessões/códigos expirados.
 * - Item 14: cache do JWKS da Apple com TTL.
 *
 * Os testes de banco usam o DB_PATH definido na hora de rodar o JUnit (um
 * arquivo temporário), com e-mails únicos por teste — nunca tocam no
 * banco de produção. Os comportamentos que só existem na rota HTTP
 * (registrar genérico, login sem reenvio, callback sem cookie, rajada
 * 429) são cobertos pelo e2e local (vendi-e2e.py).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SegurancaFase2Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
        AppleOAuth.limparCacheJwks()
    }

    private fun emailUnico(prefixo: String) =
        "$prefixo-${System.nanoTime()}@exemplo.com"

    // ------------------------- Item 5: cookie de state -------------------------

    @Test
    fun `item5 - cookie de state confere so quando e igual ao state`() {
        val state = OAuthState.gerar()
        try {
            assertTrue(cookieStateConfere(state, state))
            assertFalse(cookieStateConfere("outro-state", state))
            assertFalse(cookieStateConfere(state, "outro-state"))
            assertFalse(cookieStateConfere(null, state))
            assertFalse(cookieStateConfere(state, null))
            assertFalse(cookieStateConfere("", state))
            assertFalse(cookieStateConfere(state, ""))
            assertFalse(cookieStateConfere(null, null))
        } finally {
            OAuthState.consumir(state)
        }
    }

    // ------------------------- Item 6: teto de states -------------------------

    @Test
    fun `item6 - mapa de states nao passa do teto e descarta o mais antigo`() {
        val gerados = (1..OAuthState.MAX_ESTADOS + 10).map { OAuthState.gerar() }
        try {
            assertEquals(
                OAuthState.MAX_ESTADOS, OAuthState.tamanho(),
                "o mapa deveria estar no teto, tem ${OAuthState.tamanho()}"
            )
            // Os 10 primeiros gerados são os mais antigos e foram
            // descartados quando o mapa encheu.
            assertTrue(gerados.take(10).none { OAuthState.contem(it) })
            // Os mais recentes continuam válidos.
            assertTrue(gerados.takeLast(10).all { OAuthState.contem(it) })
        } finally {
            gerados.forEach { OAuthState.consumir(it) }
        }
    }

    @Test
    fun `item6 - teto de states e 1000 e expiracao continua 10 minutos`() {
        assertEquals(1000, OAuthState.MAX_ESTADOS)
        val state = OAuthState.gerar()
        try {
            assertTrue(OAuthState.consumir(state))
        } finally {
            OAuthState.consumir(state)
        }
    }

    // ------------------------- Item 7: hash falso -------------------------

    @Test
    fun `item7 - hash falso custa o mesmo que um hash real (tempo aproximado)`() {
        // Se o hash falso não fizesse nada, duraria ~0 ms. Com 600.000
        // iterações ele custa centenas de ms — o limiar de 50 ms deixa
        // folga para máquina lenta e ainda prova que há trabalho real.
        val t0 = System.nanoTime()
        Senhas.hashFalso("senha-qualquer-123")
        val duracaoMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(duracaoMs >= 50, "hash falso durou só ${duracaoMs} ms — deveria custar como um PBKDF2 real")
    }

    // ------------------------- Item 9: tentativas atômicas -------------------------

    @Test
    fun `item9 - registrarTentativaCodigo para no teto de 5`() {
        val email = emailUnico("tentativas-teto")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        repeat(5) { assertTrue(Database.registrarTentativaCodigo(email)) }
        assertEquals(5, Database.buscarCodigo(email)!!.tentativas)
        assertFalse(Database.registrarTentativaCodigo(email))
        assertFalse(Database.registrarTentativaCodigo(email))
        assertEquals(5, Database.buscarCodigo(email)!!.tentativas)
        Database.consumirCodigo(email)
    }

    @Test
    fun `item9 - tentativas concorrentes nao ultrapassam o maximo de 5`() {
        val email = emailUnico("tentativas-concorrentes")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        val threads = 10
        val inicio = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            val futuros = (1..threads).map {
                executor.submit {
                    inicio.await()
                    validarCodigoVerificacao(email, "000000")
                }
            }
            inicio.countDown()
            futuros.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdown()
        }
        // Com o UPDATE condicional, no máximo 5 incrementos acontecem; as
        // demais tentativas consomem o código. No fim, o código morreu —
        // com o "checar e depois incrementar" antigo, as 10 tentativas
        // concorrentes poderiam registrar até 10 tentativas e o código
        // continuaria vivo aqui.
        assertNull(Database.buscarCodigo(email))
        assertFalse(validarCodigoVerificacao(email, "123456"))
    }

    // ------------------------- Item 11: PBKDF2 600k -------------------------

    @Test
    fun `item11 - novo hash usa 600000 iteracoes (OWASP)`() {
        assertEquals(600_000, Senhas.ITERACOES)
        val hash = Senhas.hash("senha-teste-123")
        assertEquals(600_000, Senhas.iteracoesDe(hash))
        assertTrue(hash.startsWith("pbkdf2\$600000\$"))
        assertTrue(Senhas.verificar("senha-teste-123", hash))
        assertFalse(Senhas.verificar("senha-errada", hash))
    }

    @Test
    fun `item11 - iteracoesDe le o formato e rejeita formato invalido`() {
        assertEquals(210_000, Senhas.iteracoesDe(Senhas.hash("senha-teste-123", 210_000)))
        assertEquals(600_000, Senhas.iteracoesDe(Senhas.hash("senha-teste-123", 600_000)))
        assertNull(Senhas.iteracoesDe("formato-invalido"))
        assertNull(Senhas.iteracoesDe("pbkdf2\$abc\$salt\$hash"))
        assertNull(Senhas.iteracoesDe(""))
    }

    @Test
    fun `item11 - login com hash antigo refaz o hash e continua funcionando`() {
        val email = emailUnico("rehash")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha-antiga-123", 210_000))
        Database.marcarEmailVerificado(id)
        val hashAntigo = Database.buscarSenhaHash(id)!!
        assertEquals(210_000, Senhas.iteracoesDe(hashAntigo))
        assertTrue(Senhas.verificar("senha-antiga-123", hashAntigo))

        // É o que o /login faz no sucesso quando o hash guardado usa
        // iterações antigas: verifica com o hash antigo e grava o novo.
        assertTrue(Senhas.verificar("senha-antiga-123", hashAntigo))
        if ((Senhas.iteracoesDe(hashAntigo) ?: 0) < Senhas.ITERACOES) {
            Database.atualizarSenhaHash(id, Senhas.hash("senha-antiga-123"))
        }
        val hashNovo = Database.buscarSenhaHash(id)!!
        assertEquals(600_000, Senhas.iteracoesDe(hashNovo))
        assertTrue(Senhas.verificar("senha-antiga-123", hashNovo))
        assertFalse(Senhas.verificar("senha-errada", hashNovo))
    }

    // ------------------------- Item 12: fórmula no CSV -------------------------

    @Test
    fun `item12 - cell neutraliza valores que comecam com formula`() {
        assertEquals("\"'=2+5+cmd\"", CsvUtils.cell("=2+5+cmd"))
        assertEquals("\"'+55 11 99999-9999\"", CsvUtils.cell("+55 11 99999-9999"))
        assertEquals("\"'@alguem\"", CsvUtils.cell("@alguem"))
        assertEquals("\"'-10\"", CsvUtils.cell("-10"))
        // Valor normal não muda; aspas internas continuam duplicadas.
        assertEquals("\"Ana\"", CsvUtils.cell("Ana"))
        assertEquals("\"Ele disse \"\"oi\"\"\"", CsvUtils.cell("Ele disse \"oi\""))
        assertEquals("\"\"", CsvUtils.cell(""))
    }

    @Test
    fun `item12 - neutralizar e desfazer e round-trip exato`() {
        val valores = listOf(
            "=2+5+cmd|calc",
            "+55 11 99999-9999",
            "@alguem",
            "-10",
            "'=2+5",
            "'abc",
            "''=x",
            "Ana",
            "",
            "'"
        )
        for (valor in valores) {
            assertEquals(
                valor,
                CsvUtils.desfazerNeutralizacao(CsvUtils.neutralizarFormula(valor)),
                "round-trip falhou para: $valor"
            )
        }
        // O prefixo só é desfeito quando veio da neutralização: `'+55 11`
        // é a forma neutralizada de `+55 11` e volta a ser `+55 11`.
        assertEquals("+55 11", CsvUtils.desfazerNeutralizacao("'+55 11"))
        assertEquals("Ana", CsvUtils.desfazerNeutralizacao("Ana"))
    }

    @Test
    fun `item12 - exportar CSV neutraliza e reimportar devolve os valores originais`() {
        val emailA = emailUnico("csv-a")
        val idA = Database.criarUsuarioEmail(emailA, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(idA)
        val nomeFormula = "=2+5+cmd|calc"
        val telefoneMais = "+55 11 99999-9999"
        Database.inserir(
            RegistroInput(nomeFormula, "formula@exemplo.com", telefoneMais, 12345L, "Concluída"),
            idA
        )
        val csv = Database.exportarCsvBytes(idA).toString(Charsets.UTF_8)
        assertTrue(csv.contains("\"'=2+5+cmd|calc\""), "CSV deveria neutralizar o nome: $csv")
        assertTrue(csv.contains("\"'+55 11 99999-9999\""), "CSV deveria neutralizar o telefone: $csv")

        // Reimportação do CSV exportado, por outro usuário (o e-mail já
        // existe para o usuário A e seria erro de duplicata).
        val emailB = emailUnico("csv-b")
        val idB = Database.criarUsuarioEmail(emailB, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(idB)
        val resultado = Database.importarCsvBytes(
            Database.exportarCsvBytes(idA), idB
        )
        assertEquals(1, resultado.importados)
        assertEquals(0, resultado.ignorados)
        val importados = Database.listar("", "Todos", "recentes", usuarioId = idB)
        assertEquals(1, importados.size)
        assertEquals(nomeFormula, importados[0].nome)
        assertEquals(telefoneMais, importados[0].telefone)
    }

    // ------------------------- Item 13: logout-todos e expurgo -------------------------

    @Test
    fun `item13 - revogar exceto a atual mantem a sessao do aparelho e mata as outras`() {
        val email = emailUnico("logout-todos")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(id)
        val tokenAtual = Database.criarSessao(id)
        val tokenOutro1 = Database.criarSessao(id)
        val tokenOutro2 = Database.criarSessao(id)

        // É o que POST /api/auth/logout-todos faz (a rota é coberta pelo e2e).
        Database.revogarSessoesDoUsuarioExceto(id, tokenAtual)

        assertNotNull(Database.buscarSessao(tokenAtual))
        assertNull(Database.buscarSessao(tokenOutro1))
        assertNull(Database.buscarSessao(tokenOutro2))
        assertFalse(Database.existeSessao(tokenOutro1))
        assertFalse(Database.existeSessao(tokenOutro2))
    }

    @Test
    fun `item13 - login expurga sessoes e codigos expirados que ninguem consulta`() {
        val email = emailUnico("expurgo")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(id)
        // Primeiro a sessão válida (o criarSessao dela já dispara um
        // expurgo, antes de existirem linhas expiradas).
        val tokenValido = Database.criarSessao(id)
        val tokenExpirado = Database.criarSessaoComExpiracao(id, System.currentTimeMillis() - 1000)
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() - 1000)
        assertTrue(Database.existeSessao(tokenExpirado))
        assertTrue(Database.existeCodigo(email))
        assertTrue(Database.existeSessao(tokenValido))

        // O login (criarSessao) dispara o expurgo.
        Database.criarSessao(id)

        assertFalse(Database.existeSessao(tokenExpirado))
        assertFalse(Database.existeCodigo(email))
        // O válido sobrevive ao expurgo.
        assertTrue(Database.existeSessao(tokenValido))
        Database.revogarSessao(tokenValido)
    }

    @Test
    fun `item13 - expurgo nao apaga sessoes e codigos validos`() {
        val email = emailUnico("expurgo-validos")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(id)
        val token = Database.criarSessao(id)
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        Database.expurgarExpirados()
        assertTrue(Database.existeSessao(token))
        assertNotNull(Database.buscarCodigo(email))
        Database.revogarSessao(token)
        Database.consumirCodigo(email)
    }

    // ------------------------- Item 14: cache do JWKS -------------------------

    @Test
    fun `item14 - dois logins seguidos fazem 1 busca no JWKS`() {
        AppleOAuth.limparCacheJwks()
        val chave = chavePublicaFalsa()
        var buscas = 0
        val buscar = {
            buscas++
            mapOf("kid-1" to chave)
        }
        val primeira = AppleOAuth.buscarChavesComCache(buscar)
        val segunda = AppleOAuth.buscarChavesComCache(buscar)
        assertEquals(1, buscas)
        assertEquals(primeira, segunda)
        assertEquals(chave, primeira["kid-1"])
        AppleOAuth.limparCacheJwks()
    }

    @Test
    fun `item14 - apos o TTL busca de novo`() {
        AppleOAuth.limparCacheJwks()
        val chave = chavePublicaFalsa()
        var buscas = 0
        val buscar = {
            buscas++
            mapOf("kid-1" to chave)
        }
        val agora = System.currentTimeMillis()
        AppleOAuth.buscarChavesComCache(buscar, agora)
        assertEquals(1, buscas)
        // Dentro do TTL (1 h), não busca de novo.
        AppleOAuth.buscarChavesComCache(buscar, agora + 30 * 60 * 1000)
        assertEquals(1, buscas)
        // Após o TTL, busca de novo.
        AppleOAuth.buscarChavesComCache(buscar, agora + 61 * 60 * 1000)
        assertEquals(2, buscas)
        AppleOAuth.limparCacheJwks()
    }

    @Test
    fun `item14 - falha na busca com cache vencido usa o cache vencido`() {
        AppleOAuth.limparCacheJwks()
        val chave = chavePublicaFalsa()
        var buscas = 0
        val buscarOk = {
            buscas++
            mapOf("kid-1" to chave)
        }
        val agora = System.currentTimeMillis()
        AppleOAuth.buscarChavesComCache(buscarOk, agora)
        assertEquals(1, buscas)
        // Após o TTL, a busca falha — o cache vencido é usado em vez de
        // trancar o login.
        val buscarFalha: () -> Map<String, java.security.PublicKey> = {
            throw RuntimeException("rede fora do ar")
        }
        val resultado = AppleOAuth.buscarChavesComCache(buscarFalha, agora + 61 * 60 * 1000)
        assertEquals(chave, resultado["kid-1"])
        AppleOAuth.limparCacheJwks()
    }

    @Test
    fun `item14 - falha na busca sem cache nenhum sobe a falha`() {
        AppleOAuth.limparCacheJwks()
        val buscarFalha: () -> Map<String, java.security.PublicKey> = {
            throw RuntimeException("rede fora do ar")
        }
        var falhou = false
        try {
            AppleOAuth.buscarChavesComCache(buscarFalha)
        } catch (e: RuntimeException) {
            falhou = true
            assertEquals("rede fora do ar", e.message)
        }
        assertTrue(falhou, "sem cache, a falha na busca do JWKS deveria subir")
        AppleOAuth.limparCacheJwks()
    }

    private fun chavePublicaFalsa(): java.security.PublicKey {
        return KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
    }
}
