package com.vendaflow

/**
 * Headers de segurança (item 35 da auditoria), enviados em TODAS as
 * respostas do Ktor — incluindo o `index.html` estático e as rotas
 * da API — pelo interceptor instalado em [configureApp].
 *
 * O token de sessão fica em `localStorage` (decisão registrada de outro
 * trabalho: migrar para cookie HttpOnly é uma refatoração maior e está
 * DEFERIDA). Estes headers não mudam isso: eles limitam o que uma
 * página maliciosa ou um conteúdo injetado consegue fazer caso chegue
 * a rodar no contexto do app.
 *
 * Content-Security-Policy — o frontend atual tem `<script>` e `<style>`
 * inline e carrega as fotos de fundo do Unsplash, então a CSP precisa
 * permitir exatamente isso, e nada além:
 * - `script-src 'self' 'unsafe-inline'`: os scripts inline do
 *   `index.html` (não há scripts externos). O `unsafe-inline` é o
 *   preço de manter o frontend num arquivo só; sem ele, o app quebra.
 * - `style-src 'self' 'unsafe-inline'`: o CSS inline do `index.html`.
 * - `img-src 'self' https://images.unsplash.com`: as duas fotos do
 *   Unsplash (fundo e detalhe) + o `favicon.ico` local. Nenhum outro
 *   host de imagem é usado — verificado no `index.html`.
 * - `connect-src 'self'`: o frontend só chama a própria API.
 * - `font-src 'self'`: só a fonte do sistema, nenhuma webfont.
 * - `object-src 'none'`, `base-uri 'self'`, `form-action 'self'`,
 *   `frame-ancestors 'none'`: o app não usa plugins, não injeta
 *   `<base>`, só envia formulários para si mesmo e nunca pode ser
 *   embutido num `<iframe>` (anti-clickjacking, junto com o
 *   `X-Frame-Options: DENY`).
 * - `default-src 'self'`: o resto (áudio, vídeo, workers...) só da
 *   própria origem — o app não usa nada disso hoje.
 *
 * Referrer-Policy `no-referrer`: o app não tem nenhum uso legítimo do
 * Referer — não há links externos nem analytics — e as fotos do
 * Unsplash são carregadas cross-origin: com a política padrão, o
 * navegador enviaria a URL da página como Referer para o
 * `images.unsplash.com`. O token de sessão vive no hash da URL
 * (`/#token=...`, que nunca é enviado no Referer), mas zerar o
 * Referer elimina qualquer vazamento de detalhe da URL sem custo.
 *
 * Permissions-Policy: o app não usa câmera, microfone nem
 * geolocalização — tudo negado.
 */
fun cabecalhosSeguranca(): Map<String, String> = mapOf(
    "Content-Security-Policy" to diretivasCsp(),
    "X-Content-Type-Options" to "nosniff",
    "X-Frame-Options" to "DENY",
    "Referrer-Policy" to "no-referrer",
    "Permissions-Policy" to "camera=(), microphone=(), geolocation=()"
)

/** A CSP, como uma string só (os testes conferem diretiva por diretiva). */
fun diretivasCsp(): String = listOf(
    "default-src 'self'",
    "script-src 'self' 'unsafe-inline'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' https://images.unsplash.com",
    "connect-src 'self'",
    "font-src 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'"
).joinToString("; ")
