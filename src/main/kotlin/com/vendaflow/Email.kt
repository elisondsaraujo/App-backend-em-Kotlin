package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL

/**
 * Envio do código de verificação por e-mail.
 *
 * Provedor implementado: Resend (https://resend.com), via HTTPS com
 * HttpURLConnection — nenhuma lib nova. Configuração por variáveis de
 * ambiente (ver README):
 * - RESEND_API_KEY (obrigatória para enviar de verdade)
 * - RESEND_FROM (opcional, ex.: "Vendi <contato@seudominio.com>")
 *
 * SMTP NÃO foi implementado: o projeto não tem javax.mail e a preferência
 * é não baixar libs novas. Se um dia houver SMTP, as envs seriam
 * SMTP_HOST/SMTP_PORT/SMTP_USER/SMTP_PASS/SMTP_FROM.
 *
 * Sem RESEND_API_KEY, o envio fica em MODO DEV: o código NÃO é
 * registrado no log por padrão (ver [avisoModoDev]). Para teste local,
 * defina DEV_MOSTRAR_CODIGO=true e o código passa a ser registrado no
 * log do servidor com aviso explícito — nunca ative isso em produção.
 * O código NUNCA vai na resposta da API. Não use o modo dev em produção.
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
     * O código de verificação só aparece no log quando o teste local pede
     * explicitamente (DEV_MOSTRAR_CODIGO=true). Em produção — e em qualquer
     * lugar sem a flag — o log traz só o aviso genérico, sem o código e sem
     * o e-mail do usuário.
     */
    fun mostrarCodigoNoLog(): Boolean =
        System.getenv("DEV_MOSTRAR_CODIGO")?.equals("true", ignoreCase = true) == true

    /** Mensagem do modo dev: com o código só quando [mostrarCodigoNoLog]. */
    fun avisoModoDev(email: String, codigo: String): String =
        if (mostrarCodigoNoLog()) {
            "AVISO: EMAIL NÃO CONFIGURADO — modo dev. " +
                "Código de verificação para $email: $codigo"
        } else {
            "AVISO: EMAIL NÃO CONFIGURADO — modo dev. " +
                "Código de verificação não registrado no log. " +
                "Defina DEV_MOSTRAR_CODIGO=true apenas em teste local."
        }

    /** Envia o código de 6 dígitos para [email]. */
    fun enviarCodigo(email: String, codigo: String): Resultado {
        val apiKey = System.getenv("RESEND_API_KEY")?.takeIf { it.isNotBlank() }
        if (apiKey == null) {
            // MODO DEV: sem provedor configurado. O código vai para o log do
            // servidor só com DEV_MOSTRAR_CODIGO=true (teste local); sem a
            // flag, só o aviso genérico. Nunca para a resposta da API.
            println(avisoModoDev(email, codigo))
            return Resultado.ModoDev
        }
        val remetente = System.getenv("RESEND_FROM")?.takeIf { it.isNotBlank() }
            ?: "Vendi <onboarding@resend.dev>"
        return try {
            val corpo = buildJsonObject {
                put("from", remetente)
                put("to", email)
                put("subject", "Seu código de verificação — Vendi")
                put(
                    "text",
                    "Seu código de verificação do Vendi é: $codigo\n\n" +
                        "Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail."
                )
                put(
                    "html",
                    "<p>Seu código de verificação do <strong>Vendi</strong> é:</p>" +
                        "<p style=\"font-size: 28px; font-weight: bold; letter-spacing: 6px;\">$codigo</p>" +
                        "<p>Ele expira em 10 minutos. Se você não pediu este código, ignore este e-mail.</p>"
                )
            }.toString()
            val conn = (URL("https://api.resend.com/emails").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(corpo.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            if (status in 200..299) {
                // Consome e fecha o corpo de sucesso: sem isso, a conexão
                // não é devolvida ao pool e o socket fica aberto.
                runCatching { conn.inputStream?.use { it.readAllBytes() } }
                Resultado.Enviado
            } else {
                val detalhe = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull()
                Resultado.Falha("Resend respondeu HTTP $status${detalhe?.take(200)?.let { ": $it" } ?: ""}")
            }
        } catch (e: Exception) {
            Resultado.Falha("Falha ao conectar no Resend: ${e.message}")
        }
    }
}
