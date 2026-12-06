package com.vendaflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes da fase 5 da auditoria (infra e operação, itens 28–34).
 * Segue o padrão dos outros testes: DB_PATH temporário, nunca o banco
 * de produção. Os testes de arquivos de configuração (railway.json,
 * Dockerfile, workflows) leem o repo a partir do diretório do projeto —
 * é de lá que o script de teste e o `gradle test` rodam.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InfraFase5Test {

    @BeforeAll
    fun prepararBanco() {
        Database.init()
    }

    // ------------------------- Item 28: DB_PATH -------------------------

    @Test
    fun `sem DB_PATH e sem volume, o padrao e vendaflow db local`() {
        assertEquals("vendaflow.db", Database.resolverCaminhoBanco(null, false))
    }

    @Test
    fun `sem DB_PATH e com volume, o padrao cai em data vendaflow db`() {
        assertEquals("/data/vendaflow.db", Database.resolverCaminhoBanco(null, true))
    }

    @Test
    fun `DB_PATH definido manda sobre o padrao, com ou sem volume`() {
        assertEquals("/tmp/outro.db", Database.resolverCaminhoBanco("/tmp/outro.db", false))
        assertEquals("/tmp/outro.db", Database.resolverCaminhoBanco("/tmp/outro.db", true))
    }

    @Test
    fun `DB_PATH em branco cai no padrao em vez de virar URL vazia`() {
        assertEquals("vendaflow.db", Database.resolverCaminhoBanco("  ", false))
        assertEquals("/data/vendaflow.db", Database.resolverCaminhoBanco("", true))
    }

    // ------------------------- Item 31: ping do banco -------------------------

    @Test
    fun `ping responde true com o banco de teste ok`() {
        assertTrue(Database.ping())
    }

    @Test
    fun `pingBanco responde true num arquivo sqlite valido`() {
        val arquivo = Files.createTempFile("vendi-ping-ok-", ".db").toFile()
        try {
            assertTrue(Database.pingBanco("jdbc:sqlite:${arquivo.absolutePath}"))
        } finally {
            arquivo.delete()
            File("${arquivo.absolutePath}-wal").delete()
            File("${arquivo.absolutePath}-shm").delete()
        }
    }

    @Test
    fun `pingBanco responde false com arquivo corrompido e nao lanca`() {
        val arquivo = Files.createTempFile("vendi-ping-ruim-", ".db").toFile()
        try {
            arquivo.writeBytes(ByteArray(512) { 0x41 })
            assertFalse(Database.pingBanco("jdbc:sqlite:${arquivo.absolutePath}"))
        } finally {
            arquivo.delete()
            File("${arquivo.absolutePath}-wal").delete()
            File("${arquivo.absolutePath}-shm").delete()
        }
    }

    @Test
    fun `pingBanco responde false com diretorio inexistente e nao lanca`() {
        assertFalse(Database.pingBanco("jdbc:sqlite:/tmp/vendi-pasta-inexistente-xyz/banco.db"))
    }

    // ------------------------- Item 32: fail-fast -------------------------

    @Test
    fun `ehProducao so e true com RAILWAY_ENVIRONMENT preenchido`() {
        assertFalse(ehProducao(null))
        assertFalse(ehProducao(""))
        assertFalse(ehProducao("   "))
        assertTrue(ehProducao("production"))
        assertTrue(ehProducao("staging"))
    }

    @Test
    fun `producao sem APP_BASE_URL falha com mensagem clara`() {
        val erro = erroConfigProducao(null, true)
        assertNotNull(erro)
        assertTrue(erro.contains("APP_BASE_URL"))
        assertTrue(erro.contains("localhost"))
        assertNotNull(erroConfigProducao("", true))
        assertNotNull(erroConfigProducao("   ", true))
    }

    @Test
    fun `dev sem APP_BASE_URL nao falha e producao com APP_BASE_URL nao falha`() {
        assertNull(erroConfigProducao(null, false))
        assertNull(erroConfigProducao("", false))
        assertNull(erroConfigProducao("https://app.exemplo.com", true))
    }

    @Test
    fun `aviso do remetente padrao explica a limitacao do resend dev`() {
        val aviso = EnvioEmail.avisoRemetentePadrao()
        assertTrue(aviso.contains("onboarding@resend.dev"))
        assertTrue(aviso.contains("RESEND_FROM"))
        assertTrue(aviso.contains("403"))
    }

    @Test
    fun `sem RESEND_API_KEY nao ha remetente padrao em uso`() {
        // No ambiente de teste não há RESEND_API_KEY: nada a avisar.
        assertFalse(EnvioEmail.usaRemetentePadrao())
    }

    // ------------------------- Itens 29, 30 e 34: arquivos -------------------------

    @Test
    fun `railway json usa o builder DOCKERFILE e healthcheck no health`() {
        val json = Json.parseToJsonElement(File("railway.json").readText()).jsonObject
        val build = json["build"]!!.jsonObject
        assertEquals("DOCKERFILE", build["builder"]!!.jsonPrimitive.content)
        // buildEnvironment era do Railpack: sem sentido com DOCKERFILE.
        assertFalse(build.containsKey("buildEnvironment"))
        val deploy = json["deploy"]!!.jsonObject
        assertEquals("/health", deploy["healthcheckPath"]!!.jsonPrimitive.content)
    }

    @Test
    fun `Dockerfile tem healthcheck, usuario nao-root, entrypoint e flags JVM`() {
        val dockerfile = File("Dockerfile").readText()
        assertTrue(dockerfile.contains("HEALTHCHECK"))
        assertTrue(dockerfile.contains("curl"))
        assertTrue(dockerfile.contains("/health"))
        assertTrue(dockerfile.contains("MaxRAMPercentage=75.0"))
        assertTrue(dockerfile.contains("UseContainerSupport"))
        assertTrue(dockerfile.contains("vendi"))
        assertTrue(dockerfile.contains("--chown=vendi:vendi"))
        assertTrue(dockerfile.contains("ENTRYPOINT"))
        assertTrue(dockerfile.contains("docker/entrypoint.sh"))
        // Sem USER direto: o volume do Railway é montado como root e um
        // USER vendi quebraria a escrita em /data — o entrypoint assume o
        // volume e derruba os privilégios (ver docker/entrypoint.sh).
        assertFalse(dockerfile.lines().any { it.trimStart().startsWith("USER ") })
    }

    @Test
    fun `entrypoint assume o volume e derruba privilegios com setpriv`() {
        val entrypoint = File("docker/entrypoint.sh")
        assertTrue(entrypoint.exists())
        val texto = entrypoint.readText()
        assertTrue(texto.contains("chown -R vendi:vendi /data"))
        assertTrue(texto.contains("setpriv --reuid=vendi --regid=vendi --clear-groups"))
    }

    @Test
    fun `build-apk yml fora do lugar nao existe mais e o CI continua valido`() {
        assertFalse(File("github/workflows/build-apk.yml.").exists())
        assertFalse(File("github").exists())
        val ci = File(".github/workflows/main.yml").readText()
        assertTrue(ci.contains("gradle build"))
        assertTrue(ci.contains("name: Kotlin CI"))
    }
}
