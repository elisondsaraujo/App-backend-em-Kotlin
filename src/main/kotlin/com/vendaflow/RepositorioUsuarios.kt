package com.vendaflow

import java.sql.ResultSet

/**
 * Repositorio de autenticacao: usuarios, sessoes e codigos de
 * verificacao (extraido de Database.kt, item 39 da auditoria).
 *
 * As funcoes sao extensoes de [Database] no mesmo pacote, entao os
 * call sites (`Database.criarUsuarioEmail`, ..., inclusive os testes)
 * nao mudam. A senha nunca e guardada em texto claro (so o hash
 * PBKDF2) e o token de sessao nunca e guardado em texto claro (so o
 * hash SHA-256).
 */

// ------------------------------------------------------------------
// Autenticação: usuários, sessões e códigos de verificação.
//
// A senha NUNCA é guardada em texto claro (só o hash PBKDF2) e o token
// de sessão NUNCA é guardado em texto claro (só o hash SHA-256).
// ------------------------------------------------------------------

private fun ResultSet.toUsuario() = Database.Usuario(
    id = getLong("id"),
    email = getString("email"),
    provider = getString("provider"),
    providerId = getString("provider_id"),
    emailVerificado = getInt("email_verificado") == 1,
    createdAt = getLong("created_at")
)

/** Cria um usuário de e-mail + senha. O e-mail já vem normalizado (minúsculas). */
fun Database.criarUsuarioEmail(email: String, senhaHash: String): Long = withConnection { conn ->
    val sql = "INSERT INTO usuarios (email, senha_hash, provider, provider_id, email_verificado, created_at) " +
        "VALUES (?, ?, 'email', NULL, 0, ?)"
    conn.prepareStatement(sql).use { ps ->
        ps.setString(1, email)
        ps.setString(2, senhaHash)
        ps.setLong(3, System.currentTimeMillis())
        ps.executeUpdate()
    }
    conn.createStatement().use { st ->
        st.executeQuery("SELECT last_insert_rowid()").use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }
}

/**
 * Localiza ou cria um usuário de OAuth (Google/Apple).
 *
 * Regra estrita de vinculação: uma conta OAuth NUNCA é vinculada
 * automaticamente a uma conta existente só porque o e-mail é o
 * mesmo — nem mesmo quando o e-mail vem verificado do provedor.
 * Vincular sem confirmação permitiria que um login social tomasse
 * conta de uma conta criada por outro método.
 *
 * - (provider, provider_id) já existe → devolve o id (login normal
 *   de quem já usou aquele provedor). A identidade já foi provada
 *   pelo `sub`, então a flag de e-mail verificado não é reavaliada
 *   aqui — quem já usava o app não é trancado para fora por uma
 *   mudança posterior no provedor.
 * - E-mail existe com outro provider (ou com o mesmo provider mas
 *   outro provider_id, isto é, outra identidade do provedor) →
 *   [Database.ResultadoOAuth.EmailDeOutroProvedor]; nada é criado nem
 *   vinculado, e nenhuma sessão deve ser emitida.
 * - E-mail não existe e o provedor não o confirmou como verificado
 *   → [Database.ResultadoOAuth.EmailNaoVerificado]; nada é criado.
 * - E-mail não existe e está verificado → cria o usuário OAuth.
 */
fun Database.criarOuBuscarUsuarioOAuth(
    provider: String,
    providerId: String,
    email: String,
    emailVerificado: Boolean
): Database.ResultadoOAuth = withConnection { conn ->
    val porProvider = conn.prepareStatement(
        "SELECT id FROM usuarios WHERE provider = ? AND provider_id = ?"
    ).use { ps ->
        ps.setString(1, provider)
        ps.setString(2, providerId)
        ps.executeQuery().use { rs -> if (rs.next()) rs.getLong("id") else null }
    }
    if (porProvider != null) return@withConnection Database.ResultadoOAuth.Ok(porProvider)
    val porEmail = buscarUsuarioPorEmail(email)
    if (porEmail != null) {
        return@withConnection Database.ResultadoOAuth.EmailDeOutroProvedor(porEmail.provider)
    }
    if (!emailVerificado) return@withConnection Database.ResultadoOAuth.EmailNaoVerificado
    val sql = "INSERT INTO usuarios (email, senha_hash, provider, provider_id, email_verificado, created_at) " +
        "VALUES (?, NULL, ?, ?, ?, ?)"
    conn.prepareStatement(sql).use { ps ->
        ps.setString(1, email)
        ps.setString(2, provider)
        ps.setString(3, providerId)
        ps.setInt(4, if (emailVerificado) 1 else 0)
        ps.setLong(5, System.currentTimeMillis())
        ps.executeUpdate()
    }
    val novoId = conn.createStatement().use { st ->
        st.executeQuery("SELECT last_insert_rowid()").use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }
    Database.ResultadoOAuth.Ok(novoId)
}

