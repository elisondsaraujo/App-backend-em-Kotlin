package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.Hashtable
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.naming.directory.InitialDirContext

/**
 * Núcleo de autenticação do VendaFlow.
 *
 * Tudo aqui usa só o que o JDK já tem (javax.crypto, java.security,
 * java.net) — nenhuma dependência nova foi adicionada ao build.gradle.kts.
 * As funções são puras (sem acesso ao banco nem à rede, exceto a checagem
 * de MX) para poderem ser testadas sem subir o servidor.
 */

/** Senhas com PBKDF2-HMAC-SHA256. NUNCA guarde senha em texto claro. */
object Senhas {
    const val ITERACOES = 210_000
    private const val TAMANHO_SALT = 16
    private const val TAMANHO_HASH = 32

    /** Formato: `pbkdf2$<iteracoes>$<salt_base64>$<hash_base64>`. */
    fun hash(senha: String): String {
        val salt = ByteArray(TAMANHO_SALT).also { SecureRandom().nextBytes(it) }
        val hash = derivar(senha, salt, ITERACOES)
        val enc = Base64.getEncoder()
        return "pbkdf2\$$ITERACOES\$${enc.encodeToString(salt)}\$${enc.encodeToString(hash)}"
    }

    fun verificar(senha: String, armazenado: String): Boolean {
        return try {
            val partes = armazenado.split("$")
            if (partes.size != 4 || partes[0] != "pbkdf2") return false
            val iteracoes = partes[1].toInt()
            val dec = Base64.getDecoder()
            val salt = dec.decode(partes[2])
            val esperado = dec.decode(partes[3])
            val calculado = derivar(senha, salt, iteracoes)
            // Comparação em tempo constante para não vazar o hash por timing.
            MessageDigest.isEqual(esperado, calculado)
        } catch (e: Exception) {
            false
        }
    }

