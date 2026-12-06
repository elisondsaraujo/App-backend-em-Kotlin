package com.vendaflow

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/**
 * Rotas de autenticacao por e-mail (extraido de Application.kt,
 * item 39 da auditoria): /api/auth/config, registrar, verificar,
 * login, reenviar-codigo, esqueci-senha, redefinir-senha,
 * trocar-senha, logout, logout-todos, conta e eu. Os helpers de
 * codigo de verificacao moram aqui porque so estas rotas os usam.
 */

private fun Database.Usuario.publico() =
    UsuarioPublico(id, email, provider, emailVerificado)

private const val CODIGO_VALIDADE_MS = 10L * 60 * 1000
private const val REENVIO_INTERVALO_MS = 60L * 1000
private const val CODIGO_MAX_TENTATIVAS = 5

/**
 * Mensagem genérica do /registrar (item 7): a resposta do cadastro NÃO
 * pode depender de o e-mail já ter conta — nem o status, nem a mensagem,
 * nem o campo `emailEnviado`. Por isso o registrar responde sempre 201
 * com esta mensagem, exista a conta ou não, tenha o código sido enviado
 * ou não. É o mesmo padrão do /esqueci-senha ("Se a conta existir,
 * enviamos..."): o preço é o usuário que tenta cadastrar um e-mail que
 * já tem conta ver a tela de verificação sem receber código — ele volta
 * e entra com o login, como no fluxo de redefinição de senha.
 */
private const val REGISTRAR_GENERICO_MSG =
    "Se este e-mail ainda não tem uma conta, enviamos um código de verificação para ele."

/** Gera um código novo, salva o hash e envia por e-mail (ou modo dev). */
private suspend fun gerarEEnviarCodigo(email: String): EnvioEmail.Resultado {
    val codigo = Codigos.gerar()
    Database.salvarCodigo(email, Codigos.hash(codigo), System.currentTimeMillis() + CODIGO_VALIDADE_MS)
    // Item 24: o envio (HTTPS ao Resend) é bloqueante e roda no IO.
    return emIO { EnvioEmail.enviarCodigo(email, codigo) }
}

/**
 * Como [gerarEEnviarCodigo], mas com o texto de redefinição de senha
 * (POST /api/auth/esqueci-senha). O código é o mesmo de 6 dígitos, na
 * mesma tabela `codigos_verificacao` — ver a decisão no comentário de
 * POST /api/auth/esqueci-senha.
 */
private suspend fun gerarEEnviarCodigoRedefinicao(email: String): EnvioEmail.Resultado {
    val codigo = Codigos.gerar()
    Database.salvarCodigo(email, Codigos.hash(codigo), System.currentTimeMillis() + CODIGO_VALIDADE_MS)
    // Item 24: o envio (HTTPS ao Resend) é bloqueante e roda no IO.
    return emIO { EnvioEmail.enviarCodigoRedefinicao(email, codigo) }
}

/**
 * Valida um código de verificação de 6 dígitos com as mesmas regras do
 * cadastro (usado por POST /api/auth/verificar e por
 * POST /api/auth/redefinir-senha, para a regra não existir duplicada):
 *
 * - sem código salvo → inválido (sem tocar em tentativas);
 * - 5 tentativas erradas ou código expirado → consome o código e é
 *   inválido (o [Database.buscarCodigo] já apaga expirados na consulta,
 *   então o ramo de expiração aqui é só uma segunda defesa);
 * - código errado → registra a tentativa e é inválido;
 * - código certo → válido. Quem chama consome o código no sucesso (uso
 *   único): sem o consumo, o mesmo código serviria duas vezes.
 *
 * A mensagem de erro é genérica de propósito (quem chama responde
 * "Código inválido ou expirado."): não revela se o e-mail existe, se o
 * código expirou ou se acabaram as tentativas.
 */
fun validarCodigoVerificacao(email: String, codigo: String): Boolean {
    val codigoSalvo = Database.buscarCodigo(email) ?: return false
    if (codigoSalvo.tentativas >= CODIGO_MAX_TENTATIVAS ||
        codigoSalvo.expiraEm <= System.currentTimeMillis()
    ) {
        Database.consumirCodigo(email)
        return false
    }
    if (Codigos.hash(codigo.trim()) != codigoSalvo.codigoHash) {
        // Tentativa além do teto (corrida): o UPDATE condicional não
        // incrementou e o código morre aqui (item 9).
        if (!Database.registrarTentativaCodigo(email)) Database.consumirCodigo(email)
        return false
    }
    return true
}

