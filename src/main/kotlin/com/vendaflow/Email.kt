package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Envio do código de verificação por e-mail.
 *
 * Provedor implementado: Resend (https://resend.com), via HTTPS com o
 * executor HTTP unico (ver Http.kt) — nenhuma lib nova. Configuração por variáveis de
 * ambiente (ver README):
 * - RESEND_API_KEY (obrigatória para enviar de verdade)
 * - RESEND_FROM (opcional, ex.: "Vendi <contato@seudominio.com>")
 *
 * SMTP NÃO foi implementado: o projeto não tem javax.mail e a preferência
 * é não baixar libs novas. Se um dia houver SMTP, as envs seriam
 * SMTP_HOST/SMTP_PORT/SMTP_USER/SMTP_PASS/SMTP_FROM.
 *
 * Sem RESEND_API_KEY, o envio fica em MODO DEV: o código NÃO é
 * registrado no log (ver [avisoModoDev]) — nem com flag de teste: o
 * item 36 da auditoria (LGPD) exige que o código de verificação nunca
 * apareça em log, e o e-mail do usuário também não. Os testes locais
 * carimbam o código direto no banco (ver vendi-e2e.py) em vez de lê-lo
 * do log. O código NUNCA vai na resposta da API. Não use o modo dev em
 * produção.
 */
object EnvioEmail {
    sealed interface Resultado {
        data object Enviado : Resultado
        data object ModoDev : Resultado
        data class Falha(val motivo: String) : Resultado
    }

    fun configurado(): Boolean =
        !System.getenv("RESEND_API_KEY").isNullOrBlank()

    /**
     * Item 32 — o app está enviando com o remetente padrão
     * `onboarding@resend.dev`? A documentação do Resend diz que esse
     * remetente de teste só entrega para o e-mail da própria conta Resend
     * — qualquer outro destinatário recebe 403 ("You can only send
     * testing emails to your own email address"). A produção atual
     * funciona com ele porque o único usuário (o dono da conta Resend)
     * recebe os códigos no próprio e-mail — por isso isto é um AVISO na
     * inicialização, e não um fail-fast: travar a inicialização aqui
     * quebraria a configuração que hoje funciona. Para enviar a outros
     * e-mails, é preciso verificar um domínio no Resend e definir
     * `RESEND_FROM` com um endereço dele (ver README).
     */
    fun usaRemetentePadrao(): Boolean =
        configurado() && System.getenv("RESEND_FROM").isNullOrBlank()

    /** Aviso de inicialização quando [usaRemetentePadrao]. */
    fun avisoRemetentePadrao(): String =
        "AVISO: RESEND_FROM não definido — os códigos de verificação saem de " +
            "onboarding@resend.dev, que só entrega para o e-mail da própria conta Resend " +
            "(outros destinatários recebem 403). Para enviar a outros e-mails, verifique " +
            "um domínio no Resend e defina RESEND_FROM com um endereço dele."

    /**
     * Item 36 — o código de verificação NUNCA aparece no log, e o
     * e-mail do usuário também não: sem o provedor configurado, o aviso
     * é genérico. A flag antiga `DEV_MOSTRAR_CODIGO` foi removida (o
     * código chegava a ir para o log com ela) — os testes locais
     * carimbam o código direto no banco em vez de lê-lo do log.
     */
    fun avisoModoDev(): String =
        "AVISO: EMAIL NÃO CONFIGURADO — modo dev. " +
            "Código de verificação não registrado no log. " +
            "Defina RESEND_API_KEY para enviar códigos de verdade."

    /** Envia o código de 6 dígitos para [email]. */
    fun enviarCodigo(email: String, codigo: String): Resultado {
        return enviarPara(
            email,
            codigo,
            assunto = "Seu código de verificação — Vendi",
            texto = "Seu código de verificação do Vendi é: $codigo\n\n" +
                "Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail.",
            html = "<p>Seu código de verificação do <strong>Vendi</strong> é:</p>" +
                "<p style=\"font-size: 28px; font-weight: bold; letter-spacing: 6px;\">$codigo</p>" +
                "<p>Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail.</p>"
        )
    }

    /**
     * Envia o código de REDEFINIÇÃO de senha para [email]. O código é o
     * mesmo de 6 dígitos da verificação (mesma tabela, mesmo ciclo de
     * vida) — só o texto muda, para o usuário não confundir com o código
     * de cadastro. A senha só muda quando o código é usado em
     * POST /api/auth/redefinir-senha; ignorar o e-mail deixa tudo como está.
     */
    fun enviarCodigoRedefinicao(email: String, codigo: String): Resultado {
        return enviarPara(
            email,
            codigo,
            assunto = "Redefinir sua senha — Vendi",
            texto = "Você pediu para redefinir a senha do Vendi. Seu código é: $codigo\n\n" +
                "Ele expira em 10 minutos. Se você não pediu isso, ignore este e-mail — sua senha não muda.",
            html = "<p>Você pediu para redefinir a senha do <strong>Vendi</strong>. Seu código é:</p>" +
                "<p style=\"font-size: 28px; font-weight: bold; letter-spacing: 6px;\">$codigo</p>" +
                "<p>Ele expira em 10 minutos. Se você não pediu isso, ignore este e-mail — sua senha não muda.</p>"
        )
    }

    /**
     * Envia um e-mail via Resend com assunto/texto/html dados. O [codigo]
     * só é usado no corpo do e-mail — nunca no log (ver [avisoModoDev]).
     */
    private fun enviarPara(email: String, codigo: String, assunto: String, texto: String, html: String): Resultado {
        val apiKey = System.getenv("RESEND_API_KEY")?.takeIf { it.isNotBlank() }
        if (apiKey == null) {
            // MODO DEV: sem provedor configurado. O código não vai para
            // o log do servidor em nenhuma hipótese (item 36) — só o
            // aviso genérico. Nunca para a resposta da API.
            Log.aviso(avisoModoDev())
            return Resultado.ModoDev
        }
        val remetente = System.getenv("RESEND_FROM")?.takeIf { it.isNotBlank() }
            ?: "Vendi <onboarding@resend.dev>"
        return try {
            val corpo = buildJsonObject {
                put("from", remetente)
                put("to", email)
                put("subject", assunto)
                put("text", texto)
                put("html", html)
            }.toString()
            // POST pelo executor HTTP unico (ver Http.kt): o corpo da
            // resposta ja vem lido e fechado por ele (antes era preciso
            // consumir o inputStream a mao para devolver a conexao ao
            // pool). Timeouts: 15 s para conectar, 30 s para ler (antes
            // 10 s/10 s — so tolerancia maior, ver Http.kt).
            val resposta = ExecutorHttpReal.executar(
                "POST",
                "https://api.resend.com/emails",
                token = apiKey,
                corpo = corpo.toByteArray(Charsets.UTF_8),
                contentType = "application/json",
                limiteBytes = null
            )
            if (resposta.status in 200..299) {
                Resultado.Enviado
            } else {
                val detalhe = String(resposta.corpo, Charsets.UTF_8).take(200)
                    .takeIf { it.isNotEmpty() }
                Resultado.Falha(
                    "Resend respondeu HTTP ${resposta.status}${detalhe?.let { ": $it" } ?: ""}"
                )
            }
        } catch (e: Exception) {
            Resultado.Falha("Falha ao conectar no Resend: ${e.message}")
        }
    }
}
