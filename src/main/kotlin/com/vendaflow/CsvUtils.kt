package com.vendaflow

/**
 * Escapa uma célula do CSV exportado por GET /api/exportar-csv.
 * O formato é o mesmo de antes: ponto e vírgula como separador, célula
 * sempre entre aspas duplas e aspas internas duplicadas.
 */
object CsvUtils {
    fun cell(value: String): String = "\"${value.replace("\"", "\"\"")}\""
}
