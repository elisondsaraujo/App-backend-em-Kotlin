package com.vendaflow

/**
 * Paginação de GET /api/registros.
 *
 * Compatibilidade: os parâmetros são opcionais. Sem `page`/`limit`, o
 * comportamento é o de antes, limitado a [DEFAULT_LIMIT] registros por
 * página (antes não havia limite nenhum, então uma listagem antiga muito
 * grande agora vem em páginas — ver README).
 */
data class Paginacao(val page: Int, val limit: Int) {
    /**
     * Offset como Long: com Int, page=2147483647 e limit=200 estouravam
     * ((page - 1) * limit = -400) e o SQLite tratava o OFFSET negativo
     * como 0, devolvendo a primeira página. [listar] já aceita Long
     * (setLong).
     */
    val offset: Long get() = (page - 1).toLong() * limit

    companion object {
        const val DEFAULT_PAGE = 1
        const val DEFAULT_LIMIT = 100
        const val MAX_LIMIT = 200

        /**
         * Converte os query params brutos. Retorna (paginacao, null) quando
         * válido e (null, mensagemDeErro) quando inválido. Parâmetros
         * ausentes ou em branco usam os padrões.
         */
        fun parse(pageRaw: String?, limitRaw: String?): Pair<Paginacao?, String?> {
            val page = when {
                pageRaw.isNullOrBlank() -> DEFAULT_PAGE
                else -> pageRaw.trim().toIntOrNull()
                    ?: return null to "Página inválida. Use um valor maior ou igual a 1."
            }
            if (page < 1) return null to "Página inválida. Use um valor maior ou igual a 1."

            val limit = when {
                limitRaw.isNullOrBlank() -> DEFAULT_LIMIT
                else -> limitRaw.trim().toIntOrNull()
                    ?: return null to "Limite inválido. Use um valor entre 1 e 200."
            }
            if (limit < 1 || limit > MAX_LIMIT) {
                return null to "Limite inválido. Use um valor entre 1 e 200."
            }

            return Paginacao(page, limit) to null
        }
    }
}
