package com.vendaflow

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/**
 * Rate limit das rotas de autenticacao e do inicio do OAuth
 * (extraido de Application.kt, item 39 da auditoria).
 *
 * Dois buckets por tentativa no /api/auth: um por IP+e-mail
 * (10/15 min) e um agregado so por IP (200/15 min). O inicio do
 * OAuth (GET /api/auth/google e /api/auth/apple) so tem o bucket
 * por IP (200/15 min). Ver [ipClienteDoCabecalho] para a ordem
 * dos cabecalhos de IP.
 */

/**
 * IP do cliente para o rate limit (item 10 [C]).
 *
 * A documentação do Railway (Central Station) diz que o edge público
 * SOBRESCREVE `X-Real-IP`, `X-Forwarded-For`, `X-Forwarded-Proto` e
 * `X-Forwarded-Host` em toda requisição — cópias enviadas pelo cliente
 * são substituídas, não acrescentadas — e recomenda `X-Real-IP` para o
 * endereço do cliente. O `X-Forwarded-For` não tem número garantido de
 * saltos: num exemplo capturado ele tinha 2 entradas, a primeira o
 * cliente e a segunda um IP da infra do Railway. O código antigo pegava
 * o ÚLTIMO da lista — ou seja, um IP da infra do Railway, o mesmo para
 * muitos usuários atrás do mesmo PoP (o rate limit por IP ficava inútil
 * e um usuário podia derrubar o bucket dos outros).
 *
 * Ordem agora: `X-Real-IP` (o que o Railway recomenda) → PRIMEIRO do
 * `X-Forwarded-For` → IP da conexão direta.
 *
 * Limite de confiança: quem alcança a porta pela rede privada
 * (`*.railway.internal`) desvia do edge e pode forjar os cabeçalhos — a
 * fronteira de confiança é o ambiente (só serviços confiáveis no mesmo
 * projeto/ambiente). Este projeto não tem TCP proxy nem outro serviço no
 * ambiente.
 */
fun ipClienteDoCabecalho(xRealIp: String?, xForwardedFor: String?, remoteHost: String): String {
    val real = xRealIp?.trim()?.takeIf { it.isNotEmpty() }
    if (real != null) return real
    val primeiroXff = xForwardedFor?.split(",")?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
    if (primeiroXff != null) return primeiroXff
    return remoteHost
}

/**
 * Rate limit de /api/auth.
 *
 * Dois buckets por tentativa: um por IP+e-mail (10/15 min) e um agregado
 * só por IP (200/15 min). Só o primeiro não basta: um IP poderia fazer
 * 10 tentativas por e-mail vezes e-mails ilimitados. 200 tentativas por
 * IP em 15 min está muito acima de qualquer uso legítimo.
 */
const val RATE_LIMIT_POR_IP_EMAIL = 10
const val RATE_LIMIT_POR_IP = 200
const val RATE_LIMIT_JANELA_MS = 15L * 60 * 1000

/**
 * Rate limit de GET /api/auth/google e /api/auth/apple (item 6): só por
 * IP (não há e-mail antes do login), 200/15 min — o mesmo teto agregado
 * do login. Cada chamada cria um state em memória; sem o limite, um
 * atacante encheria o mapa de states (o teto de [OAuthState.MAX_ESTADOS]
 * é a segunda defesa). 200/15 min, e não 10: o início do fluxo é um
 * clique do usuário, barato, e o teto baixo trancaria usuários legítimos
 * atrás de CGNAT; o objetivo aqui é limitar a criação de states, não
 * punir cliques.
 */
internal suspend fun ApplicationCall.limitarOAuthInicio(): Boolean {
    val ip = ipClienteDoCabecalho(
        request.headers["X-Real-IP"],
        request.headers["X-Forwarded-For"],
        request.local.remoteHost
    )
    if (!RateLimit.tentar("oauth:$ip", RATE_LIMIT_POR_IP, RATE_LIMIT_JANELA_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Tente novamente em alguns minutos.")
        )
        return false
    }
    return true
}

internal suspend fun ApplicationCall.limitarAuth(email: String): Boolean {
    val ip = ipClienteDoCabecalho(
        request.headers["X-Real-IP"],
        request.headers["X-Forwarded-For"],
        request.local.remoteHost
    )
    if (!RateLimit.tentar("ip:$ip", RATE_LIMIT_POR_IP, RATE_LIMIT_JANELA_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Tente novamente em alguns minutos.")
        )
        return false
    }
    val chave = "$ip|${email.lowercase()}"
    if (!RateLimit.tentar(chave, RATE_LIMIT_POR_IP_EMAIL, RATE_LIMIT_JANELA_MS)) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas tentativas. Tente novamente em alguns minutos.")
        )
        return false
    }
    return true
}
