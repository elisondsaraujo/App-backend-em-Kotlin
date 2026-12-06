package com.vendaflow

/**
 * Escapa uma célula do CSV exportado por GET /api/exportar-csv.
 * O formato é o mesmo de antes: ponto e vírgula como separador, célula
 * sempre entre aspas duplas e aspas internas duplicadas.
 */
object CsvUtils {
    fun cell(value: String): String = "\"${value.replace("\"", "\"\"")}\""

    /** Candidatos a delimitador na detecção automática. */
    private val DELIMITADORES_CANDIDATOS = listOf(',', ';', '\t', '|')

    /**
     * Detecta o delimitador do CSV (como csvtotable.com): conta as
     * ocorrências de cada candidato FORA de aspas nas primeiras 10 linhas
     * não vazias. Vence o candidato com mais ocorrências, desde que apareça
     * em pelo menos 2 linhas; em empate ou sem delimitador claro, cai para
     * `;` (o formato da exportação do app). Um delimitador dentro de uma
     * célula entre aspas não conta — por isso um `;` dentro de um nome entre
     * aspas não vence uma vírgula real, e vice-versa. Arquivo de uma coluna
     * só (sem delimitador) cai em `;` e a importação falha depois por falta
     * de colunas obrigatórias.
     */
    fun detectarDelimitador(texto: String): Char {
        var s = texto
        if (s.startsWith("\uFEFF")) s = s.substring(1)
        val totais = mutableMapOf<Char, Int>()
        val linhasCom = mutableMapOf<Char, Int>()
        for (c in DELIMITADORES_CANDIDATOS) {
            totais[c] = 0
            linhasCom[c] = 0
        }
        var entreAspas = false
        var linhaAtual = mutableMapOf<Char, Int>()
        var linhaTemConteudo = false
        var linhasLidas = 0
        fun fecharLinha() {
            for ((c, n) in linhaAtual) {
                if (n > 0) {
                    totais[c] = totais.getValue(c) + n
                    linhasCom[c] = linhasCom.getValue(c) + 1
                }
            }
            linhaAtual = mutableMapOf()
        }
        var i = 0
        while (i < s.length && linhasLidas < 10) {
            val c = s[i]
            when {
                entreAspas -> {
                    if (c == '"') {
                        if (i + 1 < s.length && s[i + 1] == '"') i += 2
                        else {
                            entreAspas = false
                            i++
                        }
                    } else i++
                }
                c == '"' -> {
                    entreAspas = true
                    linhaTemConteudo = true
                    i++
                }
                c == '\r' || c == '\n' -> {
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                    if (linhaTemConteudo) {
                        fecharLinha()
                        linhasLidas++
                    }
                    linhaTemConteudo = false
                    i++
                }
                c in DELIMITADORES_CANDIDATOS -> {
                    linhaAtual[c] = (linhaAtual[c] ?: 0) + 1
                    linhaTemConteudo = true
                    i++
                }
                else -> {
                    if (!c.isWhitespace()) linhaTemConteudo = true
                    i++
                }
            }
        }
        // Última linha sem quebra de linha no final (só se ainda couber na amostra).
        if (linhaTemConteudo && linhasLidas < 10) fecharLinha()
        val elegiveis = DELIMITADORES_CANDIDATOS.filter { (linhasCom[it] ?: 0) >= 2 }
        if (elegiveis.isEmpty()) return ';'
        val max = elegiveis.maxOf { totais.getValue(it) }
        val vencedores = elegiveis.filter { totais.getValue(it) == max }
        return if (vencedores.size == 1) vencedores[0] else ';'
    }

    /**
     * Parser do formato exato da exportação (o mesmo que o Excel abre e
     * salva): separador `;` por padrão (ou o [delimitador] detectado),
     * células entre aspas duplas com aspas internas duplicadas (`""` → `"`),
     * quebras `\r\n` ou `\n` (inclusive dentro de células entre aspas) e BOM
     * UTF-8 opcional no início.
     *
     * Não é um `split(";")`: o delimitador, aspas e quebras de linha dentro
     * de uma célula entre aspas fazem parte do valor. Células sem aspas
     * também são aceitas. Linhas totalmente vazias são ignoradas. Uma aspa
     * de fechamento sem par é tratada com tolerância (o resto da linha vira
     * o valor).
     */
    fun parse(texto: String, delimitador: Char = ';'): List<List<String>> {
        var s = texto
        if (s.startsWith("\uFEFF")) s = s.substring(1)
        val linhas = mutableListOf<List<String>>()
        var linha = mutableListOf<String>()
        val campo = StringBuilder()
        var entreAspas = false
        var campoTeveConteudo = false // distingue linha vazia de linha com 1 campo vazio
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                entreAspas -> {
                    if (c == '"') {
                        if (i + 1 < s.length && s[i + 1] == '"') {
                            campo.append('"')
                            i += 2
                        } else {
                            entreAspas = false
                            i++
                        }
                    } else {
                        campo.append(c)
                        i++
                    }
                }
                c == '"' && campo.isEmpty() -> {
                    // Aspa no início do campo abre a célula entre aspas.
                    entreAspas = true
                    campoTeveConteudo = true
                    i++
                }
                c == delimitador -> {
                    linha.add(campo.toString())
                    campo.clear()
                    campoTeveConteudo = false
                    i++
                }
                c == '\r' || c == '\n' -> {
                    // Fim da linha: o par \r\n conta como uma quebra só.
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                    linha.add(campo.toString())
                    campo.clear()
                    // Ignora linhas totalmente vazias (só a quebra de linha).
                    if (linha.size > 1 || linha[0].isNotEmpty() || campoTeveConteudo) {
                        linhas.add(linha)
                    }
                    linha = mutableListOf()
                    campoTeveConteudo = false
                    i++
                }
                else -> {
                    campo.append(c)
                    campoTeveConteudo = true
                    i++
                }
            }
        }
        // Última linha sem quebra de linha no final.
        if (campo.isNotEmpty() || campoTeveConteudo || linha.isNotEmpty()) {
            linha.add(campo.toString())
            linhas.add(linha)
        }
        return linhas
    }

    /** Decodifica os bytes como UTF-8 (com BOM opcional) e aplica [parse]. */
    fun parseBytes(bytes: ByteArray, delimitador: Char = ';'): List<List<String>> =
        parse(bytes.toString(Charsets.UTF_8), delimitador)

    /**
     * Converte um valor no formato da exportação ("1.234,56": ponto de
     * milhar e vírgula decimal) ou no formato simples ("1234.56").
     * Devolve null quando não é um número. "1.234" sem vírgula é lido como
     * 1,234 no formato simples — a ambiguidade é inerente aos dois formatos.
     */
    fun parseValor(texto: String): Double? {
        val t = texto.trim()
        if (t.isEmpty()) return null
        val normalizado = if (',' in t) t.replace(".", "").replace(",", ".") else t
        return normalizado.toDoubleOrNull()
    }
}
