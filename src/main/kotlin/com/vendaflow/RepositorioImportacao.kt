package com.vendaflow

/**
 * Repositorio de importacao: analise, importacao e previa de CSV e
 * .xlsx (extraido de Database.kt, item 39 da auditoria). As funcoes
 * sao extensoes de [Database] no mesmo pacote — os call sites
 * (`Database.importarCsvBytes`, ..., inclusive os testes) nao mudam.
 */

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
 *   de outro jeito). A comparação usa a forma normalizada (sem caixa
 *   e sem acento — item 27), então `JOÃO@x` e `joão@x` são o mesmo
 *   e-mail aqui, como no índice único do banco. A análise é um atalho
 *   para o erro amigável; a autoridade é o índice único do banco
 *   (item 19) — se outro cadastro com o mesmo e-mail entrar entre a
 *   análise e o INSERT, o INSERT falha e a linha vira erro, sem
 *   abortar o lote (ver [importarAnalise]).
 * - Todas as linhas são validadas antes de inserir qualquer uma. Os
 *   registros pertencem ao [usuarioId], como na exportação.
 */
private fun Database.analisarCsvBytes(bytes: ByteArray, usuarioId: Long): Database.AnaliseCsv {
    val texto = bytes.toString(Charsets.UTF_8)
    val delimitador = CsvUtils.detectarDelimitador(texto)
    val linhas = CsvUtils.parse(texto, delimitador)
    if (linhas.isEmpty()) {
        throw Database.CsvImportInvalido(400, "O arquivo CSV está vazio.")
    }
    return analisarLinhas(linhas, usuarioId, delimitador, "csv")
}

private fun Database.analisarXlsxBytes(bytes: ByteArray, usuarioId: Long): Database.AnaliseCsv {
    val linhas = try {
        XlsxUtils.lerPlanilha(bytes)
    } catch (e: XlsxUtils.ArquivoXlsxGrandeDemais) {
        throw Database.CsvImportInvalido(413, "O arquivo é muito grande (máximo 2 MB).")
    } catch (e: XlsxUtils.LinhasXlsxDemais) {
        throw Database.CsvImportInvalido(
            413,
            "O arquivo tem mais de $MAX_IMPORT_LINHAS registros (máximo $MAX_IMPORT_LINHAS por importação)."
        )
    } catch (e: Exception) {
        throw Database.CsvImportInvalido(400, "O arquivo Excel não pôde ser lido.")
    }
    if (linhas.isEmpty()) {
        throw Database.CsvImportInvalido(400, "O arquivo Excel está vazio.")
    }
    return analisarLinhas(linhas, usuarioId, null, "xlsx")
}

/**
 * Validação por linha, compartilhada pelo CSV e pelo .xlsx: mapeia o
 * cabeçalho pelo nome da coluna e valida cada linha com as mesmas
 * regras do cadastro manual (ver o comentário de [analisarCsvBytes]
 * sobre o mapeamento, as duplicatas e a validação).
 */
