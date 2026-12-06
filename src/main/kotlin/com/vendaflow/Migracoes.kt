package com.vendaflow

import java.sql.Connection

/**
 * Migracoes do esquema do SQLite (item 21) — `PRAGMA user_version`.
 *
 * Extraido de Database.kt (item 39 da auditoria): as migracoes sao
 * funcoes de extensao de [Database] no mesmo pacote, entao os call
 * sites (`Database.migrar`, `Database.lerVersaoEsquema`, inclusive os
 * testes) nao mudam. Os helpers sao `private` neste arquivo — so o
 * [Database.migrar] e o [Database.lerVersaoEsquema] sao publicos.
 */

// ------------------------------------------------------------------
// Migrações do esquema (item 21) — `PRAGMA user_version`.
//
// As migrações são numeradas e aplicadas em ordem na abertura do
// banco; a versão é gravada ao final de cada migração. Um banco novo
// já nasce no esquema final (versão atual). Um banco antigo (versão
// 0, sem `user_version` gravado — todos os bancos antes desta fase)
// passa por todas as migrações, em ordem.
//
// - v1 (item 15): dinheiro em centavos — coluna nova
//   `valor_centavos INTEGER`, backfill com a regra de [Dinheiro] e
//   remoção da coluna antiga `valor REAL` (`DROP COLUMN`, suportado
//   pelo SQLite 3.35+; o driver é o 3.54).
// - v2 (item 19): índice único `registros(usuario_id, lower(email))`
//   — duplicatas legadas vão para `registros_orfaos` antes (nada é
//   apagado).
// - v3 (item 20): `usuario_id NOT NULL` + FK para `usuarios(id)` —
//   a tabela é reconstruída e as linhas com `usuario_id` NULL vão
//   para `registros_orfaos` (nada é apagado).
// - v4 (itens 26 e 27, fase 4): índices `(usuario_id, created_at)`
//   e `(usuario_id, status)`; colunas normalizadas
//   `nome_normalizado` / `email_normalizado` (sem acento, minúsculas
//   — ver [Normalizacao]) com backfill; o índice único de e-mail
//   passa de `(usuario_id, lower(email))` para
//   `(usuario_id, email_normalizado)` — o `lower()` do SQLite é
//   ASCII e não pegava `JOÃO@x` vs `joão@x`. Duplicatas que só
//   aparecem após a normalização vão para `registros_orfaos`
//   (nada é apagado).
// ------------------------------------------------------------------

/** Versão atual do esquema (a última migração desta fase). */
const val VERSAO_ESQUEMA_ATUAL = 4

/** Lê a versão do esquema gravada no banco (`PRAGMA user_version`). */
fun Database.lerVersaoEsquema(conn: Connection): Int =
    conn.createStatement().use { st ->
        st.executeQuery("PRAGMA user_version").use { rs ->
            rs.next()
            rs.getInt(1)
        }
    }

private fun Database.gravarVersaoEsquema(conn: Connection, versao: Int) {
    conn.createStatement().use { st ->
        // Fora de transação: o `user_version` vive no cabeçalho do
        // arquivo e só persiste quando é escrito fora de transação
        // (dentro dela, a escrita pode se perder no rollback).
        st.execute("PRAGMA user_version = $versao")
    }
}

private fun Database.tabelaExiste(conn: Connection, nome: String): Boolean =
    conn.createStatement().use { st ->
        st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$nome'"
        ).use { rs -> rs.next() }
    }

private fun Database.colunaExiste(conn: Connection, tabela: String, coluna: String): Boolean =
    conn.createStatement().use { st ->
        st.executeQuery("PRAGMA table_info($tabela)").use { rs ->
            var achou = false
            while (rs.next()) {
                if (rs.getString("name") == coluna) achou = true
            }
            achou
        }
    }