/** Mensagem devolvida ao cliente quando o envio do código falha. O
 *  detalhe do Resend vai só para o log do servidor (sem o código e sem a
 *  chave); o cliente recebe só esta mensagem genérica. */
private const val FALHA_ENVIO_CODIGO_MSG =
    "Não foi possível enviar o código de verificação. Tente novamente em alguns minutos."

/**
 * Pode pedir outro código? Sem código salvo, sim; com código recente
 * (menos de 60 s), não. Mesma regra no registrar (cadastro pendente),
 * no login (e-mail não confirmado) e no reenviar-codigo.
 */
fun podeReenviarCodigo(
    codigoSalvo: Database.CodigoVerificacao?,
    agoraMs: Long = System.currentTimeMillis()
): Boolean = codigoSalvo == null || agoraMs - codigoSalvo.createdAt >= REENVIO_INTERVALO_MS

/**
 * Registra no log do servidor a falha no envio do código (só o motivo do
 * Resend — sem o código, sem a chave e sem o e-mail do usuário, item
 * 36) e devolve a falha, ou null quando o envio não falhou. Quem chama
 * decide o status HTTP da resposta.
 */
private fun ApplicationCall.falhaEnvioCodigo(
    resultado: EnvioEmail.Resultado
): EnvioEmail.Resultado.Falha? {
    val falha = resultado as? EnvioEmail.Resultado.Falha ?: return null
    application.environment.log.warn(
        "Falha ao enviar código de verificação: ${falha.motivo}"
    )
    return falha
}

/**
 * O que o /registrar faz por dentro quando o e-mail já tem conta (item 7
 * — a resposta é sempre a genérica de 201, sem revelar existência,
 * pendência ou método de login):
 *
 * - conta verificada (ou OAuth, que nunca fica pendente): nada é criado
 *   nem enviado;
 * - cadastro pendente por e-mail: a senha nova passa a valer e as
 *   sessões da conta são revogadas (anti-sequestro, item 1 da auditoria:
 *   o ramo antigo só reenviava o código e mantinha o hash da primeira
 *   senha — quem conhecesse o e-mail de uma conta pendente registrava
 *   com outra senha e tomava a conta ao verificar, e a senha original do
 *   dono continuava valendo; o código novo vai para o e-mail do dono,
 *   então só ele consegue concluir a verificação com a senha nova) e o
 *   código é reenviado só se passaram 60 s — o código antigo continua
 *   válido dentro do intervalo, e a resposta genérica não diz qual dos
 *   dois aconteceu.
 *
 * A falha no envio vai só para o log: o 502 revelaria que a conta não
 * existe (conta existente nunca tenta enviar).
 */
private suspend fun ApplicationCall.registrarContaExistente(
    email: String,
    senha: String,
    usuario: Database.Usuario
) {
    if (!usuario.emailVerificado && usuario.provider == "email") {
        Database.atualizarSenhaERevogarSessoes(usuario.id, hashSenhaEmIO(senha))
        if (podeReenviarCodigo(Database.buscarCodigo(email))) {
            falhaEnvioCodigo(gerarEEnviarCodigo(email))
        }
    }
}

