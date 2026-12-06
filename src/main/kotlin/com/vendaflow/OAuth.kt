package com.vendaflow

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.security.PublicKey
import java.util.Base64

/**
 * Fluxos OAuth2 "Entrar com Google" e "Entrar com Apple".
 *
 * Tudo pelo executor HTTP unico (ver Http.kt) — nenhuma lib nova. Os segredos vêm
 * de variáveis de ambiente (ver README); sem eles, os endpoints respondem
 * 501 e o frontend desabilita os botões.
 *
 * Google: authorization code flow. O access_token é usado para buscar o
 * userinfo (openid, email, sub, email_verified) — o id_token do Google
 * não é validado aqui porque a identidade vem do endpoint userinfo
 * autenticado com o token.
 *
 * Apple: authorization code flow com response_mode form_post. O
 * client_secret é um JWT ES256 assinado com a chave .p8. O id_token da
 * Apple É validado: assinatura RS256 com as chaves públicas de
 * https://appleid.apple.com/auth/keys (por kid), iss, aud e exp.
 */
object GoogleOAuth {
    data class UsuarioGoogle(val sub: String, val email: String, val emailVerificado: Boolean)

    /**
     * URL de autorização do Google.
     *
     * Item 37: SEM `access_type=offline` — ele faria o Google devolver
     * um refresh token, e o app nunca pediu nem usou esse refresh (a
     * troca do código só lê o `access_token` para o userinfo; a sessão
     * do Vendi é própria, de 30 dias). Pedir um refresh sem usar é
     * pedir um poder a mais sem necessidade — e um refresh vazado
     * valeria até ser revogado.
     */
    fun urlAutorizacao(clientId: String, redirectUri: String, state: String): String {
        val q = FormUrl.encode(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to "openid email profile",
                "state" to state
            )
        )
        return "https://accounts.google.com/o/oauth2/v2/auth?$q"
    }

    /** Troca o `code` por tokens e busca o userinfo. */
    fun trocarCodigo(
        clientId: String,
        clientSecret: String,
        code: String,
        redirectUri: String
    ): UsuarioGoogle {
        val tokens = HttpJson.postForm(
            "https://oauth2.googleapis.com/token",
            mapOf(
                "code" to code,
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "redirect_uri" to redirectUri,
                "grant_type" to "authorization_code"
            )
        )
        val accessToken = tokens["access_token"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu access_token.")
        val info = HttpJson.getComBearer("https://openidconnect.googleapis.com/v1/userinfo", accessToken)
        val sub = info["sub"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu o identificador do usuário.")
        val email = info["email"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Google não devolveu o e-mail.")
        val verificado = info["email_verified"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
        return UsuarioGoogle(sub, email, verificado)
    }
}

object AppleOAuth {
    data class UsuarioApple(val sub: String, val email: String?)

    fun urlAutorizacao(clientId: String, redirectUri: String, state: String): String {
        val q = FormUrl.encode(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to "name email",
                "response_mode" to "form_post",
                "state" to state
            )
        )
        return "https://appleid.apple.com/auth/authorize?$q"
    }

    /**
     * Gera o client_secret: JWT ES256 assinado com a chave .p8.
     * Expira em 1 hora (o máximo aceito pela Apple é 6 meses).
     */
    fun gerarClientSecret(teamId: String, keyId: String, clientId: String, privateKeyPem: String): String {
        val agoraSeg = System.currentTimeMillis() / 1000
        val header = """{"alg":"ES256","kid":"$keyId","typ":"JWT"}"""
        val payload = """{"iss":"$teamId","iat":$agoraSeg,"exp":${agoraSeg + 3600},"aud":"https://appleid.apple.com","sub":"$clientId"}"""
        val headerB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(header.toByteArray(Charsets.UTF_8))
        val payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))
        val dados = "$headerB64.$payloadB64".toByteArray(Charsets.UTF_8)
        val chave = JwtUtil.chavePrivadaEcDePem(privateKeyPem)
        val assinatura = JwtUtil.assinarEs256(dados, chave)
        return JwtUtil.montarJwt(header, payload, assinatura)
    }

    /** Troca o `code` por tokens e devolve o id_token decodificado. */
    fun trocarCodigo(
        clientId: String,
        clientSecret: String,
        code: String,
        redirectUri: String
    ): String {
        val tokens = HttpJson.postForm(
            "https://appleid.apple.com/auth/token",
            mapOf(
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "code" to code,
                "grant_type" to "authorization_code",
                "redirect_uri" to redirectUri
            )
        )
        return tokens["id_token"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Apple não devolveu id_token.")
    }

    /**
     * Busca as chaves públicas da Apple (JWKS) — usadas para validar o id_token.
     * A busca direta é usada só como fonte do cache ([buscarChavesComCache]);
     * [validarIdToken] usa o cache por padrão.
     */
    fun buscarChavesPublicas(): Map<String, PublicKey> {
        val jwks = HttpJson.get("https://appleid.apple.com/auth/keys")
        val chaves = mutableMapOf<String, PublicKey>()
        for (chave in jwks["keys"]?.jsonArray ?: return emptyMap()) {
            val obj = chave.jsonObject
            val kid = obj["kid"]?.jsonPrimitive?.contentOrNull ?: continue
            val kty = obj["kty"]?.jsonPrimitive?.contentOrNull ?: continue
            val chavePublica = when (kty) {
                "RSA" -> {
                    val n = obj["n"]?.jsonPrimitive?.contentOrNull ?: continue
                    val e = obj["e"]?.jsonPrimitive?.contentOrNull ?: continue
                    JwtUtil.chavePublicaRsaDeJwk(n, e)
                }
                "EC" -> {
                    val x = obj["x"]?.jsonPrimitive?.contentOrNull ?: continue
                    val y = obj["y"]?.jsonPrimitive?.contentOrNull ?: continue
                    JwtUtil.chavePublicaEcDeJwk(x, y)
                }
                else -> continue
            }
            chaves[kid] = chavePublica
        }
        return chaves
    }

    /**
     * Cache do JWKS da Apple (item 14): as chaves mudam raramente e o
     * endpoint era consultado a cada login, sem cache. TTL de 1 h: curto
     * o bastante para uma rotação de chaves chegar rápido (a Apple mantém
     * as chaves antigas válidas durante a rotação) e longo o bastante
     * para quase nenhum login buscar na rede. Não é fixado para sempre:
     * vencido o TTL, busca de novo.
     *
     * Se a busca falhar e houver um cache vencido, ele é usado (com aviso
     * no log) — uma falha transitória de rede não tranca todos os logins.
     * Sem cache nenhum, a falha sobe e o callback responde 502 com
     * mensagem clara (nunca 500 genérico).
     */
    private const val TTL_JWKS_MS = 60L * 60 * 1000
    private val travaJwks = Any()

    @Volatile
    private var cacheJwks: Map<String, PublicKey>? = null

    @Volatile
    private var cacheJwksEmMs: Long = 0

    fun buscarChavesComCache(
        buscar: () -> Map<String, PublicKey> = ::buscarChavesPublicas,
        agoraMs: Long = System.currentTimeMillis()
    ): Map<String, PublicKey> {
        synchronized(travaJwks) {
            val emCache = cacheJwks
            if (emCache != null && agoraMs - cacheJwksEmMs < TTL_JWKS_MS) return emCache
            return try {
                val frescas = buscar()
                cacheJwks = frescas
                cacheJwksEmMs = agoraMs
                frescas
            } catch (e: Exception) {
                // Falha transitória com cache vencido: usa o vencido em vez
                // de trancar o login; sem cache, a falha sobe.
                if (emCache != null) {
                    Log.aviso("JWKS da Apple indisponível; usando cache vencido: ${e.message}")
                    emCache
                } else throw e
            }
        }
    }

    /** Só para testes: descarta o cache do JWKS. */
    fun limparCacheJwks() {
        synchronized(travaJwks) {
            cacheJwks = null
            cacheJwksEmMs = 0
        }
    }

    /**
     * Valida o id_token da Apple: assinatura (RS256 com a chave do JWKS
     * correspondente ao kid), iss, aud e exp.
     *
     * Retorna o usuário (sub + e-mail) quando tudo confere, ou null quando
     * qualquer checagem falha. O e-mail pode ser o endereço real ou o
     * endereço relay privado da Apple — os dois são aceitos como estão.
     *
     * @param buscarChaves injetável para testes (por padrão, o JWKS com
     * cache de 1 h — ver [buscarChavesComCache]).
     */
    fun validarIdToken(
        idToken: String,
        clientId: String,
        buscarChaves: () -> Map<String, PublicKey> = ::buscarChavesComCache
    ): UsuarioApple? {
        val partes = idToken.split(".")
        if (partes.size != 3) return null
        val kid = JwtUtil.kid(idToken) ?: return null
        val chave = buscarChaves()[kid] ?: return null
        val dados = "${partes[0]}.${partes[1]}".toByteArray(Charsets.UTF_8)
        val assinatura = try {
            Base64.getUrlDecoder().decode(partes[2])
        } catch (e: Exception) {
            return null
        }
        // A Apple assina o id_token com RS256.
        if (!JwtUtil.verificarRs256(dados, assinatura, chave)) return null
        val payload = JwtUtil.decodificarPayload(idToken) ?: return null
        val iss = payload["iss"]?.jsonPrimitive?.contentOrNull
        if (iss != "https://appleid.apple.com") return null
        val aud = payload["aud"]?.jsonPrimitive?.contentOrNull
        if (aud != clientId) return null
        val exp = payload["exp"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return null
        if (exp * 1000 <= System.currentTimeMillis()) return null
        val sub = payload["sub"]?.jsonPrimitive?.contentOrNull ?: return null
        val email = payload["email"]?.jsonPrimitive?.contentOrNull
        return UsuarioApple(sub, email)
    }
}

/** Nome do cookie que vincula o state OAuth ao navegador (item 5). */
const val COOKIE_STATE_OAUTH = "vendi_oauth_state"

/**
 * Confere o cookie de state contra o state do callback (item 5): o state
 * sozinho não basta — sem o vínculo com o navegador, um atacante inicia
 * o fluxo e faz a vítima completá-lo na conta do atacante (login CSRF).
 * A comparação é em tempo constante; cookie ausente ou diferente rejeita.
 */
fun cookieStateConfere(cookieState: String?, state: String?): Boolean {
    if (cookieState.isNullOrBlank() || state.isNullOrBlank()) return false
    return java.security.MessageDigest.isEqual(
        cookieState.toByteArray(Charsets.UTF_8),
        state.toByteArray(Charsets.UTF_8)
    )
}

/**
 * Follow-up do item 5 (fase 6): a MESMA checagem do cookie de state,
 * para o callback da Microsoft (`/api/auth/microsoft/callback`). O
 * item 5 nomeava Google/Apple, mas o mesmo ataque de vinculação existe
 * aqui: o state da Microsoft guarda o `usuarioId` de quem iniciou a
 * conexão, então sem o vínculo com o navegador um atacante inicia a
 * conexão e faz a vítima completá-la — vinculando o OneDrive DO
 * ATACANTE à conta Vendi da vítima (ou o da vítima à conta do
 * atacante). A ordem é a mesma do Google/Apple: o cookie é conferido
 * ANTES de consumir o state, para um cookie errado não queimar o state
 * (dá para tentar de novo dentro dos 10 min). Devolve o `usuarioId`
 * guardado no state, ou null quando o cookie falta/diverge ou o state
 * não existe/expirou.
 */
fun conferirStateMicrosoft(cookieState: String?, state: String?): Long? {
    if (!cookieStateConfere(cookieState, state)) return null
    return OAuthState.consumirComUsuario(state)
}

/**
 * Estados anti-CSRF do OAuth (em memória, 10 min).
 *
 * Limitações documentadas (item 6): os states NÃO sobrevivem a um restart
 * do servidor — aceito, porque o usuário só precisa clicar de novo no
 * botão do provedor (o state é recriado). O mapa tem teto
 * ([MAX_ESTADOS]): sem teto, cada início de fluxo criaria um state para
 * sempre (o expurgo só remove os expirados). Acima do teto, o state mais
 * antigo é descartado — quem estava no meio do login clica de novo. O
 * rate limit por IP nas rotas de início (200/15 min) impede um único IP
 * de encher o mapa sozinho.
 */
object OAuthState {
    private data class Entrada(val expiraEmMs: Long, val usuarioId: Long? = null, val sequencia: Long)
    private val estados = java.util.concurrent.ConcurrentHashMap<String, Entrada>()
    private val proximaSequencia = java.util.concurrent.atomic.AtomicLong(0)

    /** Teto de states em memória (item 6). */
    const val MAX_ESTADOS = 1000

    /**
     * Gera um state. O [usuarioId] é opcional e só é usado pela conexão
     * do OneDrive: o callback da Microsoft é um fluxo de navegador sem
     * Bearer, então o state guarda qual usuário Vendi iniciou a conexão
     * (o login Google/Apple não precisa — o callback cria a sessão pela
     * identidade do provedor).
     */
    fun gerar(usuarioId: Long? = null): String {
        expurgarExpirados()
        if (estados.size >= MAX_ESTADOS) {
            // Descarta o mais antigo (menor sequência): o expurgo acima
            // só remove os expirados, e um ataque lento poderia manter o
            // mapa cheio de states ainda válidos.
            estados.entries.minByOrNull { it.value.sequencia }?.key?.let { estados.remove(it) }
        }
        val state = Tokens.gerar()
        estados[state] = Entrada(
            System.currentTimeMillis() + 10 * 60 * 1000,
            usuarioId,
            proximaSequencia.incrementAndGet()
        )
        return state
    }

    /** Consome o state: retorna true só se existir e não tiver expirado. */
    fun consumir(state: String?): Boolean {
        if (state.isNullOrBlank()) return false
        val entrada = estados.remove(state) ?: return false
        return entrada.expiraEmMs > System.currentTimeMillis()
    }

    /**
     * Consome o state e devolve o [usuarioId] guardado nele. Retorna null
     * quando o state não existe, expirou, ou foi gerado sem usuário
     * (login Google/Apple) — nos dois últimos casos o callback não tem
     * como vincular a conexão e responde 400.
     */
    fun consumirComUsuario(state: String?): Long? {
        if (state.isNullOrBlank()) return null
        val entrada = estados.remove(state) ?: return null
        if (entrada.expiraEmMs <= System.currentTimeMillis()) return null
        return entrada.usuarioId
    }

    /**
     * Remove os states expirados que nunca foram consumidos. Sem isso
     * eles ficariam no mapa para sempre: [consumir] só remove o state
     * que alguém tenta usar, e um state abandonado (login desistido no
     * meio) nunca seria tocado. Chamado por [gerar] a cada novo state,
     * então o mapa não cresce além dos logins em andamento.
     */
    fun expurgarExpirados() {
        val agora = System.currentTimeMillis()
        estados.entries.removeIf { it.value.expiraEmMs <= agora }
    }

    /** Registra um state com expiração explícita — usado pelos testes. */
    fun registrarComExpiracao(state: String, expiraEmMs: Long, usuarioId: Long? = null) {
        estados[state] = Entrada(expiraEmMs, usuarioId, proximaSequencia.incrementAndGet())
    }

    /** Quantos states estão guardados — usado pelos testes. */
    fun tamanho(): Int = estados.size

    /** Se o state está guardado (válido ou expirado) — usado pelos testes. */
    fun contem(state: String): Boolean = estados.containsKey(state)
}
