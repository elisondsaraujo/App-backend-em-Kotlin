package com.vendaflow

import kotlinx.serialization.Serializable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

@Serializable
data class RegistroVenda(
    val id: Long,
    val nome: String,
    val email: String,
    val telefone: String,
    /** Valor em CENTAVOS (item 15): nunca `Double` — `0.10 + 0.20` em binário não é `0.30`. */
    val valor: Long,
    val status: String,
    val createdAt: Long
)

@Serializable
data class RegistroInput(
    val nome: String,
    val email: String,
    val telefone: String,
    /** Valor em CENTAVOS (item 15). */
    val valor: Long,
    val status: String
)

@Serializable
data class StatusResumo(
    val status: String,
    val quantidade: Int,
    /** Total em CENTAVOS (item 15). */
    val totalValor: Long
)

@Serializable
data class ResumoDashboard(
    /** Soma das Concluídas, em CENTAVOS. */
    val receitaConcluida: Long,
    val qtdConcluida: Int,
    val totalRegistros: Int,
    /**
     * Faturamento BRUTO, em CENTAVOS (item 18): é bruto mesmo — INCLUI
     * as Canceladas (é o sentido de "bruto").
     */
    val somaGeral: Long,
    /**
     * Ticket médio em CENTAVOS (item 17): o backend é a fonte da verdade
     * e EXCLUI as Canceladas — o frontend exibe este valor, sem calcular
     * no front. Arredondado para o centavo mais próximo (meio para cima).
     *
     * Os campos `valorEmAberto`/`qtdEmAberto` foram REMOVIDOS (item 17):
     * nada os usava — o dashboard mostra a soma geral e as rejeições
     * vêm de `porStatus` — e campo morto na API não fica.
     */
    val ticketMedio: Long,
    val porStatus: List<StatusResumo>,
    val recentes: List<RegistroVenda>
)

object Database {
    /**
     * Item 28 — onde fica o banco.
     *
     * O nome real do arquivo é `vendaflow.db` (o README dizia `vendi.db`,
     * que nunca existiu). `DB_PATH` manda quando definido — em produção
     * ele vale `/data/vendaflow.db` (volume do Railway montado em
     * `/data`). Sem `DB_PATH`, o padrão cai no volume quando ele existe
     * (é o caso do Railway, mesmo que a variável seja esquecida) e no
     * arquivo local `vendaflow.db` quando não existe (dev local).
     *
     * NÃO renomear o arquivo padrão: o banco de produção já é
     * `/data/vendaflow.db` — outro nome órfaria os dados. A função é
     * pura (recebe o env e a existência do volume) para ser testável sem
     * mexer no ambiente do teste.
     */
    fun resolverCaminhoBanco(dbPathEnv: String?, volumeDataExiste: Boolean): String =
        dbPathEnv?.takeIf { it.isNotBlank() }
            ?: if (volumeDataExiste) "/data/vendaflow.db" else "vendaflow.db"

    private val DB_URL =
        "jdbc:sqlite:" + resolverCaminhoBanco(System.getenv("DB_PATH"), File("/data").isDirectory)
    private val lock = Any()

    internal const val COLS = "id, nome, email, telefone, valor_centavos, status, created_at"

    val validStatuses = listOf("Concluída", "Pendente", "Em Negociação", "Cancelada")

    /**
     * O e-mail já existe para este usuário (índice único da v2, item 19).
     * Cadastro/edição respondem 409; na importação vira erro da linha.
     */
    class EmailDuplicadoException : RuntimeException("E-mail já cadastrado.")

    /** A SQLException é uma violação do índice único de e-mail (item 19)? */
    fun ehViolacaoUnica(e: java.sql.SQLException): Boolean =
        e.message?.contains("UNIQUE constraint failed") == true