fun Route.rotasAuthEmail() {
    route("/auth") {
        get("/config") {
            call.respond(
                AuthConfig(
                    google = env("GOOGLE_CLIENT_ID") != null && env("GOOGLE_CLIENT_SECRET") != null,
                    apple = env("APPLE_CLIENT_ID") != null && env("APPLE_TEAM_ID") != null &&
                        env("APPLE_KEY_ID") != null && env("APPLE_PRIVATE_KEY") != null,
                    email = EnvioEmail.configurado(),
                    microsoft = microsoftConfigurado()
                )
            )
        }

        post("/registrar") {
            val req = call.receive<RegistrarRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            if (!EmailUtil.sintaxeValida(email)) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta("Informe um e-mail válido."))
                return@post
            }
            // Tamanho da senha ANTES da consulta MX (que é lenta):
            // sem teto, o PBKDF2 vira DoS de CPU (ver Senhas).
            val erroSenha = Senhas.erroTamanhoCadastro(req.senha)
            if (erroSenha != null) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                return@post
            }
            when (verificarDominioEmIO(email)) {
                EmailUtil.DominioStatus.SEM_MX -> {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErroResposta("O domínio deste e-mail não recebe mensagens. Confira o endereço digitado.")
                    )
                    return@post
                }
                EmailUtil.DominioStatus.ERRO_DNS -> {
                    // DNS indisponível não é prova de que o domínio
                    // não existe: permite prosseguir (ver README).
                    call.application.environment.log.warn(
                        "Não foi possível verificar o MX do e-mail (DNS indisponível); cadastro permitido."
                    )
                }
                EmailUtil.DominioStatus.OK -> Unit
            }
            val existente = Database.buscarUsuarioPorEmail(email)
            if (existente != null) {
                // A resposta é a genérica de 201 (item 7): nada
                // aqui revela se a conta existe, se está pendente
                // ou qual o método de login — ver
                // registrarContaExistente.
                call.registrarContaExistente(email, req.senha, existente)
                call.respond(
                    HttpStatusCode.Created,
                    MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                )
                return@post
            }
            try {
                Database.criarUsuarioEmail(email, hashSenhaEmIO(req.senha))
            } catch (e: java.sql.SQLException) {
                // Corrida: outro cadastro com o mesmo e-mail passou
                // na checagem acima e o INSERT bateu no UNIQUE. Sem
                // o catch, virava 500. Re-busca e responde como no
                // ramo de existente; se não há usuário, o erro não
                // era de duplicata e volta a subir (500).
                val aposCorrida = Database.buscarUsuarioPorEmail(email)
                if (aposCorrida == null) throw e
                call.registrarContaExistente(email, req.senha, aposCorrida)
                call.respond(
                    HttpStatusCode.Created,
                    MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
                )
                return@post
            }
            // Falha no envio NÃO vira 502 aqui (item 7): o 502 só
            // acontece quando o envio foi tentado, ou seja, quando
            // a conta não existe — revelaria a existência (o mesmo
            // motivo do /esqueci-senha não ter 502). A conta e o
            // código já salvos continuam válidos e uma nova
            // tentativa de cadastro reenvia o código.
            val resultado = gerarEEnviarCodigo(email)
            call.falhaEnvioCodigo(resultado)
            call.respond(
                HttpStatusCode.Created,
                MensagemResposta(ok = true, mensagem = REGISTRAR_GENERICO_MSG)
            )
        }

        post("/verificar") {
            val req = call.receive<VerificarRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            // Mensagem genérica de propósito: não revelar se o e-mail
            // existe, se o código expirou ou se acabou as tentativas.
            val generico = "Código inválido ou expirado."
            val usuario = Database.buscarUsuarioPorEmail(email)
            if (usuario == null || !validarCodigoVerificacao(email, req.codigo)) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                return@post
            }
            Database.marcarEmailVerificado(usuario.id)
            Database.consumirCodigo(email)
            val token = Database.criarSessao(usuario.id)
            val atualizado = Database.buscarUsuarioPorId(usuario.id)!!
            call.respond(HttpStatusCode.OK, SessaoResposta(token, atualizado.publico()))
        }

        post("/login") {
            val req = call.receive<LoginRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            val generico = "E-mail ou senha inválidos."
            // Teto de 1024 antes do PBKDF2: senhas gigantes não
            // chegam a custar CPU, e a resposta é o 401 genérico.
            if (!Senhas.aceitaNoLogin(req.senha)) {
                call.respond(HttpStatusCode.Unauthorized, ErroResposta(generico))
                return@post
            }
            val usuario = Database.buscarUsuarioPorEmail(email)
            val senhaHash = usuario?.let { Database.buscarSenhaHash(it.id) }
            if (usuario == null || senhaHash == null || !verificarSenhaEmIO(req.senha, senhaHash)) {
                // Conta inexistente ou só-OAuth (sem senha): roda
                // um hash falso com o mesmo custo do PBKDF2 real
                // antes do 401 genérico (item 7) — sem ele, o
                // login de e-mail inexistente respondia sem gastar
                // CPU e a diferença de tempo revelava quais
                // e-mails têm conta. Conta existente com senha
                // errada já gastou o custo real no `verificar`
                // acima, então o falso só roda nos dois primeiros
                // casos.
                if (usuario == null || senhaHash == null) hashFalsoEmIO(req.senha)
                call.respond(HttpStatusCode.Unauthorized, ErroResposta(generico))
                return@post
            }
            if (!usuario.emailVerificado) {
                // NÃO reenvia o código automaticamente (item 8):
                // cada login com a senha certa gerava um código
                // novo (no máximo 1x/60s) e enchia a caixa de
                // entrada da vítima. Quem precisa de outro código
                // usa o botão "Reenviar código" da tela de
                // verificação (POST /api/auth/reenviar-codigo,
                // com o intervalo de 60 s) — a ação passa a ser do
                // usuário, não automática a cada tentativa.
                call.respond(
                    HttpStatusCode.Forbidden,
                    ErroResposta(
                        "Confirme seu e-mail com o código enviado. " +
                            "Se não recebeu, use o botão \"Reenviar código\" na tela de verificação."
                    )
                )
                return@post
            }
            // Re-hash no login quando o hash guardado usa iterações
            // antigas (item 11): a senha confere, então dá para
            // derivar o hash novo sem pedir nada ao usuário — o
            // próximo login já usa 600.000 iterações.
            if ((Senhas.iteracoesDe(senhaHash) ?: 0) < Senhas.ITERACOES) {
                Database.atualizarSenhaHash(usuario.id, hashSenhaEmIO(req.senha))
            }
            val token = Database.criarSessao(usuario.id)
            call.respond(HttpStatusCode.OK, SessaoResposta(token, usuario.publico()))
        }

        post("/reenviar-codigo") {
            val req = call.receive<ReenviarRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            // Resposta genérica de propósito: não revelar se o e-mail existe.
            val generico = "Se houver um cadastro pendente para este e-mail, um novo código foi enviado."
            val usuario = Database.buscarUsuarioPorEmail(email)
            if (usuario == null || usuario.emailVerificado) {
                call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico))
                return@post
            }
            // Dilema resolvido a favor de avisar a falha: a resposta
            // genérica existe para não revelar se o e-mail tem
            // cadastro pendente, mas quem chama esta rota já está na
            // tela de verificação — que só é alcançada após um
            // cadastro/login com conta pendente — e o próprio
            // registrar já revela a pendência ("Você já tinha um
            // cadastro pendente."). Avisar a falha, portanto, não
            // revela nada novo; não avisar deixaria o usuário
            // esperando um código que nunca chega.
            //
            // A mensagem de sucesso continua genérica de propósito:
            // o 429 de intervalo e o 502 de falha só aparecem para
            // quem já provou (via registrar/login) que o cadastro
            // pendente existe.
            val codigoSalvo = Database.buscarCodigo(email)
            if (!podeReenviarCodigo(codigoSalvo)) {
                call.respond(
                    HttpStatusCode.TooManyRequests,
                    ErroResposta("Aguarde 60 segundos antes de pedir outro código.")
                )
                return@post
            }
            if (call.falhaEnvioCodigo(gerarEEnviarCodigo(email)) != null) {
                call.respond(HttpStatusCode.BadGateway, ErroResposta(FALHA_ENVIO_CODIGO_MSG))
                return@post
            }
            call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = generico))
        }

        /**
         * Esqueci a senha (item 2 da auditoria): gera um código de
         * 6 dígitos e envia por e-mail. A resposta é SEMPRE 200
         * genérica — e-mail inexistente, conta OAuth (sem senha)
         * ou e-mail inválido respondem igual, sem enviar nada:
         * responder diferente revelaria quais e-mails têm conta.
         *
         * Decisão — tabela reutilizada: o código vai para a mesma
         * `codigos_verificacao` do cadastro, sem tabela nova e sem
         * migração. O ciclo de vida é o mesmo (6 dígitos, 10 min,
         * máx. 5 tentativas, consumo único) e as duas rotas usam
         * o mesmo [validarCodigoVerificacao]. Efeito colateral
         * aceito: só há um código por e-mail — pedir a redefinição
         * invalida um código de cadastro pendente e vice-versa
         * (o que, na prática, é o mesmo que pedir outro código:
         * o mais recente vale e o anterior morre). O código de
         * redefinição prova a posse do mesmo e-mail, então usá-lo
         * em /verificar não cria acesso novo — só confirma o
         * e-mail que o dono já provou ter.
         *
         * O intervalo de 60 s entre códigos vale aqui também
         * (silencioso: sem ele, POSTs repetidos bombardeariam a
         * caixa de entrada). E a falha no envio NÃO vira 502
         * aqui: o 502 só acontece quando o envio foi tentado, ou
         * seja, quando a conta existe — revelaria a existência.
         * A falha vai só para o log do servidor.
         */
        post("/esqueci-senha") {
            val req = call.receive<EsqueciSenhaRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            val generico = MensagemResposta(
                ok = true,
                mensagem = "Se a conta existir, enviamos um código de redefinição de senha para este e-mail."
            )
            if (!EmailUtil.sintaxeValida(email)) {
                call.respond(HttpStatusCode.OK, generico)
                return@post
            }
            val usuario = Database.buscarUsuarioPorEmail(email)
            // Conta inexistente ou OAuth (sem senha para redefinir):
            // responde o genérico sem enviar nada.
            if (usuario == null || usuario.provider != "email") {
                call.respond(HttpStatusCode.OK, generico)
                return@post
            }
            val codigoSalvo = Database.buscarCodigo(email)
            if (!podeReenviarCodigo(codigoSalvo)) {
                call.respond(HttpStatusCode.OK, generico)
                return@post
            }
            val resultado = gerarEEnviarCodigoRedefinicao(email)
            // Só loga a falha (ver o comentário acima): sem 502.
            call.falhaEnvioCodigo(resultado)
            call.respond(HttpStatusCode.OK, generico)
        }

        /**
         * Redefine a senha com o código de POST /api/auth/esqueci-senha.
         * Mesmas regras do /verificar: expiração de 10 min, máx. 5
         * tentativas, consumo único, mensagem genérica. No sucesso,
         * grava o hash novo e revoga TODAS as sessões da conta (um
         * token roubado morre junto com a senha antiga). Não cria
         * sessão: o usuário entra com a senha nova no /login.
         * O teto da senha nova é o do cadastro (mín. 8, máx. 128).
         */
        post("/redefinir-senha") {
            val req = call.receive<RedefinirSenhaRequest>()
            val email = req.email.trim().lowercase()
            if (!call.limitarAuth(email)) return@post
            val generico = "Código inválido ou expirado."
            // Tamanho da senha antes de qualquer consulta: mesma
            // ordem do registrar (o erro é sobre a senha, não
            // revela nada sobre a conta).
            val erroSenha = Senhas.erroTamanhoCadastro(req.novaSenha)
            if (erroSenha != null) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(erroSenha))
                return@post
            }
            val usuario = Database.buscarUsuarioPorEmail(email)
            if (usuario == null || usuario.provider != "email" ||
                !validarCodigoVerificacao(email, req.codigo)
            ) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                return@post
            }
            Database.consumirCodigo(email)
            Database.atualizarSenhaERevogarSessoes(usuario.id, hashSenhaEmIO(req.novaSenha))
            call.respond(
                HttpStatusCode.OK,
                MensagemResposta(ok = true, mensagem = "Senha redefinida. Entre com a senha nova.")
            )
        }

        /**
         * Troca a senha logado (item 2 da auditoria): confere a
         * senha atual, grava o hash novo e revoga as OUTRAS
         * sessões — a atual é mantida (decisão: a troca não
         * desloga o aparelho em que ela foi feita, mas derruba
         * sessões em outros aparelhos; um token roubado morre).
         * Contas OAuth não têm senha: a senha atual nunca confere
         * e a resposta é o mesmo erro genérico (sem revelar que
         * a conta não tem senha). O teto da senha nova é o do
         * cadastro (mín. 8, máx. 128); o da atual é o do login
         * (1024). Rate limit igual ao do login.
         */
        post("/trocar-senha") {
            val usuarioId = call.exigirAuth() ?: return@post
            val req = call.receive<TrocarSenhaRequest>()
            val usuario = Database.buscarUsuarioPorId(usuarioId)
            if (usuario == null) {
                call.respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
                return@post
            }
            if (!call.limitarAuth(usuario.email)) return@post
            val generico = "Senha atual incorreta."
            if (!Senhas.aceitaNoLogin(req.senhaAtual)) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                return@post
            }
            val erroNova = Senhas.erroTamanhoCadastro(req.novaSenha)
            if (erroNova != null) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(erroNova))
                return@post
            }
            val hashAtual = Database.buscarSenhaHash(usuarioId)
            if (hashAtual == null || !verificarSenhaEmIO(req.senhaAtual, hashAtual)) {
                call.respond(HttpStatusCode.BadRequest, ErroResposta(generico))
                return@post
            }
            Database.atualizarSenhaHash(usuarioId, hashSenhaEmIO(req.novaSenha))
            call.tokenBearer()?.let { Database.revogarSessoesDoUsuarioExceto(usuarioId, it) }
            call.respond(
                HttpStatusCode.OK,
                MensagemResposta(ok = true, mensagem = "Senha alterada. As outras sessões foram encerradas.")
            )
        }

        post("/logout") {
            call.exigirAuth() ?: return@post
            call.tokenBearer()?.let { Database.revogarSessao(it) }
            call.respond(HttpStatusCode.OK, MensagemResposta(ok = true, mensagem = "Sessão encerrada."))
        }

        /**
         * Encerra TODAS as sessões do usuário EXCETO a atual
         * (item 13): a sessão de onde veio o clique continua
         * válida — a ação não desloga o aparelho em que ela foi
         * feita, mas derruba as sessões em outros aparelhos (um
         * token roubado morre). Decisão: manter a atual, igual à
         * troca de senha logada. Expiração deslizante: NÃO — o
         * prazo continua fixo em 30 dias (a renovação a cada uso
         * deixaria uma sessão ativa para sempre enquanto usada;
         * por simplicidade, só o logout-todos e o expurgo de
         * expirados foram adicionados).
         */
        post("/logout-todos") {
            val usuarioId = call.exigirAuth() ?: return@post
            call.tokenBearer()?.let { Database.revogarSessoesDoUsuarioExceto(usuarioId, it) }
            call.respond(
                HttpStatusCode.OK,
                MensagemResposta(ok = true, mensagem = "Sessões encerradas em todos os outros aparelhos.")
            )
        }

        /**
         * Exclui a conta e TODOS os dados do usuário (item 36,
         * LGPD): registros, órfãos vinculados, sessões (o token
         * atual morre junto), códigos de verificação, conexão
         * com o OneDrive e a conta — numa transação só (ver
         * [Database.excluirConta]). É irreversível.
         *
         * Confirmação explícita por tipo de conta:
         * - e-mail+senha: a senha atual no corpo (`senha`) — a
         *   mesma prova de posse do /trocar-senha. Senha errada
         *   ou ausente → 401 e NADA é apagado. O rate limit é o
         *   do login (10/IP+e-mail/15 min), para a senha não
         *   poder ser testada em rajada por aqui.
         * - OAuth (Google/Apple, sem senha): não há senha para
         *   conferir — exige `confirmacao` com a palavra exata
         *   `EXCLUIR` (o mesmo padrão do GitHub ao excluir um
         *   repositório). Ausente ou diferente → 400 e nada é
         *   apagado. A conta OAuth só existe depois de um login
         *   pelo provedor, então o Bearer já é a prova de posse.
         *
         * A resposta é 200 genérica: o cliente limpa o token
         * local e volta para o login.
         */
        delete("/conta") {
            val usuarioId = call.exigirAuth() ?: return@delete
            val req = call.receive<ExcluirContaRequest>()
            val usuario = Database.buscarUsuarioPorId(usuarioId)
            if (usuario == null) {
                call.respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
                return@delete
            }
            if (!call.limitarAuth(usuario.email)) return@delete
            if (usuario.provider == "email") {
                val hashAtual = Database.buscarSenhaHash(usuarioId)
                if (req.senha.isNullOrBlank() || hashAtual == null ||
                    !verificarSenhaEmIO(req.senha, hashAtual)
                ) {
                    call.respond(HttpStatusCode.Unauthorized, ErroResposta("Senha incorreta."))
                    return@delete
                }
            } else {
                if (req.confirmacao != "EXCLUIR") {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErroResposta("Para excluir a conta, digite EXCLUIR para confirmar.")
                    )
                    return@delete
                }
            }
            Database.excluirConta(usuarioId)
            call.respond(
                HttpStatusCode.OK,
                MensagemResposta(ok = true, mensagem = "Conta excluída. Todos os seus dados foram apagados.")
            )
        }

        get("/eu") {
            val usuarioId = call.exigirAuth() ?: return@get
            val usuario = Database.buscarUsuarioPorId(usuarioId)
            if (usuario == null) {
                call.respond(HttpStatusCode.Unauthorized, ErroResposta("Faça login para continuar."))
            } else {
                call.respond(usuario.publico())
            }
        }
    }
}
