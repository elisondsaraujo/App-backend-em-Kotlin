package com.vendaflow

import java.sql.ResultSet

/**
 * Repositorio da conexao do OneDrive (Microsoft Graph): uma conexao
 * por usuario, com o refresh token guardado criptografado (extraido
 * de Database.kt, item 39 da auditoria). As funcoes sao extensoes de
 * [Database] no mesmo pacote — os call sites nao mudam.
 */

// ------------------------------------------------------------------
// OneDrive (Microsoft Graph): conexão de arquivos do usuário.
//
// A conexão NÃO é um login: o usuário já está logado no Vendi e
// vincula o OneDrive dele. O refresh token é guardado criptografado
// (ver Criptografia) e rotaciona a cada uso; o access token nunca é
// guardado.
// ------------------------------------------------------------------

private fun ResultSet.toConexaoMicrosoft() = Database.ConexaoMicrosoft(
    usuarioId = getLong("usuario_id"),
    microsoftUserId = getString("microsoft_user_id"),
    emailMicrosoft = getString("email_microsoft"),
    refreshTokenCriptografado = getString("refresh_token_criptografado"),
    accessTokenExpiraEm = getLong("access_token_expira_em"),
    criadoEm = getLong("criado_em"),
    atualizadoEm = getLong("atualizado_em")
)

/** Salva (substituindo) a conexão do OneDrive do usuário. */
fun Database.salvarConexaoMicrosoft(
    usuarioId: Long,
    microsoftUserId: String,
    emailMicrosoft: String,
    refreshTokenCriptografado: String,
    accessTokenExpiraEm: Long
) = withConnection { conn ->
    val agora = System.currentTimeMillis()
    conn.prepareStatement(
        "INSERT INTO conexoes_microsoft (usuario_id, microsoft_user_id, email_microsoft, " +
            "refresh_token_criptografado, access_token_expira_em, criado_em, atualizado_em) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(usuario_id) DO UPDATE SET microsoft_user_id = excluded.microsoft_user_id, " +
            "email_microsoft = excluded.email_microsoft, " +
            "refresh_token_criptografado = excluded.refresh_token_criptografado, " +
            "access_token_expira_em = excluded.access_token_expira_em, " +
            "atualizado_em = excluded.atualizado_em"
    ).use { ps ->
        ps.setLong(1, usuarioId)
        ps.setString(2, microsoftUserId)
        ps.setString(3, emailMicrosoft)
        ps.setString(4, refreshTokenCriptografado)
        ps.setLong(5, accessTokenExpiraEm)
        ps.setLong(6, agora)
        ps.setLong(7, agora)
        ps.executeUpdate()
    }
}

/** A conexão do OneDrive do usuário, ou null quando não conectou. */
fun Database.buscarConexaoMicrosoft(usuarioId: Long): Database.ConexaoMicrosoft? = withConnection { conn ->
    conn.prepareStatement(
        "SELECT usuario_id, microsoft_user_id, email_microsoft, refresh_token_criptografado, " +
            "access_token_expira_em, criado_em, atualizado_em FROM conexoes_microsoft WHERE usuario_id = ?"
    ).use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeQuery().use { rs -> if (rs.next()) rs.toConexaoMicrosoft() else null }
    }
}

/** Atualiza o refresh token (rotação) e a expiração do access token. */
fun Database.atualizarRefreshMicrosoft(usuarioId: Long, refreshTokenCriptografado: String, accessTokenExpiraEm: Long) =
    withConnection { conn ->
        conn.prepareStatement(
            "UPDATE conexoes_microsoft SET refresh_token_criptografado = ?, " +
                "access_token_expira_em = ?, atualizado_em = ? WHERE usuario_id = ?"
        ).use { ps ->
            ps.setString(1, refreshTokenCriptografado)
            ps.setLong(2, accessTokenExpiraEm)
            ps.setLong(3, System.currentTimeMillis())
            ps.setLong(4, usuarioId)
            ps.executeUpdate()
        }
    }

/** Desconecta o OneDrive do usuário (apaga a conexão e o refresh). */
fun Database.removerConexaoMicrosoft(usuarioId: Long) = withConnection { conn ->
    conn.prepareStatement("DELETE FROM conexoes_microsoft WHERE usuario_id = ?").use { ps ->
        ps.setLong(1, usuarioId)
        ps.executeUpdate()
    }
}
