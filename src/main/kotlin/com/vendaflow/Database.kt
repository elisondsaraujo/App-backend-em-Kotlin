package com.vendaflow

import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.DriverManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
data class RegistroVenda(
    val id: Long,
    val nome: String,
    val email: String,
    val telefone: String,
    val valor: Double,
    val status: String,
    val createdAt: Long
)

@Serializable
data class RegistroInput(
    val nome: String,
    val email: String,
    val telefone: String,
    val valor: Double,
    val status: String
)

@Serializable
data class StatusResumo(
    val status: String,
    val quantidade: Int,
    val totalValor: Double
)

@Serializable
data class ResumoDashboard(
    val receitaConcluida: Double,
    val qtdConcluida: Int,
    val valorEmAberto: Double,
    val qtdEmAberto: Int,
    val totalRegistros: Int,
    val somaGeral: Double,
    val ticketMedio: Double,
    val porStatus: List<StatusResumo>,
    val recentes: List<RegistroVenda>
)

object Database {
    private val DB_URL = "jdbc:sqlite:" + (System.getenv("DB_PATH") ?: "vendaflow.db")
    private val lock = Any()

    private const val COLS = "id, nome, email, telefone, valor, status, created_at"

    private fun java.sql.ResultSet.toRegistro() = RegistroVenda(
        id = getLong("id"),
        nome = getString("nome"),
        email = getString("email"),
        telefone = getString("telefone"),
        valor = getDouble("valor"),
        status = getString("status"),
        createdAt = getLong("created_at")
    )


    val validStatuses = listOf("Concluída", "Pendente", "Em Negociação", "Cancelada")