/**
 * Aplica as migrações pendentes na [conn] (o `foreign_keys` já vem
 * ligado de [withConnection]; quem chama com uma conexão própria
 * precisa ligá-lo antes). Pública para os testes poderem migrar um
 * banco antigo construído à mão num arquivo temporário.
 */
fun Database.migrar(conn: Connection) {
    conn.createStatement().use { st -> st.execute("PRAGMA foreign_keys = ON") }
    if (!tabelaExiste(conn, "registros")) {
        criarEsquemaFinalRegistros(conn)
        gravarVersaoEsquema(conn, VERSAO_ESQUEMA_ATUAL)
        return
    }
    val versao = lerVersaoEsquema(conn)
    if (versao < 1) {
        migrarParaV1Centavos(conn)
        gravarVersaoEsquema(conn, 1)
    }
    if (versao < 2) {
        migrarParaV2EmailUnico(conn)
        gravarVersaoEsquema(conn, 2)
    }
    if (versao < 3) {
        migrarParaV3UsuarioIdNotNull(conn)
        gravarVersaoEsquema(conn, 3)
    }
    if (versao < 4) {
        migrarParaV4IndicesENormalizacao(conn)
        gravarVersaoEsquema(conn, 4)
    }
}

/**
 * Índices da tabela de registros (recriados após a reconstrução da v3).
 *
 * Existentes antes da fase 4: `idx_registros_status` (status),
 * `idx_registros_created_at` (created_at) e `idx_registros_usuario`
 * (usuario_id) — nenhum duplicado aqui. O índice único de e-mail
 * NÃO é criado aqui: ele depende das colunas normalizadas (v4) e
 * vive em [criarIndiceUnicoEmail], chamado pelo esquema final (banco
 * novo) e pela migração v4 (banco antigo).
 *
 * Item 26: `(usuario_id, created_at)` serve à listagem
 * (`WHERE usuario_id = ? ORDER BY created_at DESC, id DESC`) e
 * `(usuario_id, status)` serve ao resumo
 * (`WHERE usuario_id = ? GROUP BY status`) — as consultas filtram
 * por usuário + ordenam/agrupam por data e por status. Os índices
 * antigos de uma coluna só (`status`, `created_at`, `usuario_id`)
 * são mantidos: outras consultas e o planejador ainda podem usá-los,
 * e removê-los seria outra mudança sem medição.
 */
private fun Database.criarIndicesRegistros(conn: Connection) {
    conn.createStatement().use { st ->
        st.execute("CREATE INDEX IF NOT EXISTS idx_registros_status ON registros(status)")
        st.execute("CREATE INDEX IF NOT EXISTS idx_registros_created_at ON registros(created_at)")
        st.execute("CREATE INDEX IF NOT EXISTS idx_registros_usuario ON registros(usuario_id)")
        st.execute(
            "CREATE INDEX IF NOT EXISTS idx_registros_usuario_created_at " +
                "ON registros(usuario_id, created_at)"
        )
        st.execute(
            "CREATE INDEX IF NOT EXISTS idx_registros_usuario_status " +
                "ON registros(usuario_id, status)"
        )
    }
}

/**
 * Índice único de e-mail por usuário (itens 19 e 27): sobre a
 * coluna NORMALIZADA, não sobre `lower(email)` — o `lower()` do
 * SQLite é ASCII e `JOÃO@x` vs `joão@x` passavam os dois. O nome do
 * índice é o mesmo da v2 (`idx_registros_email_unico`): a migração
 * v4 derruba o antigo e cria este no lugar.
 */
private fun Database.criarIndiceUnicoEmail(conn: Connection) {
    conn.createStatement().use { st ->
        st.execute(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_registros_email_unico " +
                "ON registros(usuario_id, email_normalizado)"
        )
    }
}

/**
 * Esquema final das tabelas de registros, para um banco novo: valor
 * em centavos, `usuario_id NOT NULL` com FK, o índice único de
 * e-mail sobre a coluna normalizada e os índices da v4 — as quatro
 * migrações já aplicadas na criação.
 */
