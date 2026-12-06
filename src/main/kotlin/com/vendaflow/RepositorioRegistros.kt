package com.vendaflow

import java.sql.ResultSet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Repositorio de registros de vendas: listagem, CRUD, resumo e
 * exportacoes CSV/.xlsx (extraido de Database.kt, item 39 da
 * auditoria). As funcoes sao extensoes de [Database] no mesmo
 * pacote — os call sites (`Database.listar`, ..., inclusive os
 * testes) nao mudam.
 */

/** Escapa os curingas do LIKE (\) para busca literal — ver [listar]. */
private fun Database.escaparLike(termo: String): String =
    termo.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

private fun ResultSet.toRegistro() = RegistroVenda(
    id = getLong("id"),
    nome = getString("nome"),
    email = getString("email"),
    telefone = getString("telefone"),
    valor = getLong("valor_centavos"),
    status = getString("status"),
    createdAt = getLong("created_at")
)

/**
 * Lista SOMENTE os registros do usuário dono ([usuarioId]). Registros
 * antigos com usuario_id NULL não existem mais na tabela principal —
 * a migração v3 os moveu para `registros_orfaos` (ver [migrar]).
 */
fun Database.listar(
    query: String,
    status: String,
    sort: String,
    paginacao: Paginacao? = null,
    usuarioId: Long
): List<RegistroVenda> = withConnection { conn ->
    val (where, params) = filtroRegistros(query, status, usuarioId)
    val sql = StringBuilder("SELECT $COLS FROM registros $where")
    val todosParams = params.toMutableList()

    val orderClause = when (sort) {
        "maior-valor" -> "valor_centavos DESC, id DESC"
        "menor-valor" -> "valor_centavos ASC, id DESC"
        // Ordenação pela coluna normalizada (item 27): "José" ordena
        // sob J e não depois de Z (o `LOWER(nome)` do SQLite é ASCII
        // e a collation binária punha o acento no fim).
        "nome-az" -> "nome_normalizado ASC, id DESC"
        else -> "created_at DESC, id DESC"
    }
    sql.append(" ORDER BY $orderClause")

    if (paginacao != null) {
        sql.append(" LIMIT ? OFFSET ?")
        todosParams.add(paginacao.limit)
        todosParams.add(paginacao.offset)
    }

    conn.prepareStatement(sql.toString()).use { ps ->
        definirParams(ps, todosParams)
        ps.executeQuery().use { rs ->
            val list = mutableListOf<RegistroVenda>()
            while (rs.next()) {
                list.add(rs.toRegistro())
            }
            list
        }
    }
}

/**
 * Lista uma página COM o total (item 22): o total é contado com os
 * MESMOS filtros da consulta (busca e status), então o frontend
 * decide se há próxima página pelo total — sem a heurística antiga
 * ("veio cheio = tem mais", que errava quando a última página vinha
 * exatamente cheia). Mantém os parâmetros `page`/`limit` de antes.
 */
fun Database.listarPagina(
    query: String,
    status: String,
    sort: String,
    paginacao: Paginacao,
    usuarioId: Long
): Database.PaginaRegistros {
    val registros = listar(query, status, sort, paginacao, usuarioId)
    val total = contar(query, status, usuarioId)
    return Database.PaginaRegistros(registros, total, paginacao.page, paginacao.limit)
}

/** Quantos registros do usuário passam pelos filtros (item 22). */
fun Database.contar(query: String, status: String, usuarioId: Long): Long = withConnection { conn ->
    val (where, params) = filtroRegistros(query, status, usuarioId)
    conn.prepareStatement("SELECT COUNT(*) FROM registros $where").use { ps ->
        definirParams(ps, params)
        ps.executeQuery().use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }
}

