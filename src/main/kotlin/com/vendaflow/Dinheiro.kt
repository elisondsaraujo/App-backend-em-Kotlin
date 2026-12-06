package com.vendaflow

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Dinheiro em centavos inteiros (item 15 da auditoria).
 *
 * O valor de um registro era `Double`/`REAL` — e `0.10 + 0.20` em binário
 * não é `0.30`. A partir desta fase o valor é guardado como `Long` de
 * centavos (`valor_centavos INTEGER`) e a API fala em centavos em todos
 * os campos de dinheiro (`RegistroInput.valor`, `RegistroVenda.valor`,
 * `StatusResumo.totalValor`, `ResumoDashboard.*`). O frontend formata
 * em pt-BR a partir dos centavos e o `.xlsx` continua gravando número —
 * o double mais próximo do valor exato em reais (`centavos / 100.0`).
 *
 * Regra de arredondamento (migração e qualquer conversão de reais para
 * centavos): o valor decimal que o `REAL` representa — isto é,
 * `Double.toString`, o decimal que o usuário digitou — vezes 100,
 * arredondado meio para cima (`HALF_UP`). Exemplos: `19.90` → 1990,
 * `0.10` → 10, `0.20` → 20, `1.234,56` → 123456, `999999.99` →
 * 99999999, `2.675` → 268 (o `2.675` binário é `2.67499999...`, mas o
 * decimal que ele representa é `2.675`, então meio para cima dá 268).
 * Valores negativos não existem no app (a validação recusa), então o
 * "meio para cima" não precisa distinguir sinal.
 */
object Dinheiro {
    /** Centavos em um real. */
    const val CENTAVOS_POR_REAL = 100L

    /**
     * Teto de valor em centavos: R$ 1.000.000.000, o mesmo teto antigo
     * em reais (ver [Validacao]).
     */
    const val MAX_CENTAVOS = 100_000_000_000L

    /** Reais (`Double`) para centavos, com a regra acima. */
    fun paraCentavos(valorReais: Double): Long =
        BigDecimal.valueOf(valorReais)
            .multiply(BigDecimal(CENTAVOS_POR_REAL))
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()

    /** Centavos para reais (`Double`, para o `.xlsx` e formatações). */
    fun paraReais(centavos: Long): Double = centavos / CENTAVOS_POR_REAL.toDouble()

    /**
     * Formata centavos em pt-BR sem símbolo — `"1234,56"`, o mesmo
     * formato da exportação CSV de antes (sem separador de milhar).
     * Feito com aritmética inteira, sem passar por `Double`.
     */
    fun formatarPtBr(centavos: Long): String {
        val sinal = if (centavos < 0) "-" else ""
        val abs = kotlin.math.abs(centavos)
        return "$sinal${abs / CENTAVOS_POR_REAL},${(abs % CENTAVOS_POR_REAL).toString().padStart(2, '0')}"
    }
}