private fun Database.criarEsquemaFinalRegistros(conn: Connection) {
    conn.createStatement().use { st ->
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS registros (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                nome TEXT NOT NULL,
                email TEXT NOT NULL,
                telefone TEXT NOT NULL,
                valor_centavos INTEGER NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                usuario_id INTEGER NOT NULL REFERENCES usuarios(id),
                nome_normalizado TEXT NOT NULL DEFAULT '',
                email_normalizado TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
    }
    criarTabelaOrfaos(conn)
    criarIndicesRegistros(conn)
    criarIndiceUnicoEmail(conn)
}

/**
 * Tabela dos registros preservados (item 20): linhas que saíram da
 * tabela principal na migração sem serem apagadas — as com
 * `usuario_id` NULL (sem dono, invisíveis para todo mundo) e as
 * duplicatas de e-mail legadas (v2, quando o índice único foi
 * criado). Mesmo esquema da principal, mais o `motivo` da saída e a
 * data da movimentação — ficam aqui para inspeção e re-atribuição
 * futura (a re-atribuição é trabalho futuro, fora desta fase).
 */
private fun Database.criarTabelaOrfaos(conn: Connection) {
    conn.createStatement().use { st ->
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS registros_orfaos (
                id INTEGER PRIMARY KEY,
                nome TEXT NOT NULL,
                email TEXT NOT NULL,
                telefone TEXT NOT NULL,
                valor_centavos INTEGER NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                usuario_id INTEGER,
                motivo TEXT NOT NULL,
                movido_em INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }
}

/**
 * v1 — dinheiro em centavos (item 15): cria `valor_centavos`, faz o
 * backfill linha a linha com a regra de [Dinheiro.paraCentavos]
 * (meio para cima sobre o decimal que o `REAL` representa) e remove
 * a coluna antiga `valor`. O backfill é em Kotlin, não em SQL, para
 * a regra ser UMA só: o `ROUND(valor * 100)` do SQLite arredonda
 * sobre o double binário (`2.675` → 267), e a regra documentada é
 * sobre o decimal (`2.675` → 268).
 */
private fun Database.migrarParaV1Centavos(conn: Connection) {
    if (!colunaExiste(conn, "registros", "valor")) return // já migrado
    if (!colunaExiste(conn, "registros", "valor_centavos")) {
        conn.createStatement().use { st ->
            st.execute("ALTER TABLE registros ADD COLUMN valor_centavos INTEGER NOT NULL DEFAULT 0")
        }
    }
    val idsEValores = mutableListOf<Pair<Long, Double>>()
    conn.createStatement().use { st ->
        st.executeQuery("SELECT id, valor FROM registros").use { rs ->
            while (rs.next()) idsEValores.add(rs.getLong("id") to rs.getDouble("valor"))
        }
    }
    conn.prepareStatement("UPDATE registros SET valor_centavos = ? WHERE id = ?").use { ps ->
        for ((id, valor) in idsEValores) {
            ps.setLong(1, Dinheiro.paraCentavos(valor))
            ps.setLong(2, id)
            ps.executeUpdate()
        }
    }
    conn.createStatement().use { st ->
        st.execute("ALTER TABLE registros DROP COLUMN valor")
    }
}

/**
 * v2 — e-mail único por usuário (item 19): move as duplicatas
 * legadas (mesmo `usuario_id` + `lower(email)`, mantendo o menor id)
 * para `registros_orfaos` e cria os índices. O índice único em si
 * só é criado na v4, sobre a coluna normalizada — ver
 * [migrarParaV4IndicesENormalizacao]: o `lower()` do SQLite é
 * ASCII e `JOÃO@x` vs `joão@x` não seriam pegos por ele (item 27).
 * A dedução por `lower()` aqui continua valendo como primeira
 * passada; a v4 refaz a dedução pela forma normalizada, que é um
 * superconjunto dela.
 */
private fun Database.migrarParaV2EmailUnico(conn: Connection) {
    criarTabelaOrfaos(conn)
    val agora = System.currentTimeMillis()
    conn.createStatement().use { st ->
        st.execute(
            """
            INSERT INTO registros_orfaos
                (id, nome, email, telefone, valor_centavos, status, created_at, usuario_id, motivo, movido_em)
            SELECT id, nome, email, telefone, valor_centavos, status, created_at, usuario_id,
                'e-mail duplicado', $agora
            FROM registros r
            WHERE r.id NOT IN (
                SELECT MIN(id) FROM registros GROUP BY usuario_id, lower(email)
            )
            """.trimIndent()
        )
        st.execute(
            """
            DELETE FROM registros
            WHERE id NOT IN (
                SELECT MIN(id) FROM registros GROUP BY usuario_id, lower(email)
            )
            """.trimIndent()
        )
    }
    criarIndicesRegistros(conn)
}

/**
 * v3 — `usuario_id NOT NULL` + FK (item 20): as linhas com
 * `usuario_id` NULL vão para `registros_orfaos` (sem apagar nada) e
 * a tabela é reconstruída com `NOT NULL` + `REFERENCES usuarios(id)`.
 * Bancos muito antigos, sem a coluna `usuario_id`, ganham a coluna
 * primeiro — todas as linhas são NULL neles e viram órfãs (não
 * havia dono antes do login existir).
 */
private fun Database.migrarParaV3UsuarioIdNotNull(conn: Connection) {
    criarTabelaOrfaos(conn)
    if (!colunaExiste(conn, "registros", "usuario_id")) {
        conn.createStatement().use { st ->
            st.execute("ALTER TABLE registros ADD COLUMN usuario_id INTEGER")
        }
    }
    val agora = System.currentTimeMillis()
    conn.createStatement().use { st ->
        st.execute(
            """
            INSERT INTO registros_orfaos
                (id, nome, email, telefone, valor_centavos, status, created_at, usuario_id, motivo, movido_em)
            SELECT id, nome, email, telefone, valor_centavos, status, created_at, usuario_id,
                'usuario_id NULL', $agora
            FROM registros WHERE usuario_id IS NULL
            """.trimIndent()
        )
        st.execute("DELETE FROM registros WHERE usuario_id IS NULL")
    }
    // Já está NOT NULL (banco criado no esquema final)? Nada a fazer.
    val notNull = conn.createStatement().use { st ->
        st.executeQuery("PRAGMA table_info(registros)").use { rs ->
            var resultado = false
            while (rs.next()) {
                if (rs.getString("name") == "usuario_id") resultado = rs.getInt("notnull") == 1
            }
            resultado
        }
    }
    if (notNull) return
    // Reconstrução (o SQLite não altera NOT NULL/FK de coluna
    // existente): copia só as linhas com dono, derruba a tabela
    // antiga e renomeia — os índices (incluindo o único da v2) são
    // recriados depois, porque morrem junto com a tabela antiga.
    conn.createStatement().use { st ->
        st.execute(
            """
            CREATE TABLE registros_nova (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                nome TEXT NOT NULL,
                email TEXT NOT NULL,
                telefone TEXT NOT NULL,
                valor_centavos INTEGER NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                usuario_id INTEGER NOT NULL REFERENCES usuarios(id)
            )
            """.trimIndent()
        )
        st.execute(
            """
            INSERT INTO registros_nova
                (id, nome, email, telefone, valor_centavos, status, created_at, usuario_id)
            SELECT id, nome, email, telefone, valor_centavos, status, created_at, usuario_id
            FROM registros
            """.trimIndent()
        )
        st.execute("DROP TABLE registros")
        st.execute("ALTER TABLE registros_nova RENAME TO registros")
    }
    criarIndicesRegistros(conn)
}

/**
 * v4 — índices e normalização sem acento (itens 26 e 27):
 *
 * 1. Cria as colunas `nome_normalizado` / `email_normalizado` e faz
 *    o backfill linha a linha com [Normalizacao.normalizar] (a mesma
 *    função dos INSERTs/UPDATEs e da busca — uma regra só).
 * 2. Move para `registros_orfaos` as duplicatas que SÓ aparecem
 *    após a normalização (mesmo `usuario_id` + `email_normalizado`,
 *    mantendo o menor id) — ex.: `JOÃO@x` e `joão@x`, que o índice
 *    antigo (`lower(email)`, ASCII) aceitava os dois. Sem mover
 *    antes, o `CREATE UNIQUE INDEX` falharia e a abertura do banco
 *    quebraria. Nada é apagado: o motivo guardado é
 *    `'e-mail duplicado após normalização'`.
 * 3. Derruba o índice único antigo `(usuario_id, lower(email))` e
 *    cria o novo `(usuario_id, email_normalizado)` — mesmo nome de
 *    índice, mesma semântica ("um e-mail por usuário"), agora com
 *    acento. A troca é a decisão do item 27: o banco volta a ser a
 *    autoridade da unicidade, sem a brecha ASCII.
 * 4. Cria os índices `(usuario_id, created_at)` e
 *    `(usuario_id, status)` (item 26).
 *
 * Ordem importa: o backfill vem antes da dedução (a dedução lê a
 * coluna normalizada) e a dedução vem antes do índice único.
 */
private fun Database.migrarParaV4IndicesENormalizacao(conn: Connection) {
    criarTabelaOrfaos(conn)
    if (!colunaExiste(conn, "registros", "nome_normalizado")) {
        conn.createStatement().use { st ->
            st.execute("ALTER TABLE registros ADD COLUMN nome_normalizado TEXT NOT NULL DEFAULT ''")
        }
    }
    if (!colunaExiste(conn, "registros", "email_normalizado")) {
        conn.createStatement().use { st ->
            st.execute("ALTER TABLE registros ADD COLUMN email_normalizado TEXT NOT NULL DEFAULT ''")
        }
    }
    // Backfill com a mesma regra dos INSERTs/UPDATEs.
    val idsENomes = mutableListOf<Triple<Long, String, String>>()
    conn.createStatement().use { st ->
        st.executeQuery("SELECT id, nome, email FROM registros").use { rs ->
            while (rs.next()) {
                idsENomes.add(Triple(rs.getLong("id"), rs.getString("nome"), rs.getString("email")))
            }
        }
    }
    conn.prepareStatement(
        "UPDATE registros SET nome_normalizado = ?, email_normalizado = ? WHERE id = ?"
    ).use { ps ->
        for ((id, nome, email) in idsENomes) {
            ps.setString(1, Normalizacao.normalizar(nome))
            ps.setString(2, Normalizacao.normalizar(email))
            ps.setLong(3, id)
            ps.executeUpdate()
        }
    }
    // Duplicatas que só a normalização revela (menor id fica).
    val agora = System.currentTimeMillis()
    conn.createStatement().use { st ->
        st.execute(
            """
            INSERT INTO registros_orfaos
                (id, nome, email, telefone, valor_centavos, status, created_at, usuario_id, motivo, movido_em)
            SELECT id, nome, email, telefone, valor_centavos, status, created_at, usuario_id,
                'e-mail duplicado após normalização', $agora
            FROM registros r
            WHERE r.id NOT IN (
                SELECT MIN(id) FROM registros GROUP BY usuario_id, email_normalizado
            )
            """.trimIndent()
        )
        st.execute(
            """
            DELETE FROM registros
            WHERE id NOT IN (
                SELECT MIN(id) FROM registros GROUP BY usuario_id, email_normalizado
            )
            """.trimIndent()
        )
        st.execute("DROP INDEX IF EXISTS idx_registros_email_unico")
    }
    criarIndicesRegistros(conn)
    criarIndiceUnicoEmail(conn)
}