    private fun <T> withConnection(block: (Connection) -> T): T = synchronized(lock) {
        DriverManager.getConnection(DB_URL).use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout = 5000")
            }
            block(conn)
        }
    }

    fun init() {
        withConnection { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = WAL")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS registros (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        nome TEXT NOT NULL,
                        email TEXT NOT NULL,
                        telefone TEXT NOT NULL,
                        valor REAL NOT NULL,
                        status TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                // Índices idempotentes para os filtros/ordenação usados por
                // listar(): filtro por status e ordenação por created_at.
                st.execute("CREATE INDEX IF NOT EXISTS idx_registros_status ON registros(status)")
                st.execute("CREATE INDEX IF NOT EXISTS idx_registros_created_at ON registros(created_at)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS usuarios (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        email TEXT UNIQUE NOT NULL,
                        senha_hash TEXT,
                        provider TEXT NOT NULL,
                        provider_id TEXT,
                        email_verificado INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS sessoes (
                        token_hash TEXT PRIMARY KEY,
                        usuario_id INTEGER NOT NULL,
                        expira_em INTEGER NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS codigos_verificacao (
                        email TEXT PRIMARY KEY,
                        codigo_hash TEXT NOT NULL,
                        expira_em INTEGER NOT NULL,
                        tentativas INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_sessoes_usuario ON sessoes(usuario_id)")
                // Conexão do OneDrive (Microsoft Graph). NÃO é login: a
                // Microsoft aqui conecta o OneDrive do usuário à conta
                // Vendi que ele já tem — uma conexão por usuário. O
                // refresh token é guardado CRIPTOGRAFADO (AES-256-GCM,
                // ver Criptografia); o access token nunca é guardado, só
                // vive em memória durante a requisição. O access token
                // expira em ~1h e o refresh rotaciona a cada uso.
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS conexoes_microsoft (
                        usuario_id INTEGER PRIMARY KEY,
                        microsoft_user_id TEXT NOT NULL,
                        email_microsoft TEXT NOT NULL,
                        refresh_token_criptografado TEXT NOT NULL,
                        access_token_expira_em INTEGER NOT NULL,
                        criado_em INTEGER NOT NULL,
                        atualizado_em INTEGER NOT NULL,
                        FOREIGN KEY (usuario_id) REFERENCES usuarios(id)
                    )
                    """.trimIndent()
                )
            }

            // Coluna de dono dos registros. O SQLite não tem IF NOT EXISTS
            // para ADD COLUMN, então checamos via PRAGMA table_info.
            val temUsuarioId = conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(registros)").use { rs ->
                    var achou = false
                    while (rs.next()) {
                        if (rs.getString("name") == "usuario_id") achou = true
                    }
                    achou
                }
            }
            if (!temUsuarioId) {
                conn.createStatement().use { st ->
                    st.execute("ALTER TABLE registros ADD COLUMN usuario_id INTEGER")
                }
                conn.createStatement().use { st ->
                    st.execute("CREATE INDEX IF NOT EXISTS idx_registros_usuario ON registros(usuario_id)")
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Autenticação: usuários, sessões e códigos de verificação.
    //
    // A senha NUNCA é guardada em texto claro (só o hash PBKDF2) e o token
    // de sessão NUNCA é guardado em texto claro (só o hash SHA-256).
    // ------------------------------------------------------------------

    data class Usuario(
        val id: Long,
        val email: String,
        val provider: String,
        val providerId: String?,
        val emailVerificado: Boolean,
        val createdAt: Long
    )

    data class Sessao(val usuarioId: Long, val expiraEm: Long)

    data class CodigoVerificacao(
        val email: String,
        val codigoHash: String,
        val expiraEm: Long,
        val tentativas: Int,
        val createdAt: Long
    )

    private fun java.sql.ResultSet.toUsuario() = Usuario(
        id = getLong("id"),
        email = getString("email"),
        provider = getString("provider"),
        providerId = getString("provider_id"),
        emailVerificado = getInt("email_verificado") == 1,
        createdAt = getLong("created_at")
    )

    /** Cria um usuário de e-mail + senha. O e-mail já vem normalizado (minúsculas). */
    fun criarUsuarioEmail(email: String, senhaHash: String): Long = withConnection { conn ->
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
     * Resultado de [criarOuBuscarUsuarioOAuth]: ou o id do usuário
     * (login normal ou criação), ou o motivo da recusa — sem conta
     * criada e sem sessão emitida.
     */
    sealed interface ResultadoOAuth {
        data class Ok(val usuarioId: Long) : ResultadoOAuth

        /** O e-mail já pertence a uma conta de outro login. */
        data class EmailDeOutroProvedor(val providerExistente: String) : ResultadoOAuth

        /**
         * O provedor não confirmou o e-mail como verificado e a conta
         * ainda não existe: criar a conta seria confiar num endereço
         * que ninguém provou ser do usuário.
         */
        data object EmailNaoVerificado : ResultadoOAuth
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
     *   [ResultadoOAuth.EmailDeOutroProvedor]; nada é criado nem
     *   vinculado, e nenhuma sessão deve ser emitida.
     * - E-mail não existe e o provedor não o confirmou como verificado
     *   → [ResultadoOAuth.EmailNaoVerificado]; nada é criado.
     * - E-mail não existe e está verificado → cria o usuário OAuth.
     */
    fun criarOuBuscarUsuarioOAuth(
        provider: String,
        providerId: String,
        email: String,
        emailVerificado: Boolean
    ): ResultadoOAuth = withConnection { conn ->
        val porProvider = conn.prepareStatement(
            "SELECT id FROM usuarios WHERE provider = ? AND provider_id = ?"
        ).use { ps ->
            ps.setString(1, provider)
            ps.setString(2, providerId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong("id") else null }
        }
        if (porProvider != null) return@withConnection ResultadoOAuth.Ok(porProvider)
        val porEmail = buscarUsuarioPorEmail(email)
        if (porEmail != null) {
            return@withConnection ResultadoOAuth.EmailDeOutroProvedor(porEmail.provider)
        }
        if (!emailVerificado) return@withConnection ResultadoOAuth.EmailNaoVerificado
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
        ResultadoOAuth.Ok(novoId)
    }

    fun buscarUsuarioPorEmail(email: String): Usuario? = withConnection { conn ->
        conn.prepareStatement("SELECT id, email, provider, provider_id, email_verificado, created_at FROM usuarios WHERE email = ?").use { ps ->
            ps.setString(1, email)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toUsuario() else null }
        }
    }

    fun buscarUsuarioPorId(id: Long): Usuario? = withConnection { conn ->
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
    fun buscarPorProvider(provider: String, providerId: String): Usuario? = withConnection { conn ->
        conn.prepareStatement("SELECT id, email, provider, provider_id, email_verificado, created_at FROM usuarios WHERE provider = ? AND provider_id = ?").use { ps ->
            ps.setString(1, provider)
            ps.setString(2, providerId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toUsuario() else null }
        }
    }

    /** Retorna o hash da senha do usuário (ou null se não tem senha — OAuth). */
    fun buscarSenhaHash(usuarioId: Long): String? = withConnection { conn ->
        conn.prepareStatement("SELECT senha_hash FROM usuarios WHERE id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString("senha_hash") else null }
        }
    }

    fun marcarEmailVerificado(usuarioId: Long) = withConnection { conn ->
        conn.prepareStatement("UPDATE usuarios SET email_verificado = 1 WHERE id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
    }

    /**
     * Cria uma sessão e devolve o token em texto claro (para entregar ao
     * cliente UMA vez). No banco fica só o hash SHA-256 do token.
     */
    fun criarSessao(usuarioId: Long, duracaoMs: Long = 30L * 24 * 60 * 60 * 1000): String =
        criarSessaoComExpiracao(usuarioId, System.currentTimeMillis() + duracaoMs)

    /** Como [criarSessao], mas com expiração explícita (usado nos testes). */
    fun criarSessaoComExpiracao(usuarioId: Long, expiraEm: Long): String = withConnection { conn ->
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
    fun buscarSessao(token: String): Sessao? = withConnection { conn ->
        val hash = Tokens.hash(token)
        conn.prepareStatement("SELECT usuario_id, expira_em FROM sessoes WHERE token_hash = ?").use { ps ->
            ps.setString(1, hash)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return@withConnection null
                val sessao = Sessao(rs.getLong("usuario_id"), rs.getLong("expira_em"))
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
    fun existeSessao(token: String): Boolean = withConnection { conn ->
        conn.prepareStatement("SELECT 1 FROM sessoes WHERE token_hash = ?").use { ps ->
            ps.setString(1, Tokens.hash(token))
            ps.executeQuery().use { rs -> rs.next() }
        }
    }

    fun revogarSessao(token: String) = withConnection { conn ->
        conn.prepareStatement("DELETE FROM sessoes WHERE token_hash = ?").use { ps ->
            ps.setString(1, Tokens.hash(token))
            ps.executeUpdate()
        }
    }

    /** Salva (substituindo) o código de verificação de um e-mail. */
    fun salvarCodigo(email: String, codigoHash: String, expiraEm: Long) = withConnection { conn ->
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

    fun buscarCodigo(email: String): CodigoVerificacao? = withConnection { conn ->
        conn.prepareStatement(
            "SELECT email, codigo_hash, expira_em, tentativas, created_at FROM codigos_verificacao WHERE email = ?"
        ).use { ps ->
            ps.setString(1, email)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null
                else {
                    val codigo = CodigoVerificacao(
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
    fun existeCodigo(email: String): Boolean = withConnection { conn ->
        conn.prepareStatement("SELECT 1 FROM codigos_verificacao WHERE email = ?").use { ps ->
            ps.setString(1, email)
            ps.executeQuery().use { rs -> rs.next() }
        }
    }

    fun registrarTentativaCodigo(email: String) = withConnection { conn ->
        conn.prepareStatement(
            "UPDATE codigos_verificacao SET tentativas = tentativas + 1 WHERE email = ?"
        ).use { ps ->
            ps.setString(1, email)
            ps.executeUpdate()
        }
    }

    fun consumirCodigo(email: String) = withConnection { conn ->
        conn.prepareStatement("DELETE FROM codigos_verificacao WHERE email = ?").use { ps ->
            ps.setString(1, email)
            ps.executeUpdate()
        }
    }

    // ------------------------------------------------------------------
    // OneDrive (Microsoft Graph): conexão de arquivos do usuário.
    //
    // A conexão NÃO é um login: o usuário já está logado no Vendi e
    // vincula o OneDrive dele. O refresh token é guardado criptografado
    // (ver Criptografia) e rotaciona a cada uso; o access token nunca é
    // guardado.
    // ------------------------------------------------------------------

    data class ConexaoMicrosoft(
        val usuarioId: Long,
        val microsoftUserId: String,
        val emailMicrosoft: String,
        val refreshTokenCriptografado: String,
        val accessTokenExpiraEm: Long,
        val criadoEm: Long,
        val atualizadoEm: Long
    )

    private fun java.sql.ResultSet.toConexaoMicrosoft() = ConexaoMicrosoft(
        usuarioId = getLong("usuario_id"),
        microsoftUserId = getString("microsoft_user_id"),
        emailMicrosoft = getString("email_microsoft"),
        refreshTokenCriptografado = getString("refresh_token_criptografado"),
        accessTokenExpiraEm = getLong("access_token_expira_em"),
        criadoEm = getLong("criado_em"),
        atualizadoEm = getLong("atualizado_em")
    )

    /** Salva (substituindo) a conexão do OneDrive do usuário. */
    fun salvarConexaoMicrosoft(
        usuarioId: Long,
        microsoftUserId: String,
        emailMicrosoft: String,
        refreshTokenCriptografado: String,
        accessTokenExpiraEm: Long
    ) = withConnection { conn ->
        val agora = System.currentTimeMillis()
        conn.prepareStatement(
            "INSERT INTO conexoes_microsoft (usuario_id, microsoft_user_id, email_microsoft, " +
                "refresh_token_criptografado, access_token_expira_em, criado_em, atualizado_em) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(usuario_id) DO UPDATE SET microsoft_user_id = excluded.microsoft_user_id, " +
                "email_microsoft = excluded.email_microsoft, " +
                "refresh_token_criptografado = excluded.refresh_token_criptografado, " +
                "access_token_expira_em = excluded.access_token_expira_em, " +
                "atualizado_em = excluded.atualizado_em"
        ).use { ps ->
            ps.setLong(1, usuarioId)
            ps.setString(2, microsoftUserId)
            ps.setString(3, emailMicrosoft)
            ps.setString(4, refreshTokenCriptografado)
            ps.setLong(5, accessTokenExpiraEm)
            ps.setLong(6, agora)
            ps.setLong(7, agora)
            ps.executeUpdate()
        }
    }

    /** A conexão do OneDrive do usuário, ou null quando não conectou. */
    fun buscarConexaoMicrosoft(usuarioId: Long): ConexaoMicrosoft? = withConnection { conn ->
        conn.prepareStatement(
            "SELECT usuario_id, microsoft_user_id, email_microsoft, refresh_token_criptografado, " +
                "access_token_expira_em, criado_em, atualizado_em FROM conexoes_microsoft WHERE usuario_id = ?"
        ).use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.toConexaoMicrosoft() else null }
        }
    }

    /** Atualiza o refresh token (rotação) e a expiração do access token. */
    fun atualizarRefreshMicrosoft(usuarioId: Long, refreshTokenCriptografado: String, accessTokenExpiraEm: Long) =
        withConnection { conn ->
            conn.prepareStatement(
                "UPDATE conexoes_microsoft SET refresh_token_criptografado = ?, " +
                    "access_token_expira_em = ?, atualizado_em = ? WHERE usuario_id = ?"
            ).use { ps ->
                ps.setString(1, refreshTokenCriptografado)
                ps.setLong(2, accessTokenExpiraEm)
                ps.setLong(3, System.currentTimeMillis())
                ps.setLong(4, usuarioId)
                ps.executeUpdate()
            }
        }

    /** Desconecta o OneDrive do usuário (apaga a conexão e o refresh). */
    fun removerConexaoMicrosoft(usuarioId: Long) = withConnection { conn ->
        conn.prepareStatement("DELETE FROM conexoes_microsoft WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeUpdate()
        }
    }

    /** Escapa os curingas do LIKE (\) para busca literal — ver [listar]. */
    private fun escaparLike(termo: String): String =
        termo.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * Lista registros com os filtros de antes. Quando [paginacao] é null
     * (exportação de CSV), retorna todos, como antes. Quando informada,
     * aplica LIMIT/OFFSET — os valores de LIMIT/OFFSET são inteiros já
     * validados por [Paginacao.parse], nunca texto do usuário.
     */
    /**
     * Lista SOMENTE os registros do usuário dono ([usuarioId]). Registros
     * antigos com usuario_id NULL não aparecem para ninguém.
     */
    fun listar(
        query: String,
        status: String,
        sort: String,
        paginacao: Paginacao? = null,
        usuarioId: Long
    ): List<RegistroVenda> = withConnection { conn ->
        val sql = StringBuilder("SELECT $COLS FROM registros WHERE usuario_id = ?")
        val params = mutableListOf<Any>(usuarioId)

        if (query.isNotBlank()) {
            // Os curingas do LIKE (%, _) são escapados: sem isso, buscar
            // "100%" casaria com qualquer nome com "100" seguido de
            // qualquer coisa. O ESCAPE '\' vale para as três cláusulas.
            sql.append(" AND (LOWER(nome) LIKE ? ESCAPE '\\' OR LOWER(email) LIKE ? ESCAPE '\\' OR LOWER(telefone) LIKE ? ESCAPE '\\')")
            val pattern = "%${escaparLike(query.trim().lowercase())}%"
            params.add(pattern)
            params.add(pattern)
            params.add(pattern)
        }

        if (status.isNotBlank() && status != "Todos") {
            sql.append(" AND status = ?")
            params.add(status)
        }

        val orderClause = when (sort) {
            "maior-valor" -> "valor DESC, id DESC"
            "menor-valor" -> "valor ASC, id DESC"
            "nome-az" -> "LOWER(nome) ASC, id DESC"
            else -> "created_at DESC, id DESC"
        }
        sql.append(" ORDER BY $orderClause")

        if (paginacao != null) {
            sql.append(" LIMIT ? OFFSET ?")
            params.add(paginacao.limit)
            params.add(paginacao.offset)
        }

        conn.prepareStatement(sql.toString()).use { ps ->
            params.forEachIndexed { idx, value ->
                when (value) {
                    is Int -> ps.setInt(idx + 1, value)
                    is Long -> ps.setLong(idx + 1, value)
                    else -> ps.setString(idx + 1, value.toString())
                }
            }
            ps.executeQuery().use { rs ->
                val list = mutableListOf<RegistroVenda>()
                while (rs.next()) {
                    list.add(
                        rs.toRegistro()
                    )
                }
                list
            }
        }
    }

    fun inserir(input: RegistroInput, usuarioId: Long): RegistroVenda = withConnection { conn ->
        val now = System.currentTimeMillis()
        val sql = "INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES (?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, input.nome.trim())
            ps.setString(2, input.email.trim())
            ps.setString(3, input.telefone.trim())
            ps.setDouble(4, input.valor)
            ps.setString(5, input.status)
            ps.setLong(6, now)
            ps.setLong(7, usuarioId)
            ps.executeUpdate()
        }

        val newId = conn.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

        RegistroVenda(
            id = newId,
            nome = input.nome.trim(),
            email = input.email.trim(),
            telefone = input.telefone.trim(),
            valor = input.valor,
            status = input.status,
            createdAt = now
        )
    }

    fun atualizar(id: Long, input: RegistroInput, usuarioId: Long): RegistroVenda? = withConnection { conn ->
        val sql = "UPDATE registros SET nome = ?, email = ?, telefone = ?, valor = ?, status = ? WHERE id = ? AND usuario_id = ?"
        val affected = conn.prepareStatement(sql).use { ps ->
            ps.setString(1, input.nome.trim())
            ps.setString(2, input.email.trim())
            ps.setString(3, input.telefone.trim())
            ps.setDouble(4, input.valor)
            ps.setString(5, input.status)
            ps.setLong(6, id)
            ps.setLong(7, usuarioId)
            ps.executeUpdate()
        }
        if (affected == 0) return@withConnection null

        conn.prepareStatement("SELECT id, nome, email, telefone, valor, status, created_at FROM registros WHERE id = ? AND usuario_id = ?").use { ps ->
            ps.setLong(1, id)
            ps.setLong(2, usuarioId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null
                else rs.toRegistro()
            }
        }
    }

    fun excluir(id: Long, usuarioId: Long): Boolean = withConnection { conn ->
        conn.prepareStatement("DELETE FROM registros WHERE id = ? AND usuario_id = ?").use { ps ->
            ps.setLong(1, id)
            ps.setLong(2, usuarioId)
            ps.executeUpdate() > 0
        }
    }

    fun obterResumo(usuarioId: Long): ResumoDashboard = withConnection { conn ->
        val statsMap = mutableMapOf<String, Pair<Int, Double>>()
        val groupSql = "SELECT status, COUNT(*) AS qtd, COALESCE(SUM(valor), 0.0) AS total FROM registros WHERE usuario_id = ? GROUP BY status"
        conn.prepareStatement(groupSql).use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    statsMap[rs.getString("status")] = rs.getInt("qtd") to rs.getDouble("total")
                }
            }
        }

        val porStatus = validStatuses.map { st ->
            val (qtd, total) = statsMap[st] ?: (0 to 0.0)
            StatusResumo(status = st, quantidade = qtd, totalValor = total)
        }

        val concluida = porStatus.first { it.status == "Concluída" }
        val pendente = porStatus.first { it.status == "Pendente" }
        val negociacao = porStatus.first { it.status == "Em Negociação" }
        val cancelada = porStatus.first { it.status == "Cancelada" }

        val totalRegistros = porStatus.sumOf { it.quantidade }
        val somaGeral = porStatus.sumOf { it.totalValor }
        val qtdEmAberto = pendente.quantidade + negociacao.quantidade
        val valorEmAberto = pendente.totalValor + negociacao.totalValor
        val qtdAtivos = totalRegistros - cancelada.quantidade
        val valorAtivos = somaGeral - cancelada.totalValor
        val ticketMedio = if (qtdAtivos > 0) valorAtivos / qtdAtivos else 0.0

        val recentes = mutableListOf<RegistroVenda>()
        val recentSql = "SELECT id, nome, email, telefone, valor, status, created_at FROM registros WHERE usuario_id = ? ORDER BY created_at DESC, id DESC LIMIT 5"
        conn.prepareStatement(recentSql).use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    recentes.add(
                        rs.toRegistro()
                    )
                }
            }
        }

        ResumoDashboard(
            receitaConcluida = concluida.totalValor,
            qtdConcluida = concluida.quantidade,
            valorEmAberto = valorEmAberto,
            qtdEmAberto = qtdEmAberto,
            totalRegistros = totalRegistros,
            somaGeral = somaGeral,
            ticketMedio = ticketMedio,
            porStatus = porStatus,
            recentes = recentes
        )
    }

    fun exportarCsvBytes(usuarioId: Long): ByteArray {
        val todos = listar(query = "", status = "Todos", sort = "recentes", usuarioId = usuarioId)
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))

        val header = listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro")
            .joinToString(";") { CsvUtils.cell(it) }

        val rows = todos.joinToString("\r\n") { r ->
            val valorFormatado = String.format(Locale("pt", "BR"), "%.2f", r.valor)
            listOf(
                r.id.toString(),
                r.nome,
                r.email,
                r.telefone,
                valorFormatado,
                r.status,
                sdf.format(Date(r.createdAt))
            ).joinToString(";") { CsvUtils.cell(it) }
        }

        val csvString = "$header\r\n$rows"
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        return bom + csvString.toByteArray(Charsets.UTF_8)
    }

    // ------------------------- Importação de CSV -------------------------

    /** Um erro numa linha do arquivo importado (número da linha no arquivo). */
    @Serializable
    data class ErroImportacaoCsv(val linha: Int, val motivo: String)

    /** Resultado de [importarCsvBytes]: importados, ignorados e os erros. */
    @Serializable
    data class ResultadoImportacaoCsv(
        val importados: Int,
        val ignorados: Int,
        val erros: List<ErroImportacaoCsv>
    )

    /**
     * O arquivo como um todo não pode ser importado (vazio, sem cabeçalho
     * válido, acima do limite). [httpStatus] é 400 ou 413 e a rota devolve
     * esse status com a mensagem.
     */
    class CsvImportInvalido(val httpStatus: Int, mensagem: String) : IllegalArgumentException(mensagem)

    /** Máximo de linhas de dados por importação (acima disso, 413). */
    const val MAX_IMPORT_LINHAS = 5000

    /** Máximo de erros devolvidos na resposta (o total vai em `ignorados`). */
    const val MAX_IMPORT_ERROS = 50

    /** Máximo de linhas de dados e de erros devolvidos na prévia. */
    const val MAX_PREVIA_LINHAS = 10
    const val MAX_PREVIA_ERROS = 10

    /**
     * Análise de um arquivo para importar — o que a importação e a prévia
     * compartilham: mesmo parser, mesma detecção de delimitador (CSV) e
     * mesma validação por linha. A prévia só não insere nada.
     * [delimitador] é null para .xlsx (não há delimitador) e [formato] é
     * "csv" ou "xlsx".
     */
    class AnaliseCsv internal constructor(
        val delimitador: Char?,
        val formato: String,
        val colunas: List<String>,
        val linhasPrevias: List<List<String>>,
        val totalLinhas: Int,
        val validos: List<RegistroInput>,
        val erros: List<ErroImportacaoCsv>
    )

    /** Resposta da prévia (POST /api/importar-csv/preview e /api/onedrive/preview). */
    @Serializable
    data class PreviaImportacaoCsv(
        val delimitador: String?,
        val formato: String = "csv",
        val nomeArquivo: String = "",
        val itemId: String = "",
        val colunas: List<String>,
        val linhas: List<List<String>>,
        val totalLinhas: Int,
        val validas: Int,
        val invalidas: Int,
        val erros: List<ErroImportacaoCsv>
    )

    /**
     * Analisa um CSV para importar: detecta o delimitador
     * ([CsvUtils.detectarDelimitador]: `,`, `;`, tab ou `|`; sem delimitador
     * claro cai em `;`, o formato da exportação do app), faz o parse e
     * valida cada linha. O formato da exportação (`;`, aspas duplas, BOM
     * opcional, valores em pt-BR "1.234,56" ou simples "1234.56") continua
     * funcionando exatamente como antes.
     *
     * - O cabeçalho é mapeado pelo nome da coluna (sem diferenciar
     *   maiúsculas/minúsculas, com trim, em qualquer ordem). As colunas
     *   `ID` e `Data de Cadastro`, quando presentes (arquivo exportado pelo
     *   próprio app), são ignoradas: o registro ganha ID novo e data atual.
     * - Cada linha passa por [Validacao.validar], as mesmas regras do
     *   cadastro manual. Linhas inválidas são puladas e reportadas com o
     *   número da linha no arquivo e o motivo; as válidas são importadas.
     * - E-mail já cadastrado para o usuário — no banco ou repetido no
     *   próprio arquivo — é erro da linha, não duplicata silenciosa: o
     *   usuário decide o que fazer com a linha (editar, apagar ou importar
     *   de outro jeito). A comparação ignora maiúsculas/minúsculas.
     * - Todas as linhas são validadas antes de inserir qualquer uma. Os
     *   registros pertencem ao [usuarioId], como na exportação.
     */
    private fun analisarCsvBytes(bytes: ByteArray, usuarioId: Long): AnaliseCsv {
        val texto = bytes.toString(Charsets.UTF_8)
        val delimitador = CsvUtils.detectarDelimitador(texto)
        val linhas = CsvUtils.parse(texto, delimitador)
        if (linhas.isEmpty()) {
            throw CsvImportInvalido(400, "O arquivo CSV está vazio.")
        }
        return analisarLinhas(linhas, usuarioId, delimitador, "csv")
    }

    /** Analisa um arquivo .xlsx: lê as linhas com o POI e valida como o CSV. */
    private fun analisarXlsxBytes(bytes: ByteArray, usuarioId: Long): AnaliseCsv {
        val linhas = try {
            XlsxUtils.lerPlanilha(bytes)
        } catch (e: Exception) {
            throw CsvImportInvalido(400, "O arquivo Excel não pôde ser lido.")
        }
        if (linhas.isEmpty()) {
            throw CsvImportInvalido(400, "O arquivo Excel está vazio.")
        }
        return analisarLinhas(linhas, usuarioId, null, "xlsx")
    }

    /**
     * Validação por linha, compartilhada pelo CSV e pelo .xlsx: mapeia o
     * cabeçalho pelo nome da coluna e valida cada linha com as mesmas
     * regras do cadastro manual (ver o comentário de [analisarCsvBytes]
     * sobre o mapeamento, as duplicatas e a validação).
     */
    private fun analisarLinhas(
        linhas: List<List<String>>,
        usuarioId: Long,
        delimitador: Char?,
        formato: String
    ): AnaliseCsv {
        val cabecalho = linhas[0]
        fun indiceDe(vararg nomes: String): Int? {
            val normalizados = cabecalho.map { it.trim().lowercase() }
            for (nome in nomes) {
                val idx = normalizados.indexOf(nome)
                if (idx >= 0) return idx
            }
            return null
        }
        val idxNome = indiceDe("nome")
        val idxEmail = indiceDe("e-mail", "email")
        val idxTelefone = indiceDe("telefone")
        val idxValor = indiceDe("valor (r$)", "valor")
        val idxStatus = indiceDe("status")
        val faltando = listOf(
            "Nome" to idxNome,
            "E-mail" to idxEmail,
            "Telefone" to idxTelefone,
            "Valor (R$)" to idxValor,
            "Status" to idxStatus
        ).firstOrNull { it.second == null }
        if (faltando != null) {
            throw CsvImportInvalido(400, "Coluna obrigatória ausente: ${faltando.first}.")
        }

        val dados = linhas.drop(1)
        if (dados.isEmpty()) {
            throw CsvImportInvalido(400, "O arquivo não tem registros para importar.")
        }
        if (dados.size > MAX_IMPORT_LINHAS) {
            throw CsvImportInvalido(
                413,
                "O arquivo tem mais de $MAX_IMPORT_LINHAS registros (máximo $MAX_IMPORT_LINHAS por importação)."
            )
        }

        // E-mails que o usuário já tem, para não criar duplicata silenciosa.
        val emailsExistentes = withConnection { conn ->
            conn.prepareStatement("SELECT email FROM registros WHERE usuario_id = ?").use { ps ->
                ps.setLong(1, usuarioId)
                ps.executeQuery().use { rs ->
                    val set = mutableSetOf<String>()
                    while (rs.next()) set.add(rs.getString(1).lowercase())
                    set
                }
            }
        }
        val emailsVistos = mutableSetOf<String>()

        val validos = mutableListOf<RegistroInput>()
        val erros = mutableListOf<ErroImportacaoCsv>()
        fun celula(linha: List<String>, idx: Int): String =
            if (idx < linha.size) linha[idx].trim() else ""

        for ((i, linha) in dados.withIndex()) {
            val numeroLinha = i + 2 // a linha 1 é o cabeçalho
            val nome = celula(linha, idxNome!!)
            val email = celula(linha, idxEmail!!)
            val telefone = celula(linha, idxTelefone!!)
            val valorTexto = celula(linha, idxValor!!)
            val status = celula(linha, idxStatus!!)
            val valor = CsvUtils.parseValor(valorTexto)
            if (valor == null) {
                erros.add(ErroImportacaoCsv(numeroLinha, "Valor inválido: \"$valorTexto\"."))
                continue
            }
            val input = RegistroInput(nome, email, telefone, valor, status)
            val erroValidacao = Validacao.validar(input)
            if (erroValidacao != null) {
                erros.add(ErroImportacaoCsv(numeroLinha, erroValidacao))
                continue
            }
            val emailChave = email.lowercase()
            if (emailChave in emailsExistentes || emailChave in emailsVistos) {
                erros.add(ErroImportacaoCsv(numeroLinha, "E-mail já cadastrado: $email."))
                continue
            }
            emailsVistos.add(emailChave)
            validos.add(input)
        }

        // Colunas reconhecidas, na ordem em que aparecem no cabeçalho, e as
        // primeiras linhas já mapeadas para elas (o que a prévia mostra).
        val colunasComIndice = listOf(
            "Nome" to idxNome!!,
            "E-mail" to idxEmail!!,
            "Telefone" to idxTelefone!!,
            "Valor (R$)" to idxValor!!,
            "Status" to idxStatus!!
        ).sortedBy { it.second }
        return AnaliseCsv(
            delimitador = delimitador,
            formato = formato,
            colunas = colunasComIndice.map { it.first },
            linhasPrevias = dados.take(MAX_PREVIA_LINHAS).map { linha ->
                colunasComIndice.map { (_, idx) -> celula(linha, idx) }
            },
            totalLinhas = dados.size,
            validos = validos,
            erros = erros
        )
    }

    /**
     * Importa registros de um CSV (ver [analisarCsvBytes]). As linhas
     * válidas entram numa única transação (se a inserção falhar, nada é
     * importado); as inválidas são reportadas com linha e motivo.
     */
    fun importarCsvBytes(bytes: ByteArray, usuarioId: Long): ResultadoImportacaoCsv {
        val analise = analisarCsvBytes(bytes, usuarioId)
        return importarAnalise(analise, usuarioId)
    }

    /** Importa registros de um .xlsx (ver [analisarXlsxBytes]). */
    fun importarXlsxBytes(bytes: ByteArray, usuarioId: Long): ResultadoImportacaoCsv {
        val analise = analisarXlsxBytes(bytes, usuarioId)
        return importarAnalise(analise, usuarioId)
    }

    /** Insere as linhas válidas de uma análise numa única transação. */
    private fun importarAnalise(analise: AnaliseCsv, usuarioId: Long): ResultadoImportacaoCsv {
        val validos = analise.validos
        // Só depois de validar tudo: insere os válidos numa única transação.
        if (validos.isNotEmpty()) {
            withConnection { conn ->
                val antigoAutoCommit = conn.autoCommit
                conn.autoCommit = false
                try {
                    val sql = "INSERT INTO registros (nome, email, telefone, valor, status, created_at, usuario_id) VALUES (?, ?, ?, ?, ?, ?, ?)"
                    conn.prepareStatement(sql).use { ps ->
                        val agora = System.currentTimeMillis()
                        for (input in validos) {
                            ps.setString(1, input.nome.trim())
                            ps.setString(2, input.email.trim())
                            ps.setString(3, input.telefone.trim())
                            ps.setDouble(4, input.valor)
                            ps.setString(5, input.status)
                            ps.setLong(6, agora)
                            ps.setLong(7, usuarioId)
                            ps.addBatch()
                        }
                        ps.executeBatch()
                    }
                    conn.commit()
                } catch (e: Exception) {
                    conn.rollback()
                    throw e
                } finally {
                    conn.autoCommit = antigoAutoCommit
                }
            }
        }

        return ResultadoImportacaoCsv(
            importados = validos.size,
            ignorados = analise.erros.size,
            erros = analise.erros.take(MAX_IMPORT_ERROS)
        )
    }

    /**
     * Prévia da importação: analisa o arquivo exatamente como
     * [importarCsvBytes] faria (mesmo parser, mesma detecção de delimitador,
     * mesma validação), mas NÃO importa nada. Devolve o delimitador
     * detectado, as colunas reconhecidas, as primeiras linhas mapeadas e as
     * contagens — o que o frontend mostra na tabela de prévia antes de o
     * usuário confirmar a importação.
     */
    fun preverImportacaoCsvBytes(bytes: ByteArray, usuarioId: Long): PreviaImportacaoCsv {
        return previaDe(analisarCsvBytes(bytes, usuarioId))
    }

    /** Prévia da importação de um .xlsx (ver [analisarXlsxBytes]). */
    fun preverImportacaoXlsxBytes(
        bytes: ByteArray,
        usuarioId: Long,
        nomeArquivo: String = "",
        itemId: String = ""
    ): PreviaImportacaoCsv {
        return previaDe(analisarXlsxBytes(bytes, usuarioId), nomeArquivo, itemId)
    }

    private fun previaDe(
        analise: AnaliseCsv,
        nomeArquivo: String = "",
        itemId: String = ""
    ): PreviaImportacaoCsv {
        return PreviaImportacaoCsv(
            delimitador = analise.delimitador?.toString(),
            formato = analise.formato,
            nomeArquivo = nomeArquivo,
            itemId = itemId,
            colunas = analise.colunas,
            linhas = analise.linhasPrevias,
            totalLinhas = analise.totalLinhas,
            validas = analise.validos.size,
            invalidas = analise.erros.size,
            erros = analise.erros.take(MAX_PREVIA_ERROS)
        )
    }

    /**
     * Exporta os registros do usuário para Excel (.xlsx) de verdade, com as
     * mesmas colunas da exportação CSV — ver [XlsxUtils.gerarPlanilha].
     */
    fun exportarXlsxBytes(usuarioId: Long): ByteArray {
        val todos = listar(query = "", status = "Todos", sort = "recentes", usuarioId = usuarioId)
        return XlsxUtils.gerarPlanilha(todos)
    }
}