fun Database.buscarUsuarioPorEmail(email: String): Database.Usuario? = withConnection { conn ->
    conn.prepareStatement("SELECT id, email, provider, provider_id, email_verificado, created_at FROM usuarios WHERE email = ?").use { ps ->
        ps.setString(1, email)
        ps.executeQuery().use { rs -> if (rs.next()) rs.toUsuario() else null }
    }
}

fun Database.buscarUsuarioPorId(id: Long): Database.Usuario? = withConnection { conn ->
    conn.prepareStatement("SELECT id, email, provider, provider_id, email_verificado, created_at FROM usuarios WHERE id = ?").use { ps ->
        ps.setLong(1, id)
        ps.executeQuery().use { rs -> if (rs.next()) rs.toUsuario() else null }
    }
}

/**
 * Busca o usuário pela identidade estável do provedor
 * (provider + provider_id, isto é, o `sub`). É a identificação
 * que não depende do e-mail: a Apple só envia o e-mail no primeiro
 * login, então um usuário Apple já cadastrado precisa ser
 * reconhecido só pelo `sub` nos logins seguintes.
 */
fun Database.buscarPorProvider(provider: String, providerId: String): Database.Usuario? = withConnection { conn ->
    conn.prepareStatement("SELECT id, email, provider, provider_id, email_verificado, created_at FROM usuarios WHERE provider = ? AND provider_id = ?").use { ps ->
        ps.setString(1, provider)
        ps.setString(2, providerId)
        ps.executeQuery().use { rs -> if (rs.next()) rs.toUsuario() else null }
    }
}

/** Retorna o hash da senha do usuário (ou null se não tem senha — OAuth). */
fun Database.buscarSenhaHash(usuarioId: Long): String? = withConnection { conn ->
    conn.prepareStatement("SELECT senha_hash FROM usuarios WHERE id = ?").use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeQuery().use { rs -> if (rs.next()) rs.getString("senha_hash") else null }
    }
}

fun Database.marcarEmailVerificado(usuarioId: Long) = withConnection { conn ->
    conn.prepareStatement("UPDATE usuarios SET email_verificado = 1 WHERE id = ?").use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeUpdate()
    }
}

/** Atualiza o hash da senha do usuário (sem tocar nas sessões). */
fun Database.atualizarSenhaHash(usuarioId: Long, senhaHash: String) = withConnection { conn ->
    conn.prepareStatement("UPDATE usuarios SET senha_hash = ? WHERE id = ?").use { ps ->
        ps.setString(1, senhaHash)
        ps.setLong(2, usuarioId)
        ps.executeUpdate()
    }
}

/**
 * Atualiza a senha E revoga todas as sessões da conta (item 1 da
 * auditoria de segurança e redefinição de senha): quem troca a senha —
 * ou quem re-registra uma conta pendente com senha nova — não deixa
 * sessões antigas válidas. Sem isso, um token emitido com a senha
 * antiga continuaria valendo depois da troca.
 */
fun Database.atualizarSenhaERevogarSessoes(usuarioId: Long, senhaHash: String) = withConnection { conn ->
    conn.prepareStatement("UPDATE usuarios SET senha_hash = ? WHERE id = ?").use { ps ->
        ps.setString(1, senhaHash)
        ps.setLong(2, usuarioId)
        ps.executeUpdate()
    }
    conn.prepareStatement("DELETE FROM sessoes WHERE usuario_id = ?").use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeUpdate()
    }
}

/**
 * Revoga todas as sessões do usuário EXCETO a do token informado
 * (troca de senha logada: a sessão atual continua válida, as outras
 * morrem — a troca não desloga o aparelho em que ela foi feita, mas
 * derruba sessões em outros aparelhos).
 */
fun Database.revogarSessoesDoUsuarioExceto(usuarioId: Long, tokenManter: String) = withConnection { conn ->
    conn.prepareStatement("DELETE FROM sessoes WHERE usuario_id = ? AND token_hash != ?").use { ps ->
        ps.setLong(1, usuarioId)
        ps.setString(2, Tokens.hash(tokenManter))
        ps.executeUpdate()
    }
}

