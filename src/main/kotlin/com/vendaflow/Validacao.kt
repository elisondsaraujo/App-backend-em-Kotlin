package com.vendaflow

/**
 * Validação de [RegistroInput], extraída de Application.kt para poder ser
 * testada sem subir o servidor. As mensagens de erro são as mesmas de antes;
 * mudar uma mensagem aqui é mudança de contrato com o frontend.
 *
 * O e-mail é validado por [EmailUtil.sintaxeValida] (item 40a da auditoria):
 * a regex existia duplicada aqui e em [EmailUtil] — uma só definição agora,
 * com a mesma regra nos dois lugares (sintaxe + teto de 160 caracteres).
 */
object Validacao {
    /** Retorna a mensagem de erro, ou null quando o input é válido. */
    fun validar(input: RegistroInput): String? {
        if (input.nome.isBlank()) return "O nome é obrigatório."
        if (input.nome.length > 120) return "O nome deve ter no máximo 120 caracteres."
        if (!EmailUtil.sintaxeValida(input.email)) return "Informe um e-mail válido."
        if (input.telefone.isBlank()) return "O telefone é obrigatório."
        if (input.telefone.length > 30) return "O telefone deve ter no máximo 30 caracteres."
        if (input.valor < 0) return "O valor não pode ser negativo."
        if (input.valor > Dinheiro.MAX_CENTAVOS) return "Valor muito alto."
        if (input.status !in Database.validStatuses) return "Status inválido."
        return null
    }
}
