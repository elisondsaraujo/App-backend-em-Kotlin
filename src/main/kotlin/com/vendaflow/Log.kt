package com.vendaflow

import java.util.logging.Level
import java.util.logging.Logger

/**
 * Log do app fora do Ktor (item 41 da auditoria).
 *
 * Antes, os avisos fora das rotas usavam `println` solto (Email,
 * OAuth, main) — sem nível, sem origem e sem como silenciar. Agora
 * passam por aqui, com `info`/`aviso`/`erro`.
 *
 * Escolha: `java.util.logging`, da stdlib — sem lib nova. As rotas
 * continuam usando `application.environment.log` (o SLF4J do Ktor);
 * este objeto é para o código que não tem acesso ao `Application`
 * (envio de e-mail, OAuth, inicialização). O handler padrão escreve
 * no stderr, como o `System.err.println` do fail-fast fazia.
 *
 * Nada sensível vai para o log: nunca e-mail, código de verificação
 * ou token (item 36) — quem chama passa só a mensagem genérica.
 */
object Log {
    private val logger: Logger = Logger.getLogger("com.vendaflow")

    /**
     * Quando true, nada é emitido. Os testes ligam isto para o log
     * não sujar a saída da suíte (ver QualidadeFase7Test).
     */
    @Volatile
    var silencioso: Boolean = false

    fun info(mensagem: String) {
        if (!silencioso) logger.info(mensagem)
    }

    fun aviso(mensagem: String) {
        if (!silencioso) logger.warning(mensagem)
    }

    fun aviso(mensagem: String, erro: Throwable) {
        if (!silencioso) logger.log(Level.WARNING, mensagem, erro)
    }

    fun erro(mensagem: String, erro: Throwable? = null) {
        if (!silencioso) {
            if (erro != null) logger.log(Level.SEVERE, mensagem, erro)
            else logger.severe(mensagem)
        }
    }
}
