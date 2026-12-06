package com.vendaflow

import java.text.Normalizer
import java.util.Locale

/**
 * Normalização sem acento e sem caixa para a busca de registros
 * (item 27).
 *
 * O `lower()` do SQLite é ASCII: `LOWER('JOSÉ')` continua `'JOSÉ'`,
 * então buscar "JOSÉ" não achava "josé" e o índice único
 * `(usuario_id, lower(email))` não pegava `JOÃO@x` vs `joão@x`.
 * A normalização é feita do lado da aplicação, nas colunas
 * `nome_normalizado` / `email_normalizado` (preenchidas nos INSERTs e
 * UPDATEs e com backfill na migração v4) e no termo da busca — a
 * comparação no SQL passa a ser exata sobre texto já normalizado, sem
 * `LOWER()` e sem depender do comportamento do SQLite.
 *
 * Regra: minúsculas (Locale.ROOT, para o `I` turco não virar `ı`),
 * NFD + remoção dos diacríticos (acentos, cedilha, til, trema) e
 * transliteração das poucas letras que o NFD não decompõe
 * (`ß` → `ss`, `æ` → `ae`, `ø` → `o`, `ł` → `l`, `đ` → `d`).
 * Espaços e pontuação são mantidos — a busca é por substring.
 */
object Normalizacao {
    fun normalizar(texto: String): String {
        val minusculo = texto.trim().lowercase(Locale.ROOT)
        val transliterado = minusculo
            .replace("ß", "ss")
            .replace("æ", "ae")
            .replace("ø", "o")
            .replace("ł", "l")
            .replace("đ", "d")
        val decomposto = Normalizer.normalize(transliterado, Normalizer.Form.NFD)
        return decomposto.replace("\\p{M}".toRegex(), "")
    }
}