/** O WHERE da listagem (e da contagem): mesmos filtros nos dois. */
private fun Database.filtroRegistros(query: String, status: String, usuarioId: Long): Pair<String, List<Any>> {
    val sql = StringBuilder("WHERE usuario_id = ?")
    val params = mutableListOf<Any>(usuarioId)

    if (query.isNotBlank()) {
        // Os curingas do LIKE (%, _) são escapados: sem isso, buscar
        // "100%" casaria com qualquer nome com "100" seguido de
        // qualquer coisa. O ESCAPE '\' vale para as três cláusulas.
        // A busca é sobre as colunas NORMALIZADAS (item 27): o termo
        // passa pela mesma [Normalizacao] dos INSERTs, então "JOSÉ",
        // "jose" e "JOSE" acham "José" — o `LOWER()` do SQLite é
        // ASCII e não abaixava o acento. O telefone não tem acento e
        // continua com `LOWER(telefone)`; o termo já vem minúsculo
        // da normalização.
        sql.append(" AND (nome_normalizado LIKE ? ESCAPE '\\' OR email_normalizado LIKE ? ESCAPE '\\' OR LOWER(telefone) LIKE ? ESCAPE '\\')")
        val pattern = "%${escaparLike(Normalizacao.normalizar(query.trim()))}%"
        params.add(pattern)
        params.add(pattern)
        params.add(pattern)
    }

    if (status.isNotBlank() && status != "Todos") {
        sql.append(" AND status = ?")
        params.add(status)
    }

    return sql.toString() to params
}

private fun Database.definirParams(ps: java.sql.PreparedStatement, params: List<Any>) {
    params.forEachIndexed { idx, value ->
        when (value) {
            is Int -> ps.setInt(idx + 1, value)
            is Long -> ps.setLong(idx + 1, value)
            else -> ps.setString(idx + 1, value.toString())
        }
    }
}

/**
 * Insere um registro do usuário. O e-mail duplicado (índice único da
 * v2, item 19) vira [EmailDuplicadoException] — a rota responde 409.
 * O banco é a autoridade: dois INSERTs concorrentes com o mesmo
 * e-mail não passam os dois, mesmo com a janela entre a análise e o
 * INSERT (a corrida some porque a checagem é o próprio índice).
 */