    /**
     * Item 23 — decisão de concorrência: lock global + uma conexão por
     * chamada, MANTIDOS (sem pool).
     *
     * Medido nesta VM (DesempenhoFase4Test, 2026-12-06): insert
     * sequencial ~2 ms (média de 100 inserts, 2065 µs); 20 escritas
     * simultâneas completam em ~34 ms, sem perda e sem
     * `database is locked`; leituras concorrentes com escritas não
     * falham. O app é de um usuário, com volume baixo — o lock não é o
     * gargalo: mesmo 100 escritas/segundo dariam ~200 ms de trabalho
     * serializado por segundo, e o `busy_timeout` de 5 s absorve picos.
     *
     * Por que não um pool: o SQLite em WAL permite um escritor + vários
     * leitores, mas o pool só ajudaria as leituras — e para não quebrar
     * a consistência seria preciso separar leitura de escrita em todos
     * os call sites (a importação segura uma transação de escrita longa;
     * um segundo escritor concorrente bateria no `busy_timeout` e
     * falharia, onde hoje o lock o faz esperar). O ganho seria
     * milissegundos em leituras que já custam ~1 ms, ao preço de
     * reescrever o acesso ao banco inteiro. Se o volume crescer, o
     * primeiro passo é medir de novo — o teste de concorrência já
     * existe para provar que nada se perde.
     *
     * O WAL já estava ligado ([init]): com ele, um leitor externo
     * (ex.: `sqlite3` na CLI) não bloqueia o escritor do app e
     * vice-versa. O `foreign_keys = ON` e o `busy_timeout` são por
     * conexão, por isso vão aqui — nenhuma conexão do app escapa deles.
     */
    internal fun <T> withConnection(block: (Connection) -> T): T = synchronized(lock) {
        DriverManager.getConnection(DB_URL).use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout = 5000")
                // Item 21: FK ligada em TODA conexão aberta. Sem isso, o
                // `REFERENCES usuarios(id)` da tabela de registros (e da
                // `conexoes_microsoft`) não tem efeito — o SQLite aceita
                // a FK na criação, mas só a impõe com o pragma ligado.
                // É por conexão (não persiste), então vai aqui, junto do
                // busy_timeout — nenhuma conexão do app escapa dele.
                st.execute("PRAGMA foreign_keys = ON")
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

            // Migrações da tabela de registros (item 21): criam o esquema
            // final num banco novo e migram um banco antigo em ordem.
            migrar(conn)
        }
    }

    /**
     * Item 31 — ping do banco para o `GET /health`: `SELECT 1` numa
     * conexão nova. Devolve false (nunca lança) quando o banco não
     * responde — arquivo corrompido, diretório sem escrita, volume
     * desmontado — e o /health responde 503 sem vazar o motivo. Rápido
     * (~1 ms, SQLite local) e sem autenticação, como o healthcheck pede.
     * A variante com URL existe para o teste apontar para um arquivo
     * corrompido sem tocar no `DB_URL` do app.
     */
    fun ping(): Boolean = pingBanco(DB_URL)

    fun pingBanco(url: String): Boolean {
        return try {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT 1").use { rs -> rs.next() }
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Versão atual do esquema (a última migração desta fase). */
    const val VERSAO_ESQUEMA_ATUAL = 4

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

    data class ConexaoMicrosoft(
        val usuarioId: Long,
        val microsoftUserId: String,
        val emailMicrosoft: String,
        val refreshTokenCriptografado: String,
        val accessTokenExpiraEm: Long,
        val criadoEm: Long,
        val atualizadoEm: Long
    )

    /** Uma página da listagem com o total filtrado (item 22). */
    @Serializable
    data class PaginaRegistros(
        val registros: List<RegistroVenda>,
        val total: Long,
        val page: Int,
        val limit: Int
    )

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
     * Uma linha válida da análise, com o número da linha no arquivo —
     * sem ele, uma duplicata descoberta só no INSERT (corrida) não
     * poderia virar erro da linha certa (item 19).
     */
    data class LinhaValida(val linha: Int, val input: RegistroInput)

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
        val validos: List<LinhaValida>,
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

}
