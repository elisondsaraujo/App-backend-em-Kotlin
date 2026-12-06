package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.PublicKey
import java.util.Base64

/**
 * Fluxos OAuth2 "Entrar com Google" e "Entrar com Apple".
 *
 * Tudo com java.net.HttpURLConnection — nenhuma lib nova. Os segredos vêm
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
object HttpJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun postForm(url: String, campos: Map<String, String>): JsonObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        conn.outputStream.use { it.write(FormUrl.encode(campos).toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        // O reader é fechado com use: sem isso, o corpo ficava sem
        // consumir/fechar e o socket não voltava ao pool.
        val corpo = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (status !in 200..299) throw RuntimeException("HTTP $status em $url: ${corpo.take(300)}")
        return json.parseToJsonElement(corpo) as JsonObject
    }

    fun getComBearer(url: String, token: String): JsonObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        val status = conn.responseCode
        val corpo = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (status !in 200..299) throw RuntimeException("HTTP $status em $url: ${corpo.take(300)}")
        return json.parseToJsonElement(corpo) as JsonObject
    }

    fun get(url: String): JsonObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        val status = conn.responseCode
        val corpo = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        if (status !in 200..299) throw RuntimeException("HTTP $status em $url: ${corpo.take(300)}")
        return json.parseToJsonElement(corpo) as JsonObject
    }
}

object GoogleOAuth {
    data class UsuarioGoogle(val sub: String, val email: String, val emailVerificado: Boolean)

    fun urlAutorizacao(clientId: String, redirectUri: String, state: String): String {
        val q = FormUrl.encode(
            mapOf(
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "response_type" to "code",
                "scope" to "openid email profile",
                "access_type" to "offline",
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

    /** Busca as chaves públicas da Apple (JWKS) — usadas para validar o id_token. */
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
     * Valida o id_token da Apple: assinatura (RS256 com a chave do JWKS
     * correspondente ao kid), iss, aud e exp.
     *
     * Retorna o usuário (sub + e-mail) quando tudo confere, ou null quando
     * qualquer checagem falha. O e-mail pode ser o endereço real ou o
     * endereço relay privado da Apple — os dois são aceitos como estão.
     *
     * @param buscarChaves injetável para testes (por padrão, busca na Apple).
     */
    fun validarIdToken(
        idToken: String,
        clientId: String,
        buscarChaves: () -> Map<String, PublicKey> = ::buscarChavesPublicas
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

/** Estados anti-CSRF do OAuth (em memória, 10 min). */
object OAuthState {
    private data class Entrada(val expiraEmMs: Long, val usuarioId: Long? = null)
    private val estados = java.util.concurrent.ConcurrentHashMap<String, Entrada>()

    /**
     * Gera um state. O [usuarioId] é opcional e só é usado pela conexão
     * do OneDrive: o callback da Microsoft é um fluxo de navegador sem
     * Bearer, então o state guarda qual usuário Vendi iniciou a conexão
     * (o login Google/Apple não precisa — o callback cria a sessão pela
     * identidade do provedor).
     */
    fun gerar(usuarioId: Long? = null): String {
        expurgarExpirados()
        val state = Tokens.gerar()
        estados[state] = Entrada(System.currentTimeMillis() + 10 * 60 * 1000, usuarioId)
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
    fun registrarComExpiracao(state: String, expiraEmMs: Long) {
        estados[state] = Entrada(expiraEmMs)
    }

    /** Quantos states estão guardados — usado pelos testes. */
    fun tamanho(): Int = estados.size

    /** Se o state está guardado (válido ou expirado) — usado pelos testes. */
    fun contem(state: String): Boolean = estados.containsKey(state)
}
