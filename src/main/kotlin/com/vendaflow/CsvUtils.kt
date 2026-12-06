package com.vendaflow

/**
 * Escapa uma célula do CSV exportado por GET /api/exportar-csv.
 * O formato é o mesmo de antes: ponto e vírgula como separador, célula
 * sempre entre aspas duplas e aspas internas duplicadas — mais a
 * neutralização de fórmulas ([neutralizarFormula], item 12).
 */
object CsvUtils {
    fun cell(value: String): String = "\"${neutralizarFormula(value).replace("\"", "\"\"")}\""

    /**
     * Caracteres que fazem o Excel/LibreOffice interpretar a célula como
     * fórmula quando o CSV é aberto (item 12): `=` inicia a fórmula,
     * `+`/`-` são interpretados como fórmula implícita e `@` como função
     * legada do Excel.
     */
    private val INICIO_FORMULA = setOf('=', '+', '-', '@')

    /**
     * Neutraliza fórmulas no CSV exportado (item 12): valores que começam
     * com `=`, `+`, `-` ou `@` ganham um apóstrofo na frente — o Excel
     * mostra o valor como texto e não executa nada (é a convenção do
     * próprio Excel para "isto é texto"). Um telefone `+55 11 ...`
     * continua legível e volta intacto na reimportação (ver
     * [desfazerNeutralizacao]).
     *
     * O `.xlsx` NÃO precisa disso: o POI grava os valores como células de
     * texto tipadas (nunca como `<f>`), então o Excel não as avalia como
     * fórmula — confirmado pela leitura do [XlsxUtils.gerarPlanilha]
     * (só `setCellValue(String/Double/Date)`, nenhuma fórmula). A
     * exportação para o OneDrive usa o mesmo `.xlsx`, então também está
     * coberta.
     *
     * O apóstrofo é também o caractere de escape da importação: um valor
     * que já começa com apóstrofo ganha outro apóstrofo, para o
     * round-trip ser exato — sem isso, um nome como `'=2+5` perderia o
     * apóstrofo ao ser reimportado (a exportação de `=2+5` e a de `'=2+5`
     * seriam idênticas).
     */
    fun neutralizarFormula(valor: String): String {
        if (valor.isEmpty()) return valor
        val primeiro = valor[0]
        return if (primeiro in INICIO_FORMULA || primeiro == '\'') "'$valor" else valor
    }

    /**
     * Desfaz [neutralizarFormula] na importação (CSV e .xlsx — o
     * `celula()` de [Database.analisarLinhas] aplica nos dois formatos):
     * tira UM apóstrofo inicial quando o caractere seguinte é um início
     * de fórmula ou outro apóstrofo (o escape do escape). Valores sem o
     * prefixo não são tocados.
     *
     * Limite conhecido: um CSV feito à mão (não exportado pelo app) com
     * uma célula começando literalmente por `'` + fórmula perde o
     * apóstrofo na importação — a ambiguidade é inerente ao esquema de
     * apóstrofo único e o caso é raro (nomes/telefones não começam com
     * `'=...`).
     */
    fun desfazerNeutralizacao(valor: String): String {
        if (valor.length >= 2 && valor[0] == '\'' &&
            (valor[1] in INICIO_FORMULA || valor[1] == '\'')
        ) {
            return valor.substring(1)
        }
        return valor
    }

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
     * Converte um valor em texto para CENTAVOS (`Long`) — ou null quando
     * o formato não é aceito (item 16 da auditoria).
     *
     * Aceita:
     * - pt-BR: `1.234,56`, `1234,56`, `1234` (ponto de milhar em grupos
     *   de 3, vírgula decimal com 1 ou 2 casas);
     * - decimal simples com ponto: `1234.56`, `1234.5`, `1234`.
     *
     * RECUSA (formato ambíguo ou fora do padrão — erro de validação, não
     * conversão silenciosa):
     * - `1,234.56` (vírgula de milhar + ponto decimal — ambíguo com a
     *   leitura pt-BR, que daria `1234,56`);
     * - `1.234.56`, `1,234,56`, `12,34.56` (separadores misturados ou
     *   duplicados);
     * - `1.234` (3 casas após o ponto no formato simples — ambíguo com o
     *   milhar pt-BR `1.234` = 1234; antes era lido como 1,234);
     * - mais de 2 casas decimais (`1234,567`, `1234.567`), texto, vazio.
     *
     * O sinal `-` é aceito na sintaxe (o valor negativo é recusado
     * depois, pela validação, com "O valor não pode ser negativo.").
     * Números grandes demais para `Long` devolvem null.
     */
    private val VALOR_PT_BR = Regex("^(-)?(\\d{1,3}(\\.\\d{3})+|\\d+),(\\d{1,2})$")
    private val VALOR_SIMPLES = Regex("^(-)?\\d+(\\.\\d{1,2})?$")

    fun parseValor(texto: String): Long? {
        val t = texto.trim()
        if (t.isEmpty()) return null
        return try {
            if (',' in t) {
                val m = VALOR_PT_BR.matchEntire(t) ?: return null
                val inteiros = m.groupValues[2].replace(".", "").toLong()
                val fracao = m.groupValues[4].padEnd(2, '0').toLong()
                val centavos = Math.addExact(Math.multiplyExact(inteiros, 100L), fracao)
                if (m.groupValues[1] == "-") -centavos else centavos
            } else {
                val m = VALOR_SIMPLES.matchEntire(t) ?: return null
                val semSinal = t.removePrefix("-")
                val partes = semSinal.split(".")
                val inteiros = partes[0].toLong()
                val fracao = if (partes.size == 2) partes[1].padEnd(2, '0').toLong() else 0L
                val centavos = Math.addExact(Math.multiplyExact(inteiros, 100L), fracao)
                if (m.groupValues[1] == "-") -centavos else centavos
            }
        } catch (e: ArithmeticException) {
            null
        } catch (e: NumberFormatException) {
            null
        }
    }
}
