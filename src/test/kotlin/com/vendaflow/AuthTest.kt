package com.vendaflow

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.security.KeyPairGenerator
import java.security.Signature
import java.sql.SQLException
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes de autenticação. Os testes de banco usam o DB_PATH definido na
 * hora de rodar o JUnit (um arquivo temporário), com e-mails únicos por
 * teste — nunca tocam no banco de produção.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthTest {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    private fun emailUnico(prefixo: String) =
        "$prefixo-${System.nanoTime()}@exemplo.com"

    // ------------------------- Senhas (PBKDF2) -------------------------

    @Test
    fun `hash e verificacao de senha`() {
        val hash = Senhas.hash("senha-secreta-123")
        assertTrue(hash.startsWith("pbkdf2\$600000\$"))
        assertTrue(Senhas.verificar("senha-secreta-123", hash))
        assertFalse(Senhas.verificar("senha-errada", hash))
        assertFalse(Senhas.verificar("", hash))
    }

    @Test
    fun `dois hashes da mesma senha sao diferentes (salt aleatorio)`() {
        val h1 = Senhas.hash("mesma-senha")
        val h2 = Senhas.hash("mesma-senha")
        assertNotEquals(h1, h2)
        assertTrue(Senhas.verificar("mesma-senha", h1))
        assertTrue(Senhas.verificar("mesma-senha", h2))
    }

    @Test
    fun `hash invalido nao verifica`() {
        assertFalse(Senhas.verificar("qualquer", "lixo"))
        assertFalse(Senhas.verificar("qualquer", ""))
        assertFalse(Senhas.verificar("qualquer", "pbkdf2\$1\$a\$b"))
    }

    // ------------------------- Tokens de sessão -------------------------

    @Test
    fun `tokens sao unicos e o hash e deterministico`() {
        val t1 = Tokens.gerar()
        val t2 = Tokens.gerar()
        assertNotEquals(t1, t2)
        assertEquals(Tokens.hash(t1), Tokens.hash(t1))
        assertNotEquals(Tokens.hash(t1), Tokens.hash(t2))
        assertNotEquals(t1, Tokens.hash(t1))
        assertTrue(t1.length >= 40)
    }

    // ------------------------- Códigos de verificação -------------------------

    @Test
    fun `codigo tem 6 digitos e o hash confere`() {
        val codigo = Codigos.gerar()
        assertEquals(6, codigo.length)
        assertTrue(codigo.all { it.isDigit() })
        assertEquals(Codigos.hash(codigo), Codigos.hash(codigo))
        assertNotEquals(Codigos.hash(codigo), Codigos.hash("000000"))
    }

    // ------------------------- Rate limit -------------------------

    @Test
    fun `rate limit bloqueia apos o maximo e libera na proxima janela`() {
        RateLimit.limpar()
        val chave = "teste-${System.nanoTime()}"
        repeat(3) { assertTrue(RateLimit.tentar(chave, 3, 200)) }
        assertFalse(RateLimit.tentar(chave, 3, 200))
        Thread.sleep(250)
        assertTrue(RateLimit.tentar(chave, 3, 200))
    }

    // ------------------------- Validação de e-mail -------------------------

    @Test
    fun `sintaxe de e-mail`() {
        assertTrue(EmailUtil.sintaxeValida("ana@empresa.com.br"))
        assertFalse(EmailUtil.sintaxeValida("sem-arroba"))
        assertFalse(EmailUtil.sintaxeValida("a@b"))
        assertFalse(EmailUtil.sintaxeValida("a b@c.com"))
        assertFalse(EmailUtil.sintaxeValida("a".repeat(155) + "@exemplo.com"))
    }

    @Test
    fun `dominio sem MX ou com DNS indisponivel nunca retorna OK`() {
        // Em produção (DNS funcionando) um domínio inventado não tem MX.
        // Nesta VM o DNS é bloqueado e o resultado é ERRO_DNS — os dois
        // são aceitáveis aqui; o que não pode acontecer é dizer que existe.
        val resultado = EmailUtil.verificarDominio("alguem@dominio-inventado-xyz-98765.com")
        assertTrue(resultado == EmailUtil.DominioStatus.SEM_MX || resultado == EmailUtil.DominioStatus.ERRO_DNS)
    }

    // ------------------------- Usuários e sessões (banco) -------------------------

    @Test
    fun `criar e buscar usuario por e-mail`() {
        val email = emailUnico("usuario")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        val usuario = Database.buscarUsuarioPorEmail(email)
        assertNotNull(usuario)
        assertEquals(id, usuario.id)
        assertEquals("email", usuario.provider)
        assertFalse(usuario.emailVerificado)
        assertEquals(email, Database.buscarUsuarioPorId(id)?.email)
    }

    @Test
    fun `e-mail duplicado e rejeitado`() {
        val email = emailUnico("duplicado")
        Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        assertFailsWith<SQLException> {
            Database.criarUsuarioEmail(email, Senhas.hash("outra-senha"))
        }
    }

    @Test
    fun `sessao valida, expirada e revogada`() {
        val email = emailUnico("sessao")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        val token = Database.criarSessao(id)
        val sessao = Database.buscarSessao(token)
        assertNotNull(sessao)
        assertEquals(id, sessao.usuarioId)

        assertNull(Database.buscarSessao("token-que-nao-existe"))

        val tokenExpirado = Database.criarSessaoComExpiracao(id, System.currentTimeMillis() - 1000)
        assertNull(Database.buscarSessao(tokenExpirado))

        Database.revogarSessao(token)
        assertNull(Database.buscarSessao(token))
    }

    @Test
    fun `marcar e-mail verificado e buscar hash da senha`() {
        val email = emailUnico("verificado")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        assertFalse(Database.buscarUsuarioPorEmail(email)!!.emailVerificado)
        Database.marcarEmailVerificado(id)
        assertTrue(Database.buscarUsuarioPorEmail(email)!!.emailVerificado)
        val hash = Database.buscarSenhaHash(id)
        assertNotNull(hash)
        assertTrue(Senhas.verificar("senha12345", hash))
    }

    @Test
    fun `usuario OAuth e criado uma vez e reutilizado`() {
        val email = emailUnico("oauth")
        val id1 = (Database.criarOuBuscarUsuarioOAuth("google", "sub-123", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val id2 = (Database.criarOuBuscarUsuarioOAuth("google", "sub-123", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        assertEquals(id1, id2)
        val usuario = Database.buscarUsuarioPorId(id1)!!
        assertEquals("google", usuario.provider)
        assertEquals("sub-123", usuario.providerId)
        assertTrue(usuario.emailVerificado)
        // Conta OAuth não tem senha.
        assertNull(Database.buscarSenhaHash(id1))
    }

    @Test
    fun `OAuth com e-mail de conta email nao vincula e sinaliza conflito`() {
        val email = emailUnico("oauth-conflito-email")
        val idEmail = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        Database.marcarEmailVerificado(idEmail)
        val resultado = Database.criarOuBuscarUsuarioOAuth("google", "sub-outro", email, true)
        assertTrue(resultado is Database.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("email", resultado.providerExistente)
        // Nada foi criado nem vinculado: a conta continua sendo a de e-mail.
        val usuario = Database.buscarUsuarioPorEmail(email)!!
        assertEquals(idEmail, usuario.id)
        assertEquals("email", usuario.provider)
        assertNull(usuario.providerId)
        assertNotNull(Database.buscarSenhaHash(idEmail))
    }

    @Test
    fun `OAuth com e-mail de conta google nao vincula via apple`() {
        val email = emailUnico("oauth-conflito-google")
        val idGoogle = (Database.criarOuBuscarUsuarioOAuth("google", "sub-g", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val resultado = Database.criarOuBuscarUsuarioOAuth("apple", "sub-a", email, true)
        assertTrue(resultado is Database.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("google", resultado.providerExistente)
        val usuario = Database.buscarUsuarioPorEmail(email)!!
        assertEquals(idGoogle, usuario.id)
        assertEquals("google", usuario.provider)
        assertEquals("sub-g", usuario.providerId)
    }

    @Test
    fun `OAuth com mesmo provedor e sub diferente nao vincula`() {
        val email = emailUnico("oauth-conflito-sub")
        val id1 = (Database.criarOuBuscarUsuarioOAuth("google", "sub-1", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val resultado = Database.criarOuBuscarUsuarioOAuth("google", "sub-2", email, true)
        assertTrue(resultado is Database.ResultadoOAuth.EmailDeOutroProvedor)
        assertEquals("google", resultado.providerExistente)
        assertEquals(id1, Database.buscarUsuarioPorEmail(email)!!.id)
    }

    @Test
    fun `login por senha de conta OAuth e 401 generico`() {
        val email = emailUnico("oauth-sem-senha")
        (Database.criarOuBuscarUsuarioOAuth("apple", "sub-a", email, true) as Database.ResultadoOAuth.Ok)
        val usuario = Database.buscarUsuarioPorEmail(email)!!
        // Conta OAuth não tem senha: o hash é null e o login por senha
        // deve cair no 401 genérico (mesma checagem do /login).
        assertNull(Database.buscarSenhaHash(usuario.id))
    }

    @Test
    fun `urlErroVinculacao inclui o provedor e descarta valor desconhecido`() {
        assertEquals("/#erro=conta-outro-login&provedor=google", urlErroVinculacao("google"))
        assertEquals("/#erro=conta-outro-login&provedor=apple", urlErroVinculacao("apple"))
        assertEquals("/#erro=conta-outro-login&provedor=email", urlErroVinculacao("email"))
        assertEquals("/#erro=conta-outro-login", urlErroVinculacao("outro"))
        assertEquals("/#erro=conta-outro-login", urlErroVinculacao(""))
    }

    @Test
    fun `urlErroAuth monta erro com provedor e descarta valor desconhecido`() {
        assertEquals("/#erro=email-nao-verificado&provedor=google", urlErroAuth("email-nao-verificado", "google"))
        assertEquals("/#erro=apple-sem-email", urlErroAuth("apple-sem-email", ""))
        assertEquals("/#erro=apple-sem-email", urlErroAuth("apple-sem-email", "outro"))
    }

    // ------------------------- Correções da auditoria -------------------------

    @Test
    fun `buscarPorProvider encontra por sub e nao confunde provedores`() {
        val email = emailUnico("apple-sub")
        val id = (Database.criarOuBuscarUsuarioOAuth("apple", "sub-apple-9", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val achado = Database.buscarPorProvider("apple", "sub-apple-9")
        assertNotNull(achado)
        assertEquals(id, achado.id)
        assertEquals(email, achado.email)
        assertNull(Database.buscarPorProvider("apple", "sub-que-nao-existe"))
        assertNull(Database.buscarPorProvider("google", "sub-apple-9"))
    }

    @Test
    fun `Apple - usuario existente por sub entra sem e-mail`() {
        // Simula o que o callback faz: a Apple só envia o e-mail no
        // primeiro login, então nos seguintes o usuário é reconhecido
        // só pelo `sub` — sem precisar do e-mail para emitir a sessão.
        val email = emailUnico("apple-sem-email")
        val id = (Database.criarOuBuscarUsuarioOAuth("apple", "sub-apple-1", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val existente = Database.buscarPorProvider("apple", "sub-apple-1")
        assertNotNull(existente)
        assertEquals(id, existente.id)
        val token = Database.criarSessao(existente.id)
        assertNotNull(Database.buscarSessao(token))
    }

    @Test
    fun `Google - criacao com e-mail nao verificado e recusada`() {
        val email = emailUnico("google-nao-verificado")
        val resultado = Database.criarOuBuscarUsuarioOAuth("google", "sub-nv-1", email, false)
        assertTrue(resultado is Database.ResultadoOAuth.EmailNaoVerificado)
        // Nada foi criado: nem usuário, nem sessão para emitir.
        assertNull(Database.buscarUsuarioPorEmail(email))
        assertNull(Database.buscarPorProvider("google", "sub-nv-1"))
    }

    @Test
    fun `Google - usuario existente entra mesmo com e-mail nao verificado`() {
        // A identidade já foi provada pelo `sub` quando a conta foi
        // criada (com e-mail verificado); uma mudança posterior no
        // provedor não pode trancar quem já usava o app.
        val email = emailUnico("google-existente-nv")
        val id = (Database.criarOuBuscarUsuarioOAuth("google", "sub-nv-2", email, true) as Database.ResultadoOAuth.Ok).usuarioId
        val resultado = Database.criarOuBuscarUsuarioOAuth("google", "sub-nv-2", email, false)
        assertTrue(resultado is Database.ResultadoOAuth.Ok)
        assertEquals(id, resultado.usuarioId)
    }

    @Test
    fun `ipClienteDoCabecalho prefere X-Real-IP e o primeiro do X-Forwarded-For`() {
        // Item 10 [C]: o Railway SOBRESCREVE os cabeçalhos no edge e
        // recomenda X-Real-IP; o X-Forwarded-For não tem número garantido
        // de saltos (num exemplo capturado, o primeiro era o cliente e o
        // segundo, um IP da infra do Railway). O código antigo pegava o
        // ÚLTIMO — um IP da infra, o mesmo para muitos usuários.
        assertEquals("1.2.3.4", ipClienteDoCabecalho("1.2.3.4", "5.6.7.8, 9.9.9.9", "8.8.8.8"))
        assertEquals("1.2.3.4", ipClienteDoCabecalho(null, "1.2.3.4, 5.6.7.8", "9.9.9.9"))
        assertEquals("1.1.1.1", ipClienteDoCabecalho(null, "  1.1.1.1 , 2.2.2.2  ", "9.9.9.9"))
        assertEquals("1.2.3.4", ipClienteDoCabecalho("  1.2.3.4  ", null, "9.9.9.9"))
        assertEquals("1.2.3.4", ipClienteDoCabecalho(null, "1.2.3.4", "9.9.9.9"))
        assertEquals("1.1.1.1", ipClienteDoCabecalho(null, "1.1.1.1,", "9.9.9.9"))
        assertEquals("9.9.9.9", ipClienteDoCabecalho(null, null, "9.9.9.9"))
        assertEquals("9.9.9.9", ipClienteDoCabecalho("", "", "9.9.9.9"))
        assertEquals("9.9.9.9", ipClienteDoCabecalho("   ", "   ", "9.9.9.9"))
    }

    @Test
    fun `state expirado nao usado e expurgado na proxima geracao`() {
        val antes = OAuthState.tamanho()
        val expirado = "state-expirado-${System.nanoTime()}"
        OAuthState.registrarComExpiracao(expirado, System.currentTimeMillis() - 1000)
        assertEquals(antes + 1, OAuthState.tamanho())
        assertTrue(OAuthState.contem(expirado))
        val novo = OAuthState.gerar()
        // O expirado foi expurgado e só o novo ficou no lugar dele.
        assertEquals(antes + 1, OAuthState.tamanho())
        assertFalse(OAuthState.contem(expirado))
        assertTrue(OAuthState.consumir(novo))
        assertFalse(OAuthState.consumir(expirado))
    }

    @Test
    fun `state valido continua funcionando apos o expurgo`() {
        val state = OAuthState.gerar()
        assertTrue(OAuthState.consumir(state))
        assertFalse(OAuthState.consumir(state))
        assertFalse(OAuthState.consumir(null))
        assertFalse(OAuthState.consumir(""))
    }

    // ------------------------- Códigos de verificação (banco) -------------------------

    @Test
    fun `salvar, buscar, tentativas e consumir codigo`() {
        val email = emailUnico("codigo")
        assertNull(Database.buscarCodigo(email))
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        val salvo = Database.buscarCodigo(email)
        assertNotNull(salvo)
        assertEquals(Codigos.hash("123456"), salvo.codigoHash)
        assertEquals(0, salvo.tentativas)
        Database.registrarTentativaCodigo(email)
        Database.registrarTentativaCodigo(email)
        assertEquals(2, Database.buscarCodigo(email)!!.tentativas)
        Database.consumirCodigo(email)
        assertNull(Database.buscarCodigo(email))
    }

    // ------------------------- Isolamento por usuário -------------------------

    @Test
    fun `usuario A nao ve registros de B`() {
        val emailA = emailUnico("alice")
        val emailB = emailUnico("bob")
        val idA = Database.criarUsuarioEmail(emailA, Senhas.hash("senha12345"))
        val idB = Database.criarUsuarioEmail(emailB, Senhas.hash("senha12345"))

        Database.inserir(RegistroInput("Cliente de A", "a@exemplo.com", "(11) 99999-0001", 10000L, "Concluída"), idA)
        Database.inserir(RegistroInput("Cliente de B", "b@exemplo.com", "(11) 99999-0002", 20000L, "Pendente"), idB)

        val listaA = Database.listar("", "Todos", "recentes", null, idA)
        assertEquals(1, listaA.size)
        assertEquals("Cliente de A", listaA[0].nome)

        val listaB = Database.listar("", "Todos", "recentes", null, idB)
        assertEquals(1, listaB.size)
        assertEquals("Cliente de B", listaB[0].nome)

        val resumoA = Database.obterResumo(idA)
        assertEquals(1, resumoA.totalRegistros)
        assertEquals(10000L, resumoA.somaGeral)
        val resumoB = Database.obterResumo(idB)
        assertEquals(1, resumoB.totalRegistros)
        assertEquals(20000L, resumoB.somaGeral)

        // A não consegue atualizar nem excluir o registro de B.
        val idRegistroB = listaB[0].id
        assertNull(Database.atualizar(idRegistroB, RegistroInput("Invadido", "x@exemplo.com", "(11) 99999-0003", 100L, "Pendente"), idA))
        assertFalse(Database.excluir(idRegistroB, idA))
        assertTrue(Database.excluir(idRegistroB, idB))
    }

    // ------------------------- Envio de e-mail (Resend) -------------------------

    @Test
    fun `sem RESEND_API_KEY o envio fica em modo dev`() {
        // Sem a chave no ambiente de teste, configurado() é falso e o
        // envio não tenta falar com o Resend.
        if (!EnvioEmail.configurado()) {
            assertEquals(
                EnvioEmail.Resultado.ModoDev,
                EnvioEmail.enviarCodigo(emailUnico("dev"), "123456")
            )
        }
    }

    @Test
    fun `aviso de modo dev nunca expoe codigo nem e-mail (item 36)`() {
        // Item 36: o código de verificação nunca aparece no log, e o
        // e-mail também não — a flag antiga DEV_MOSTRAR_CODIGO foi
        // removida, então o aviso nem recebe os dois valores.
        val aviso = EnvioEmail.avisoModoDev()
        assertFalse(aviso.contains("123456"))
        assertFalse(aviso.contains("alguem@exemplo.com"))
        assertFalse(aviso.contains("DEV_MOSTRAR_CODIGO"))
        assertTrue(aviso.contains("não registrado no log"))
    }

    // ------------------------- JWT / Apple -------------------------

    private fun jwtRs256(
        headerJson: String,
        payloadJson: String,
        chavePrivada: java.security.PrivateKey
    ): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val h = enc.encodeToString(headerJson.toByteArray(Charsets.UTF_8))
        val p = enc.encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(chavePrivada)
            update("$h.$p".toByteArray(Charsets.UTF_8))
        }
        return "$h.$p.${enc.encodeToString(sig.sign())}"
    }

    @Test
    fun `id_token da Apple valido, adulterado, com aud errado e expirado`() {
        val par = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val chaves = mapOf("kid-teste" to par.public)
        val agoraSeg = System.currentTimeMillis() / 1000
        val payloadBase = { exp: Long, aud: String ->
            """{"iss":"https://appleid.apple.com","aud":"$aud","exp":$exp,"sub":"apple-sub-1","email":"pessoa@privaterelay.appleid.com"}"""
        }
        val valido = jwtRs256(
            """{"alg":"RS256","kid":"kid-teste","typ":"JWT"}""",
            payloadBase(agoraSeg + 3600, "com.vendaflow.app"),
            par.private
        )
        val usuario = AppleOAuth.validarIdToken(valido, "com.vendaflow.app") { chaves }
        assertNotNull(usuario)
        assertEquals("apple-sub-1", usuario.sub)
        assertEquals("pessoa@privaterelay.appleid.com", usuario.email)

        // Adulterado: troca o PRIMEIRO caractere da assinatura. (Trocar o
        // último não serve: ele só carrega 2 bits significativos e os 4
        // bits de padding, que o decodificador ignora — a assinatura
        // continuaria válida quando o último char fosse 'A'.)
        val partes = valido.split(".")
        val primeiro = partes[2].first()
        val adulterado = "${partes[0]}.${partes[1]}.${if (primeiro == 'A') 'B' else 'A'}${partes[2].drop(1)}"
        assertNull(AppleOAuth.validarIdToken(adulterado, "com.vendaflow.app") { chaves })

        // Aud errado.
        val audErrado = jwtRs256(
            """{"alg":"RS256","kid":"kid-teste","typ":"JWT"}""",
            payloadBase(agoraSeg + 3600, "outro-app"),
            par.private
        )
        assertNull(AppleOAuth.validarIdToken(audErrado, "com.vendaflow.app") { chaves })

        // Expirado.
        val expirado = jwtRs256(
            """{"alg":"RS256","kid":"kid-teste","typ":"JWT"}""",
            payloadBase(agoraSeg - 10, "com.vendaflow.app"),
            par.private
        )
        assertNull(AppleOAuth.validarIdToken(expirado, "com.vendaflow.app") { chaves })

        // Kid desconhecido.
        val outroKid = jwtRs256(
            """{"alg":"RS256","kid":"kid-que-nao-existe","typ":"JWT"}""",
            payloadBase(agoraSeg + 3600, "com.vendaflow.app"),
            par.private
        )
        assertNull(AppleOAuth.validarIdToken(outroKid, "com.vendaflow.app") { chaves })
    }

    @Test
    fun `client_secret da Apple e um JWT ES256 assinado`() {
        val par = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(par.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"
        val secret = AppleOAuth.gerarClientSecret("TEAM123", "KEY123", "com.vendaflow.app", pem)
        val partes = secret.split(".")
        assertEquals(3, partes.size)
        val payload = JwtUtil.decodificarPayload(secret)
        assertNotNull(payload)
        assertEquals("TEAM123", payload["iss"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertEquals("com.vendaflow.app", payload["sub"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        val assinatura = Base64.getUrlDecoder().decode(partes[2])
        assertTrue(
            JwtUtil.verificarEs256(
                "${partes[0]}.${partes[1]}".toByteArray(Charsets.UTF_8),
                assinatura,
                par.public
            )
        )
    }

    @Test
    fun `conversao DER para cru e de volta (ES256)`() {
        val par = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val dados = "teste-es256".toByteArray(Charsets.UTF_8)
        val der = Signature.getInstance("SHA256withECDSA").apply {
            initSign(par.private)
            update(dados)
        }.sign()
        val cru = JwtUtil.derParaCru(der)
        assertEquals(64, cru.size)
        assertTrue(JwtUtil.verificarEs256(dados, cru, par.public))
        // DER -> cru -> DER assina o mesmo conteúdo.
        val derDeVolta = JwtUtil.cruParaDer(cru)
        val sig = Signature.getInstance("SHA256withECDSA").apply { initVerify(par.public); update(dados) }
        assertTrue(sig.verify(derDeVolta))
    }

    // ------------------------- Correção geral -------------------------

    // A1 — teto de senha (DoS de CPU no PBKDF2).
    @Test
    fun `senha de cadastro tem minimo 8 e maximo 128`() {
        assertEquals("A senha deve ter no mínimo 8 caracteres.", Senhas.erroTamanhoCadastro("curta"))
        assertNull(Senhas.erroTamanhoCadastro("oito-chars"))
        assertNull(Senhas.erroTamanhoCadastro("x".repeat(128)))
        assertEquals("A senha deve ter no máximo 128 caracteres.", Senhas.erroTamanhoCadastro("x".repeat(129)))
        assertEquals(128, Senhas.MAX_CADASTRO)
    }

    @Test
    fun `login aceita ate 1024 caracteres e recusa acima`() {
        assertTrue(Senhas.aceitaNoLogin("senha-normal"))
        assertTrue(Senhas.aceitaNoLogin("x".repeat(1024)))
        assertFalse(Senhas.aceitaNoLogin("x".repeat(1025)))
        assertEquals(1024, Senhas.MAX_LOGIN)
    }

    // A2 — teto agregado por IP (o bucket primitivo é o RateLimit; o
    // comportamento agregado por IP é verificado no e2e com e-mails
    // diferentes do mesmo IP).
    @Test
    fun `teto agregado por IP e 200 tentativas em 15 minutos`() {
        assertEquals(200, RATE_LIMIT_POR_IP)
        assertEquals(10, RATE_LIMIT_POR_IP_EMAIL)
        assertEquals(15L * 60 * 1000, RATE_LIMIT_JANELA_MS)
        RateLimit.limpar()
        val chave = "ip-teste-${System.nanoTime()}"
        repeat(200) { assertTrue(RateLimit.tentar(chave, 200, 15 * 60 * 1000)) }
        assertFalse(RateLimit.tentar(chave, 200, 15 * 60 * 1000))
    }

    // M1 — corrida no cadastro: o segundo INSERT falha e o usuário já existe.
    @Test
    fun `corrida no cadastro - segundo INSERT falha e o usuario ja existe`() {
        val email = emailUnico("corrida")
        Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        assertFailsWith<SQLException> {
            Database.criarUsuarioEmail(email, Senhas.hash("outra-senha"))
        }
        // É isso que o catch do registrar re-busca: o usuário existe, então
        // a resposta é a genérica de 201 (verificado ou pendente — item 7),
        // nunca 500.
        val aposCorrida = Database.buscarUsuarioPorEmail(email)
        assertNotNull(aposCorrida)
        assertFalse(aposCorrida.emailVerificado)
    }

    // M4 — expirados são apagados na consulta.
    @Test
    fun `sessao expirada some do banco apos a consulta`() {
        val email = emailUnico("sessao-expirada")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        val token = Database.criarSessaoComExpiracao(id, System.currentTimeMillis() - 1000)
        assertTrue(Database.existeSessao(token))
        assertNull(Database.buscarSessao(token))
        assertFalse(Database.existeSessao(token))
    }

    @Test
    fun `codigo expirado some do banco apos a consulta`() {
        val email = emailUnico("codigo-expirado")
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() - 1000)
        assertTrue(Database.existeCodigo(email))
        assertNull(Database.buscarCodigo(email))
        assertFalse(Database.existeCodigo(email))
    }

    @Test
    fun `mapa do rate limit nao cresce com janelas velhas`() {
        RateLimit.limpar()
        repeat(1005) { i ->
            RateLimit.tentar("velha-$i-${System.nanoTime()}", 1, 50)
        }
        assertTrue(RateLimit.tamanho() > 1000)
        Thread.sleep(80)
        // A varredura é amortizada (no máximo 1/min, item 10): a próxima
        // tentativa NÃO varre de novo tão cedo — o expurgo roda pelo
        // expurgarExpirados (chamado pela varredura quando vence o minuto).
        RateLimit.expurgarExpirados()
        assertTrue(RateLimit.tamanho() < 100, "mapa deveria ter expurgado as velhas, tem ${RateLimit.tamanho()}")
    }

    @Test
    fun `tentar nao varre o mapa a cada chamada (limpeza amortizada)`() {
        RateLimit.limpar()
        repeat(100) { i ->
            assertTrue(RateLimit.tentar("amortizada-$i-${System.nanoTime()}", 10, 60_000))
        }
        // A primeira chamada varre (o contador começa zerado); as outras
        // 99 não — a varredura é no máximo 1/min (item 10).
        assertEquals(1, RateLimit.totalVarreduras)
    }

    // M5 — intervalo de 60 s entre reenvios.
    @Test
    fun `podeReenviarCodigo respeita 60 segundos`() {
        val email = emailUnico("reenvio")
        assertTrue(podeReenviarCodigo(null))
        Database.salvarCodigo(email, Codigos.hash("123456"), System.currentTimeMillis() + 600_000)
        val recente = Database.buscarCodigo(email)!!
        assertFalse(podeReenviarCodigo(recente))
        // Código salvo há 61 s: pode reenviar.
        val antigo = recente.copy(createdAt = System.currentTimeMillis() - 61_000)
        assertTrue(podeReenviarCodigo(antigo))
    }

    // B1 — curingas do LIKE são literais na busca.
    @Test
    fun `buscar 100 porcento so casa com nomes contendo 100 porcento literal`() {
        val email = emailUnico("like")
        val id = Database.criarUsuarioEmail(email, Senhas.hash("senha12345"))
        Database.inserir(RegistroInput("Loja 100% certo", "a@exemplo.com", "(11) 99999-0001", 10000L, "Concluída"), id)
        Database.inserir(RegistroInput("Loja 100x errado", "b@exemplo.com", "(11) 99999-0002", 20000L, "Pendente"), id)
        Database.inserir(RegistroInput("Loja 100_ sublinhado", "c@exemplo.com", "(11) 99999-0003", 30000L, "Pendente"), id)
        val achados = Database.listar("100%", "Todos", "recentes", null, id)
        assertEquals(1, achados.size)
        assertEquals("Loja 100% certo", achados[0].nome)
        val achadosUnderscore = Database.listar("100_", "Todos", "recentes", null, id)
        assertEquals(1, achadosUnderscore.size)
        assertEquals("Loja 100_ sublinhado", achadosUnderscore[0].nome)
    }

    // B2 — Authorization: "bearer" minúsculo e espaços extras.
    @Test
    fun `tokenDeAuthorization aceita bearer minusculo e espacos extras`() {
        assertEquals("abc123", tokenDeAuthorization("Bearer abc123"))
        assertEquals("abc123", tokenDeAuthorization("bearer abc123"))
        assertEquals("abc123", tokenDeAuthorization("BEARER abc123"))
        assertEquals("abc123", tokenDeAuthorization("Bearer  abc123"))
        assertEquals("abc123", tokenDeAuthorization("Bearer abc123  "))
        assertNull(tokenDeAuthorization(null))
        assertNull(tokenDeAuthorization(""))
        assertNull(tokenDeAuthorization("Bearer"))
        assertNull(tokenDeAuthorization("Bearer "))
        assertNull(tokenDeAuthorization("Basic abc123"))
        assertNull(tokenDeAuthorization("BearerX abc123"))
    }
}