    private fun derivar(senha: String, salt: ByteArray, iteracoes: Int): ByteArray {
        val spec = PBEKeySpec(senha.toCharArray(), salt, iteracoes, TAMANHO_HASH * 8)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

/** Tokens opacos de sessão. No banco fica SÓ o hash SHA-256 do token. */
object Tokens {
    private const val TAMANHO_TOKEN = 32

    /** Token aleatório que vai para o cliente (Bearer). */
    fun gerar(): String {
        val bytes = ByteArray(TAMANHO_TOKEN).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Hash SHA-256 em hexadecimal — é isso que fica na tabela `sessoes`. */
    fun hash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** Códigos de verificação de e-mail (6 dígitos). No banco fica SÓ o hash. */
object Codigos {
    fun gerar(): String {
        // 6 dígitos, sem zero à esquerda (100000–999999).
        val n = 100_000 + SecureRandom().nextInt(900_000)
        return n.toString()
    }

    fun hash(codigo: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(codigo.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** Validação de e-mail: sintaxe + existência do domínio (MX). */
object EmailUtil {
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private const val TAMANHO_MAX_EMAIL = 160

    enum class DominioStatus { OK, SEM_MX, ERRO_DNS }

    /** Sintaxe e tamanho. Não toca na rede. */
    fun sintaxeValida(email: String): Boolean =
        email.length <= TAMANHO_MAX_EMAIL && emailRegex.matches(email.trim())

    /**
     * Checa o registro MX do domínio via DNS.
     * - OK: o domínio tem ao menos um MX.
     * - SEM_MX: o DNS respondeu, mas não há MX (domínio não recebe e-mail).
     * - ERRO_DNS: o DNS não respondeu / não foi possível consultar. NÃO é
     *   prova de que o domínio não existe, por isso o cadastro trata
     *   ERRO_DNS como "não foi possível verificar" e permite prosseguir
     *   (com aviso no log) em vez de bloquear o usuário.
     */
    fun verificarDominio(email: String): DominioStatus {
        val dominio = email.substringAfter("@", "")
        if (dominio.isBlank()) return DominioStatus.SEM_MX
        return try {
            val env = Hashtable<String, String>().apply {
                put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory")
            }
            val ctx = InitialDirContext(env)
            val attrs = ctx.getAttributes("dns:$dominio", arrayOf("MX"))
            val mx = attrs.get("MX")
            if (mx != null && mx.size() > 0) DominioStatus.OK else DominioStatus.SEM_MX
        } catch (e: Exception) {
            DominioStatus.ERRO_DNS
        }
    }
}

/** Rate limiting simples em memória (sem libs). */
object RateLimit {
    private data class Janela(var contador: Int, var inicioMs: Long)
    private val janelas = ConcurrentHashMap<String, Janela>()

    /**
     * Retorna true se a tentativa é permitida (e a registra) ou false se a
     * chave já estourou [maxTentativas] dentro de [janelaMs].
     */
    fun tentar(chave: String, maxTentativas: Int, janelaMs: Long): Boolean {
        val agora = System.currentTimeMillis()
        val janela = janelas.compute(chave) { _, atual ->
            if (atual == null || agora - atual.inicioMs >= janelaMs) Janela(1, agora)
            else atual.copy(contador = atual.contador + 1)
        }!!
        return janela.contador <= maxTentativas
    }

    /** Só para testes. */
    fun limpar() = janelas.clear()
}

/** Utilidades de JWT (base64url, ES256 para o client_secret da Apple,
 *  RS256 para validar o id_token da Apple). Tudo com java.security. */
object JwtUtil {
    private val jsonLeniente = Json { ignoreUnknownKeys = true }

    fun decodificarPayload(jwt: String): JsonObject? {
        return try {
            val partes = jwt.split(".")
            if (partes.size != 3) return null
            val payloadJson = String(Base64.getUrlDecoder().decode(partes[1]), Charsets.UTF_8)
            jsonLeniente.parseToJsonElement(payloadJson) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }

    fun kid(jwt: String): String? {
        return try {
            val partes = jwt.split(".")
            if (partes.size != 3) return null
            val headerJson = String(Base64.getUrlDecoder().decode(partes[0]), Charsets.UTF_8)
            val header = jsonLeniente.parseToJsonElement(headerJson) as? JsonObject
            header?.get("kid")?.jsonPrimitive?.content
        } catch (e: Exception) {
            null
        }
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun b64url(texto: String): String = b64url(texto.toByteArray(Charsets.UTF_8))

    fun montarJwt(headerJson: String, payloadJson: String, assinatura: ByteArray): String =
        "${b64url(headerJson)}.${b64url(payloadJson)}.${b64url(assinatura)}"

    /** Assina com ES256 (ECDSA P-256 + SHA-256). O JCA devolve a assinatura
     *  em DER; JWT usa o formato cru R||S (64 bytes). */
    fun assinarEs256(dados: ByteArray, chavePrivada: PrivateKey): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(chavePrivada)
        sig.update(dados)
        return derParaCru(sig.sign())
    }

    /** Verifica assinatura ES256 (assinatura no formato cru R||S do JWT). */
    fun verificarEs256(dados: ByteArray, assinaturaCrua: ByteArray, chavePublica: PublicKey): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(chavePublica)
            sig.update(dados)
            sig.verify(cruParaDer(assinaturaCrua))
        } catch (e: Exception) {
            false
        }
    }

    /** Verifica assinatura RS256 (id_token da Apple). */
    fun verificarRs256(dados: ByteArray, assinatura: ByteArray, chavePublica: PublicKey): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initVerify(chavePublica)
            sig.update(dados)
            sig.verify(assinatura)
        } catch (e: Exception) {
            false
        }
    }

    /** Chave privada EC a partir de PEM PKCS#8 (chave .p8 da Apple).
     *  Aceita o PEM com quebras de linha reais ou com `\n` escapado
     *  (como vem de variável de ambiente no Railway). */
    fun chavePrivadaEcDePem(pem: String): PrivateKey {
        val limpo = pem
            .replace("\\n", "\n")
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")
        val der = Base64.getDecoder().decode(limpo)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    /** Chave pública EC a partir das coordenadas x/y de um JWK (base64url). */
    fun chavePublicaEcDeJwk(xB64: String, yB64: String): PublicKey {
        val params = ECGenParameterSpec("secp256r1").let {
            // Parâmetros da curva P-256 via AlgorithmParameters.
            val ap = java.security.AlgorithmParameters.getInstance("EC")
            ap.init(it)
            ap.getParameterSpec(ECParameterSpec::class.java)
        }
        val ponto = ECPoint(
            BigInteger(1, Base64.getUrlDecoder().decode(xB64)),
            BigInteger(1, Base64.getUrlDecoder().decode(yB64))
        )
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ponto, params))
    }

    /** Chave pública RSA a partir de n/e de um JWK (base64url). */
    fun chavePublicaRsaDeJwk(nB64: String, eB64: String): PublicKey {
        val spec = RSAPublicKeySpec(
            BigInteger(1, Base64.getUrlDecoder().decode(nB64)),
            BigInteger(1, Base64.getUrlDecoder().decode(eB64))
        )
        return KeyFactory.getInstance("RSA").generatePublic(spec)
    }

    /** DER (SEQUENCE de dois INTEGER) -> cru R||S de 64 bytes. */
    fun derParaCru(der: ByteArray): ByteArray {
        // DER: 0x30 len 0x02 lenR R 0x02 lenS S
        var i = 2
        require(der[i] == 0x02.toByte())
        val lenR = der[i + 1].toInt()
        var r = der.copyOfRange(i + 2, i + 2 + lenR)
        i += 2 + lenR
        require(der[i] == 0x02.toByte())
        val lenS = der[i + 1].toInt()
        var s = der.copyOfRange(i + 2, i + 2 + lenS)
        // Remove byte 0x00 de padding e completa com zeros à esquerda até 32.
        r = r.dropWhile { it == 0.toByte() }.toByteArray()
        s = s.dropWhile { it == 0.toByte() }.toByteArray()
        val out = ByteArray(64)
        r.copyInto(out, 32 - minOf(r.size, 32), 0, minOf(r.size, 32))
        s.copyInto(out, 64 - minOf(s.size, 32), 0, minOf(s.size, 32))
        return out
    }

    /** Cru R||S de 64 bytes -> DER (SEQUENCE de dois INTEGER). */
    fun cruParaDer(cru: ByteArray): ByteArray {
        require(cru.size == 64)
        fun inteiro(parte: ByteArray): ByteArray {
            var p = parte.dropWhile { it == 0.toByte() }.toByteArray()
            if (p.isEmpty()) p = byteArrayOf(0)
            // Se o bit mais alto está ligado, prefixa 0x00 (INTEGER positivo).
            if (p[0].toInt() and 0x80 != 0) p = byteArrayOf(0) + p
            return byteArrayOf(0x02, p.size.toByte()) + p
        }
        val r = inteiro(cru.copyOfRange(0, 32))
        val s = inteiro(cru.copyOfRange(32, 64))
        val corpo = r + s
        return byteArrayOf(0x30, corpo.size.toByte()) + corpo
    }
}

/** Encode/decode de query/form para as chamadas OAuth (sem libs). */
object FormUrl {
    fun encode(mapa: Map<String, String>): String =
        mapa.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    fun decode(corpo: String): Map<String, String> {
        if (corpo.isBlank()) return emptyMap()
        return corpo.split("&").mapNotNull { par ->
            val idx = par.indexOf("=")
            if (idx <= 0) null
            else URLDecoder.decode(par.substring(0, idx), "UTF-8") to
                URLDecoder.decode(par.substring(idx + 1), "UTF-8")
        }.toMap()
    }
}
