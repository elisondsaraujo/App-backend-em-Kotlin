package com.vendaflow

/**
 * Validação de [RegistroInput], extraída de Application.kt para poder ser
 * testada sem subir o servidor. As mensagens de erro são as mesmas de antes;
 * mudar uma mensagem aqui é mudança de contrato com o frontend.
 */
object Validacao {
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    /** Retorna a mensagem de erro, ou null quando o input é válido. */
    fun validar(input: RegistroInput): String? {
        if (input.nome.isBlank()) return "O nome é obrigatório."
        if (input.nome.length > 120) return "O nome deve ter no máximo 120 caracteres."
        if (!emailRegex.matches(input.email.trim()) || input.email.length > 160) return "Informe um e-mail válido."
        if (input.telefone.isBlank()) return "O telefone é obrigatório."
        if (input.telefone.length > 30) return "O telefone deve ter no máximo 30 caracteres."
        if (!input.valor.isFinite() || input.valor < 0) return "O valor não pode ser negativo."
        if (input.valor > 1_000_000_000) return "Valor muito alto."
        if (input.status !in Database.validStatuses) return "Status inválido."
        return null
    }
}