/**
 * Exclui a conta do usuário e TODOS os dados dela (item 36, LGPD):
 * registros, registros órfãos vinculados a ele, sessões (o token
 * atual morre junto), códigos de verificação do e-mail dele, conexão
 * com o OneDrive e a própria linha de `usuarios` — numa ÚNICA
 * transação. Ou tudo some, ou nada some: sem a transação, uma falha
 * no meio deixaria a conta pela metade (ex.: registros apagados e a
 * conta viva, ou a conta apagada e os registros órfãos).
 *
 * Os filhos são apagados antes do usuário: as FKs (`registros` e
 * `conexoes_microsoft` referenciam `usuarios(id)`, com
 * `foreign_keys = ON` em toda conexão) impediriam apagar o usuário
 * primeiro. Os órfãos têm `usuario_id` anulável (a migração v3 os
 * preservou) — só os vinculados a este usuário são apagados; os de
 * outros usuários ficam. Devolve false quando o usuário não existe
 * (nada é apagado) e true quando a conta foi excluída.
 */
fun Database.excluirConta(usuarioId: Long): Boolean = withConnection { conn ->
    conn.autoCommit = false
    try {
        val email = conn.prepareStatement("SELECT email FROM usuarios WHERE id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString("email") else null }
        } ?: run {
            conn.rollback()
            return@withConnection false
        }
        conn.prepareStatement("DELETE FROM registros WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM registros_orfaos WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM sessoes WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM conexoes_microsoft WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { ps ->
            ps.setString(1, email)
            ps.executeUpdate()
        }
        conn.prepareStatement("DELETE FROM usuarios WHERE id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
        conn.commit()
        true
    } catch (e: Exception) {
        conn.rollback()
        throw e
    } finally {
        conn.autoCommit = true
    }
}

/**
 * Cria uma sessão e devolve o token em texto claro (para entregar ao
 * cliente UMA vez). No banco fica só o hash SHA-256 do token.
 *
 * Aproveita o login para expurgar sessões e códigos expirados
 * ([expurgarExpirados], item 13): login é infrequente e o DELETE é
 * barato, então o expurgo roda periodicamente sem um job em segundo
 * plano. NÃO é feito em [criarSessaoComExpiracao] de propósito: os
 * testes criam sessões já expiradas por ela e o expurgo as apagaria
 * antes da asserção.
 */
fun Database.criarSessao(usuarioId: Long, duracaoMs: Long = 30L * 24 * 60 * 60 * 1000): String {
    expurgarExpirados()
    return criarSessaoComExpiracao(usuarioId, System.currentTimeMillis() + duracaoMs)
}

/**
 * Apaga sessões e códigos já expirados (item 13): a consulta de sessão
 * ([buscarSessao]) e a de código ([buscarCodigo]) já apagam a linha
 * que está sendo consultada, mas as que ninguém mais consulta ficariam
 * no banco para sempre (uma linha por login, 30 dias de validade).
 * Não apaga dado válido: só linhas com `expira_em` no passado.
 */
fun Database.expurgarExpirados() = withConnection { conn ->
    val agora = System.currentTimeMillis()
    conn.prepareStatement("DELETE FROM sessoes WHERE expira_em <= ?").use { ps ->
        ps.setLong(1, agora)
        ps.executeUpdate()
    }
    conn.prepareStatement("DELETE FROM codigos_verificacao WHERE expira_em <= ?").use { ps ->
        ps.setLong(1, agora)
        ps.executeUpdate()
    }
}

/** Como [criarSessao], mas com expiração explícita (usado nos testes). */
fun Database.criarSessaoComExpiracao(usuarioId: Long, expiraEm: Long): String = withConnection { conn ->
    val token = Tokens.gerar()
    conn.prepareStatement(
        "INSERT INTO sessoes (token_hash, usuario_id, expira_em, created_at) VALUES (?, ?, ?, ?)"
    ).use { ps ->
        ps.setString(1, Tokens.hash(token))
        ps.setLong(2, usuarioId)
        ps.setLong(3, expiraEm)
        ps.setLong(4, System.currentTimeMillis())
        ps.executeUpdate()
    }
    token
}

/** Valida o token (Bearer) e devolve a sessão, ou null se inválido/expirado. */
fun Database.buscarSessao(token: String): Database.Sessao? = withConnection { conn ->
    val hash = Tokens.hash(token)
    conn.prepareStatement("SELECT usuario_id, expira_em FROM sessoes WHERE token_hash = ?").use { ps ->
        ps.setString(1, hash)
        ps.executeQuery().use { rs ->
            if (!rs.next()) return@withConnection null
            val sessao = Database.Sessao(rs.getLong("usuario_id"), rs.getLong("expira_em"))
            // Sessão expirada é apagada na consulta: sem isso, as
            // linhas expiradas ficariam no banco para sempre (30 dias
            // de validade, uma linha por login).
            if (sessao.expiraEm <= System.currentTimeMillis()) {
                conn.prepareStatement("DELETE FROM sessoes WHERE token_hash = ?").use { del ->
                    del.setString(1, hash)
                    del.executeUpdate()
                }
                null
            } else sessao
        }
    }
}

/** Se a linha da sessão existe (válida ou expirada) — usado pelos testes. */
fun Database.existeSessao(token: String): Boolean = withConnection { conn ->
    conn.prepareStatement("SELECT 1 FROM sessoes WHERE token_hash = ?").use { ps ->
        ps.setString(1, Tokens.hash(token))
        ps.executeQuery().use { rs -> rs.next() }
    }
}

fun Database.revogarSessao(token: String) = withConnection { conn ->
    conn.prepareStatement("DELETE FROM sessoes WHERE token_hash = ?").use { ps ->
        ps.setString(1, Tokens.hash(token))
        ps.executeUpdate()
    }
}

/** Salva (substituindo) o código de verificação de um e-mail. */
fun Database.salvarCodigo(email: String, codigoHash: String, expiraEm: Long) = withConnection { conn ->
    conn.prepareStatement(
        "INSERT INTO codigos_verificacao (email, codigo_hash, expira_em, tentativas, created_at) " +
            "VALUES (?, ?, ?, 0, ?) " +
            "ON CONFLICT(email) DO UPDATE SET codigo_hash = excluded.codigo_hash, " +
            "expira_em = excluded.expira_em, tentativas = 0, created_at = excluded.created_at"
    ).use { ps ->
        ps.setString(1, email)
        ps.setString(2, codigoHash)
        ps.setLong(3, expiraEm)
        ps.setLong(4, System.currentTimeMillis())
        ps.executeUpdate()
    }
}

fun Database.buscarCodigo(email: String): Database.CodigoVerificacao? = withConnection { conn ->
    conn.prepareStatement(
        "SELECT email, codigo_hash, expira_em, tentativas, created_at FROM codigos_verificacao WHERE email = ?"
    ).use { ps ->
        ps.setString(1, email)
        ps.executeQuery().use { rs ->
            if (!rs.next()) null
            else {
                val codigo = Database.CodigoVerificacao(
                    rs.getString("email"),
                    rs.getString("codigo_hash"),
                    rs.getLong("expira_em"),
                    rs.getInt("tentativas"),
                    rs.getLong("created_at")
                )
                // Código expirado é apagado na consulta (e tratado como
                // inexistente nas rotas que usam buscarCodigo): sem isso,
                // códigos expirados ficariam no banco para sempre.
                if (codigo.expiraEm <= System.currentTimeMillis()) {
                    conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { del ->
                        del.setString(1, email)
                        del.executeUpdate()
                    }
                    null
                } else codigo
            }
        }
    }
}

/** Se a linha do código existe (válido ou expirado) — usado pelos testes. */
fun Database.existeCodigo(email: String): Boolean = withConnection { conn ->
    conn.prepareStatement("SELECT 1 FROM codigos_verificacao WHERE email = ?").use { ps ->
        ps.setString(1, email)
        ps.executeQuery().use { rs -> rs.next() }
    }
}

/**
 * Incrementa as tentativas de forma atômica (item 9): o UPDATE só
 * incrementa quando `tentativas < 5` — a checagem e o incremento são
 * uma única instrução no SQLite, então validações concorrentes não
 * conseguem ultrapassar o máximo de 5. Devolve false quando o código
 * já estava no teto (quem chama consome o código).
 *
 * O lock global do banco ([withConnection]) serializa cada instrução,
 * mas NÃO a sequência ler-checar-incrementar de
 * [validarCodigoVerificacao] (são duas chamadas com o lock solto no
 * meio) — por isso a atomicidade tem que estar no SQL. O "checar e
 * depois incrementar" antigo permitia 6+ tentativas erradas com duas
 * requisições simultâneas no limite.
 */
fun Database.registrarTentativaCodigo(email: String): Boolean = withConnection { conn ->
    conn.prepareStatement(
        "UPDATE codigos_verificacao SET tentativas = tentativas + 1 WHERE email = ? AND tentativas < 5"
    ).use { ps ->
        ps.setString(1, email)
        ps.executeUpdate() > 0
    }
}

fun Database.consumirCodigo(email: String) = withConnection { conn ->
    conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { ps ->
        ps.setString(1, email)
        ps.executeUpdate()
    }
}