fun Database.inserir(input: RegistroInput, usuarioId: Long): RegistroVenda {
    try {
        return withConnection { conn ->
            val now = System.currentTimeMillis()
            val sql = "INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id, nome_normalizado, email_normalizado) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
            conn.prepareStatement(sql).use { ps ->
                ps.setString(1, input.nome.trim())
                ps.setString(2, input.email.trim())
                ps.setString(3, input.telefone.trim())
                ps.setLong(4, input.valor)
                ps.setString(5, input.status)
                ps.setLong(6, now)
                ps.setLong(7, usuarioId)
                ps.setString(8, Normalizacao.normalizar(input.nome))
                ps.setString(9, Normalizacao.normalizar(input.email))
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
    } catch (e: java.sql.SQLException) {
        if (ehViolacaoUnica(e)) throw Database.EmailDuplicadoException()
        throw e
    }
}

/** Como [inserir]: e-mail duplicado vira [EmailDuplicadoException] (409). */
fun Database.atualizar(id: Long, input: RegistroInput, usuarioId: Long): RegistroVenda? {
    try {
        return withConnection { conn ->
            val sql = "UPDATE registros SET nome = ?, email = ?, telefone = ?, valor_centavos = ?, status = ?, nome_normalizado = ?, email_normalizado = ? WHERE id = ? AND usuario_id = ?"
            val affected = conn.prepareStatement(sql).use { ps ->
                ps.setString(1, input.nome.trim())
                ps.setString(2, input.email.trim())
                ps.setString(3, input.telefone.trim())
                ps.setLong(4, input.valor)
                ps.setString(5, input.status)
                ps.setString(6, Normalizacao.normalizar(input.nome))
                ps.setString(7, Normalizacao.normalizar(input.email))
                ps.setLong(8, id)
                ps.setLong(9, usuarioId)
                ps.executeUpdate()
            }
            if (affected == 0) return@withConnection null

            conn.prepareStatement("SELECT $COLS FROM registros WHERE id = ? AND usuario_id = ?").use { ps ->
                ps.setLong(1, id)
                ps.setLong(2, usuarioId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else rs.toRegistro()
                }
            }
        }
    } catch (e: java.sql.SQLException) {
        if (ehViolacaoUnica(e)) throw Database.EmailDuplicadoException()
        throw e
    }
}

fun Database.excluir(id: Long, usuarioId: Long): Boolean = withConnection { conn ->
    conn.prepareStatement("DELETE FROM registros WHERE id = ? AND usuario_id = ?").use { ps ->
        ps.setLong(1, id)
        ps.setLong(2, usuarioId)
        ps.executeUpdate() > 0
    }
}

fun Database.obterResumo(usuarioId: Long): ResumoDashboard = withConnection { conn ->
    val statsMap = mutableMapOf<String, Pair<Int, Long>>()
    val groupSql = "SELECT status, COUNT(*) AS qtd, COALESCE(SUM(valor_centavos), 0) AS total FROM registros WHERE usuario_id = ? GROUP BY status"
    conn.prepareStatement(groupSql).use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeQuery().use { rs ->
            while (rs.next()) {
                statsMap[rs.getString("status")] = rs.getInt("qtd") to rs.getLong("total")
            }
        }
    }

    val porStatus = validStatuses.map { st ->
        val (qtd, total) = statsMap[st] ?: (0 to 0L)
        StatusResumo(status = st, quantidade = qtd, totalValor = total)
    }

    val concluida = porStatus.first { it.status == "Concluída" }
    val cancelada = porStatus.first { it.status == "Cancelada" }

    val totalRegistros = porStatus.sumOf { it.quantidade }
    // Faturamento BRUTO (item 18): soma de TODOS os status, incluindo
    // as Canceladas — é bruto mesmo. Soma exata em centavos (nada de
    // `0.10 + 0.20 = 0.30000000000000004`).
    val somaGeral = porStatus.sumOf { it.totalValor }
    // Ticket médio (item 17): EXCLUI as Canceladas — o backend é a
    // fonte da verdade e o frontend exibe este valor. Arredondado
    // para o centavo mais próximo (meio para cima).
    val qtdAtivos = totalRegistros - cancelada.quantidade
    val valorAtivos = somaGeral - cancelada.totalValor
    val ticketMedio = if (qtdAtivos > 0) (valorAtivos + qtdAtivos / 2) / qtdAtivos else 0L

    val recentes = mutableListOf<RegistroVenda>()
    val recentSql = "SELECT $COLS FROM registros WHERE usuario_id = ? ORDER BY created_at DESC, id DESC LIMIT 5"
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
        totalRegistros = totalRegistros,
        somaGeral = somaGeral,
        ticketMedio = ticketMedio,
        porStatus = porStatus,
        recentes = recentes
    )
}

fun Database.exportarCsvBytes(usuarioId: Long): ByteArray {
    val todos = listar(query = "", status = "Todos", sort = "recentes", usuarioId = usuarioId)
    val sdf = SimpleDateFormat("dd/MM/yyyy", Locale("pt", "BR"))

    val header = listOf("ID", "Nome", "E-mail", "Telefone", "Valor (R$)", "Status", "Data de Cadastro")
        .joinToString(";") { CsvUtils.cell(it) }

    val rows = todos.joinToString("\r\n") { r ->
        val valorFormatado = Dinheiro.formatarPtBr(r.valor)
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

/**
 * Exporta os registros do usuário para Excel (.xlsx) de verdade, com as
 * mesmas colunas da exportação CSV — ver [XlsxUtils.gerarPlanilha].
 */
fun Database.exportarXlsxBytes(usuarioId: Long): ByteArray {
    val todos = listar(query = "", status = "Todos", sort = "recentes", usuarioId = usuarioId)
    return XlsxUtils.gerarPlanilha(todos)
}