private fun Database.analisarLinhas(
    linhas: List<List<String>>,
    usuarioId: Long,
    delimitador: Char?,
    formato: String
): Database.AnaliseCsv {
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
        throw Database.CsvImportInvalido(400, "Coluna obrigatória ausente: ${faltando.first}.")
    }

    val dados = linhas.drop(1)
    if (dados.isEmpty()) {
        throw Database.CsvImportInvalido(400, "O arquivo não tem registros para importar.")
    }
    if (dados.size > MAX_IMPORT_LINHAS) {
        throw Database.CsvImportInvalido(
            413,
            "O arquivo tem mais de $MAX_IMPORT_LINHAS registros (máximo $MAX_IMPORT_LINHAS por importação)."
        )
    }

    // E-mails que o usuário já tem, para não criar duplicata silenciosa.
    // Comparação pela forma NORMALIZADA (item 27): a prévia precisa
    // barrar `JOÃO@x` quando `joão@x` já existe, como o índice único.
    val emailsExistentes = withConnection { conn ->
        conn.prepareStatement("SELECT email_normalizado FROM registros WHERE usuario_id = ?").use { ps ->
            ps.setLong(1, usuarioId)
            ps.executeQuery().use { rs ->
                val set = mutableSetOf<String>()
                while (rs.next()) set.add(rs.getString(1))
                set
            }
        }
    }
    val emailsVistos = mutableSetOf<String>()

    val validos = mutableListOf<Database.LinhaValida>()
    val erros = mutableListOf<Database.ErroImportacaoCsv>()
    /**
     * Desfaz a neutralização de fórmulas da exportação (item 12): o
     * CSV exportado prefixa `'` em valores que começam com `=`, `+`,
     * `-` ou `@` — sem desfazer aqui, um telefone `+55...` importado
     * voltaria com o apóstrofo. Vale para CSV e .xlsx (o mesmo
     * `celula()` serve aos dois formatos).
     */
    fun celula(linha: List<String>, idx: Int): String =
        if (idx < linha.size) CsvUtils.desfazerNeutralizacao(linha[idx].trim()) else ""

    for ((i, linha) in dados.withIndex()) {
        val numeroLinha = i + 2 // a linha 1 é o cabeçalho
        val nome = celula(linha, idxNome!!)
        val email = celula(linha, idxEmail!!)
        val telefone = celula(linha, idxTelefone!!)
        val valorTexto = celula(linha, idxValor!!)
        val status = celula(linha, idxStatus!!)
        val valor = CsvUtils.parseValor(valorTexto)
        if (valor == null) {
            erros.add(Database.ErroImportacaoCsv(numeroLinha, "Valor inválido: \"$valorTexto\"."))
            continue
        }
        val input = RegistroInput(nome, email, telefone, valor, status)
        val erroValidacao = Validacao.validar(input)
        if (erroValidacao != null) {
            erros.add(Database.ErroImportacaoCsv(numeroLinha, erroValidacao))
            continue
        }
        val emailChave = Normalizacao.normalizar(email)
        if (emailChave in emailsExistentes || emailChave in emailsVistos) {
            erros.add(Database.ErroImportacaoCsv(numeroLinha, "E-mail já cadastrado: $email."))
            continue
        }
        emailsVistos.add(emailChave)
        validos.add(Database.LinhaValida(numeroLinha, input))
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
    return Database.AnaliseCsv(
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
fun Database.importarCsvBytes(bytes: ByteArray, usuarioId: Long): Database.ResultadoImportacaoCsv {
    val analise = analisarCsvBytes(bytes, usuarioId)
    return importarAnalise(analise, usuarioId)
}

fun Database.importarXlsxBytes(bytes: ByteArray, usuarioId: Long): Database.ResultadoImportacaoCsv {
    val analise = analisarXlsxBytes(bytes, usuarioId)
    return importarAnalise(analise, usuarioId)
}

/**
 * Insere as linhas válidas de uma análise numa única transação (item 19).
 * O INSERT é linha a linha dentro da transação: se o índice único
 * barrar uma linha (outro cadastro com o mesmo e-mail entrou entre a
 * análise e o INSERT — a corrida que a análise sozinha não cobre), a
 * linha vira erro e o resto do lote continua. Uma falha que não é de
 * duplicata desfaz a transação inteira, como antes. No SQLite, a
 * violação de constraint aborta só a instrução, não a transação.
 */
private fun Database.importarAnalise(analise: Database.AnaliseCsv, usuarioId: Long): Database.ResultadoImportacaoCsv {
    val validos = analise.validos
    val erros = analise.erros.toMutableList()
    var importados = 0
    // Só depois de validar tudo: insere os válidos numa única transação.
    if (validos.isNotEmpty()) {
        withConnection { conn ->
            val antigoAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                val sql = "INSERT INTO registros (nome, email, telefone, valor_centavos, status, created_at, usuario_id, nome_normalizado, email_normalizado) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                conn.prepareStatement(sql).use { ps ->
                    val agora = System.currentTimeMillis()
                    for ((numeroLinha, input) in validos) {
                        try {
                            ps.setString(1, input.nome.trim())
                            ps.setString(2, input.email.trim())
                            ps.setString(3, input.telefone.trim())
                            ps.setLong(4, input.valor)
                            ps.setString(5, input.status)
                            ps.setLong(6, agora)
                            ps.setLong(7, usuarioId)
                            ps.setString(8, Normalizacao.normalizar(input.nome))
                            ps.setString(9, Normalizacao.normalizar(input.email))
                            ps.executeUpdate()
                            importados++
                        } catch (e: java.sql.SQLException) {
                            if (ehViolacaoUnica(e)) {
                                erros.add(
                                    Database.ErroImportacaoCsv(
                                        numeroLinha,
                                        "E-mail já cadastrado: ${input.email.trim()}."
                                    )
                                )
                            } else throw e
                        }
                    }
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

    return Database.ResultadoImportacaoCsv(
        importados = importados,
        ignorados = erros.size,
        erros = erros.sortedBy { it.linha }.take(MAX_IMPORT_ERROS)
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
fun Database.preverImportacaoCsvBytes(bytes: ByteArray, usuarioId: Long): Database.PreviaImportacaoCsv {
    return previaDe(analisarCsvBytes(bytes, usuarioId))
}

fun Database.preverImportacaoXlsxBytes(
    bytes: ByteArray,
    usuarioId: Long,
    nomeArquivo: String = "",
    itemId: String = ""
): Database.PreviaImportacaoCsv {
    return previaDe(analisarXlsxBytes(bytes, usuarioId), nomeArquivo, itemId)
}

private fun Database.previaDe(
    analise: Database.AnaliseCsv,
    nomeArquivo: String = "",
    itemId: String = ""
): Database.PreviaImportacaoCsv {
    return Database.PreviaImportacaoCsv(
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
