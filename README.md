# App-backend-em-Kotlin

Backend em Kotlin com Ktor e SQLite (Vendi).

Produção: https://app-backend-em-kotlin-production.up.railway.app

## Estrutura

```
.
├── build.gradle.kts
├── settings.gradle.kts
├── Dockerfile
├── railway.json
└── src/
    └── main/
        ├── kotlin/com/vendaflow/
        │   ├── Application.kt  # servidor Ktor, rotas /api e /api/auth
        │   ├── Database.kt     # SQLite (registros, resumo, CSV, usuários, sessões)
        │   ├── Auth.kt         # PBKDF2, tokens, códigos, JWT, rate limit
        │   ├── Email.kt        # envio do código de verificação (Resend)
        │   ├── OAuth.kt        # Entrar com Google e Entrar com Apple
        │   ├── Validacao.kt    # validação de RegistroInput
        │   ├── Paginacao.kt    # paginação de GET /api/registros
        │   └── CsvUtils.kt     # escape de células do CSV
        └── resources/static/index.html  # frontend servido em /
```

> **Deploy (resolvido na auditoria, itens 29–30):** o `railway.json`
> define o builder **DOCKERFILE** — o projeto tem um `Dockerfile` e a
> documentação do Railway diz que o Railway sempre usa o Dockerfile
> quando encontra um, então o `builder: RAILPACK` anterior era
> contraditório (o RAILPACK é marcado como experimental no próprio
> schema do Railway). O deploy também usa `/health` como healthcheck
> (`healthcheckPath` no `railway.json`). O container roda o servidor
> como usuário não-root (`vendi`, via entrypoint — ver
> `docker/entrypoint.sh`) e tem `HEALTHCHECK` no `/health`. **Validar
> no próximo deploy** (o app precisa subir, servir o frontend e manter
> o volume do banco em `/data`); o build da imagem Docker não pôde ser
> testado nesta VM (sem Docker) e a validação real é o CI/deploy.

## Como rodar

Necessário JDK 17+ e Gradle instalado. Na raiz do repositório:

```bash
gradle run
```

O servidor sobe em `http://localhost:8080` (ou na porta definida por `PORT`).

Testes:

```bash
gradle test
```

> **Gradle wrapper (pendência, item 33 da auditoria):** o projeto ainda
> não tem `gradlew` — o build depende do Gradle instalado na máquina
> (8.14, a mesma versão da imagem do `Dockerfile`). O wrapper não pôde
> ser gerado nesta VM: o `gradle wrapper` precisa do daemon do Gradle,
> e a sandbox bloqueia a comunicação TCP entre processos JVM (o mesmo
> motivo pelo qual `./gradlew test` não roda aqui). Para gerar, numa
> máquina com Gradle funcionando: `gradle wrapper --gradle-version 8.14`
> e commitar `gradlew`, `gradlew.bat` e `gradle/wrapper/*` — o
> `gradle-wrapper.jar` é binário e precisa ser enviado ao GitHub pela
> web UI (o push por snapshot rejeita binários, como já acontece com o
> `favicon.ico`). Depois disso, o CI (`.github/workflows/main.yml`)
> passa a usar `./gradlew build` em vez de `gradle build`.

## Configuração

- `PORT` (padrão `8080`)
- `DB_PATH` (padrão `vendaflow.db`): caminho do banco SQLite. Em produção vale `/data/vendaflow.db` (volume do Railway montado em `/data`); sem `DB_PATH`, o app usa `/data/vendaflow.db` quando o diretório `/data` existe e `vendaflow.db` local quando não existe (dev local). Ver a seção "Banco de dados, volume e backup".
- `APP_BASE_URL` (obrigatória em produção): URL pública do app, ex.: `https://app-backend-em-kotlin-production.up.railway.app`. Usada nas URIs de redirecionamento do Google/Apple. Sem ela em produção (detectado pela variável `RAILWAY_ENVIRONMENT`, que o Railway injeta em todo deploy), o app nem sobe — falha na inicialização com a mensagem explicando o que falta — porque o OAuth apontaria para `http://localhost` e o login quebraria em silêncio. Em dev local ela é opcional e o padrão é `http://localhost:$PORT`.
- `GET /health` para healthcheck. Responde `{"status": "ok"}` quando o banco responde e `503 {"status": "unavailable"}` quando não responde (o Railway usa este caminho como healthcheck do deploy).

O banco começa vazio: não há dados de exemplo. Cadastre seus clientes reais
pela interface (aba Novo Cadastro) — os registros ficam salvos no SQLite.

### Banco de dados, volume e backup

O banco é um SQLite cujo arquivo se chama **`vendaflow.db`** (não
`vendi.db` — o README antigo tinha o nome errado). Em produção ele fica
em **`/data/vendaflow.db`**, no volume do Railway montado em `/data`;
sem o volume, os dados se perdem a cada deploy (o disco do container é
efêmero). Nunca renomeie o arquivo padrão: o banco de produção já é
`/data/vendaflow.db` e outro nome órfaria os dados.

Backup é o do próprio Railway, na aba **Backups** do serviço (o volume
cobre o SQLite): dá para criar um backup manual a qualquer momento e
agendar backups automáticos — diário (mantido 6 dias), semanal (27
dias) ou mensal (89 dias); dá para combinar mais de um agendamento.
Para restaurar, escolha o backup pela data e clique em **Restore**: o
Railway monta um volume novo com o conteúdo do backup, mantém o volume
antigo desmontado no projeto (nada é apagado na restauração) e pede para
confirmar o deploy. Atenção: **limpar (wipe) um volume apaga todos os
seus backups**, e backups só podem ser restaurados no mesmo projeto e
ambiente. Confira no painel do Railway se há um agendamento ativo — sem
ele, só existe o backup manual.

Não há endpoint de backup/download do `.db` no app, de propósito:
baixar o banco exporia hashes de senha, sessões e tokens por uma rota
nova (mesmo com `ADMIN_TOKEN`, seria um vetor de exfiltração), e copiar
o arquivo SQLite com o app escrevendo nele pode entregar uma cópia
corrompida. O backup do volume já cobre o caso, com agendamento e
restauração pelo painel.

## Autenticação

O app tem login: **e-mail + senha (com verificação por código)**,
**Entrar com Google** e **Entrar com Apple**. Sem login, nenhuma rota
`/api/*` funciona (só `/health` e as rotas `/api/auth/*` são públicas).
Cada usuário só vê os próprios registros — o token vai no header
`Authorization: Bearer <token>` e vale por 30 dias.

Senhas usam PBKDF2-HMAC-SHA256 (600.000 iterações, salt aleatório — a
recomendação atual do OWASP Password Storage Cheat Sheet para
HMAC-SHA256) e nunca são guardadas em texto claro; hashes antigos com
210.000 iterações continuam verificando e são refeitos com 600.000 no
login seguinte, sem invalidar nenhuma senha. A senha tem no mínimo 8 e
no máximo 128 caracteres no cadastro (sem teto, o PBKDF2 vira DoS de
CPU); no login, o teto é 1024 (para não trancar contas legadas) e acima
dele a resposta é o 401 genérico. O login de e-mail inexistente (ou de
conta só-OAuth, sem senha) roda um hash falso com o mesmo custo antes do
401, para o tempo de resposta não revelar quais e-mails têm conta. O
token de sessão também não é guardado em texto claro (só o hash
SHA-256). As rotas `/api/auth/*` têm rate limit de 10 tentativas por
IP+e-mail a cada 15 minutos, mais um teto agregado de 200 tentativas
por IP a cada 15 minutos (429 ao estourar); as rotas de início do OAuth
(`/api/auth/google` e `/api/auth/apple`) têm o mesmo teto agregado por
IP (200/15 min). Atrás do Railway, o IP usado pelo rate limit é o
`X-Real-IP` (o que o Railway recomenda — o edge sobrescreve os
cabeçalhos e o `X-Forwarded-For` não tem número garantido de saltos;
pegar o último da lista devolvia um IP da infra do Railway); sem os
cabeçalhos, usa o IP da conexão direta. O mapa do rate limit zera no
restart (é proteção, não dado) e a limpeza é amortizada (no máximo 1
varredura por minuto). Sessões e códigos expirados são apagados quando
consultados e expurgados a cada login. O cadastro por e-mail responde
sempre 201 com a mesma mensagem genérica — exista a conta ou não — para
não revelar quais e-mails têm conta; o login de conta não verificada
não reenvia o código sozinho (usa-se o botão "Reenviar código" da tela
de verificação). A sessão dura 30 dias fixos (sem expiração
deslizante) e há "Sair de todos os aparelhos" no menu, que revoga as
outras sessões e mantém a atual.

> **Atenção:** registros criados antes da autenticação (com `usuario_id`
> NULL) não aparecem para nenhum usuário depois do login. A produção atual
> tem 0 registros, então não há perda.

### Variáveis de ambiente da autenticação

| Variável | Obrigatória? | Para quê |
| --- | --- | --- |
| `RESEND_API_KEY` | Para enviar e-mail de verdade | Chave da API do [Resend](https://resend.com) para o código de verificação |
| `RESEND_FROM` | Não (padrão `Vendi <onboarding@resend.dev>`) | Remetente do e-mail de verificação |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | Para o login com Google | Credenciais OAuth do Google Cloud |
| `APPLE_CLIENT_ID` | Para o login com Apple | Service ID do Sign in with Apple |
| `APPLE_TEAM_ID` / `APPLE_KEY_ID` / `APPLE_PRIVATE_KEY` | Para o login com Apple | Team ID, Key ID e o conteúdo PEM da chave `.p8` (aceita `\n` escapado) |
| `MICROSOFT_CLIENT_ID` / `MICROSOFT_CLIENT_SECRET` | Para conectar o OneDrive | Credenciais OAuth do app registrado no Azure (ver seção OneDrive) |
| `MICROSOFT_TOKEN_KEY` | Para conectar o OneDrive | Chave de 32 bytes em base64 que criptografa o refresh token da Microsoft (AES-256-GCM). Gere com `openssl rand -base64 32`. Sem ela, o OneDrive fica desabilitado (501). |

Sem `RESEND_API_KEY`, o envio fica em **modo dev**: o código de
verificação é gerado e salvo, mas **não é registrado no log** — só um
aviso genérico (`EMAIL NÃO CONFIGURADO — modo dev`). O código nunca vai
na resposta da API e nunca aparece no log em nenhuma hipótese (item 36
da auditoria, LGPD: a flag antiga `DEV_MOSTRAR_CODIGO`, que mostrava o
código no log, foi removida). **Nunca use o modo dev em produção.**
Para teste local sem Resend, os scripts de e2e carimbam um código
conhecido direto no banco (ver `vendi-e2e.py`). Enquanto o Resend não
estiver configurado, não há como recuperar o código — configure a
chave. Sem as chaves do Google/Apple, os endpoints respondem 501 e o
frontend desabilita os botões ("em breve").

SMTP não foi implementado (o projeto não tem javax.mail e a preferência é
não baixar libs novas); use o Resend para enviar os códigos.

### Como criar as credenciais do Google (grátis)

1. Acesse o [Google Cloud Console](https://console.cloud.google.com/) e crie um projeto (ex.: `Vendi`).
2. Em **APIs e serviços > Tela de consentimento OAuth**, configure o app (tipo Externo) e publique-o (ou adicione seu e-mail como usuário de teste enquanto estiver em modo de teste).
3. Em **APIs e serviços > Credenciais > Criar credenciais > ID do cliente OAuth**, escolha **Aplicativo da Web**.
4. Em **URIs de redirecionamento autorizadas**, adicione exatamente:
   `https://app-backend-em-kotlin-production.up.railway.app/api/auth/google/callback`
   (para testar localmente, adicione também `http://localhost:8080/api/auth/google/callback` e ajuste `APP_BASE_URL`).
5. Copie o **ID do cliente** e o **Segredo do cliente** para as variáveis `GOOGLE_CLIENT_ID` e `GOOGLE_CLIENT_SECRET` no Railway.

### Como criar as credenciais da Apple (conta paga, US$ 99/ano)

Pré-requisito: conta **Apple Developer Program** ativa (paga). Sem ela
não dá para criar o Service ID nem a chave — e o login com Apple não pode
ser testado.

1. Em [developer.apple.com](https://developer.apple.com/account), vá em **Certificates, Identifiers & Profiles > Identifiers** e crie um **App ID** (ex.: `com.vendaflow.app`) com a capability **Sign in with Apple**.
2. Crie um **Services ID** (ex.: `com.vendaflow.app`) com **Sign in with Apple** habilitado; em **Configure**, coloque o domínio do app e a URL de retorno:
   `https://app-backend-em-kotlin-production.up.railway.app/api/auth/apple/callback`
3. Em **Keys**, crie uma chave com **Sign in with Apple** habilitado, vincule-a ao App ID e **baixe o arquivo `.p8` uma única vez** (a Apple não mostra de novo). Anote o **Key ID** e o **Team ID** (no canto superior da conta).
4. No Railway, defina `APPLE_CLIENT_ID` (o Services ID), `APPLE_TEAM_ID`, `APPLE_KEY_ID` e `APPLE_PRIVATE_KEY` (o conteúdo inteiro do `.p8`, incluindo `-----BEGIN PRIVATE KEY-----`).

Sobre o e-mail da Apple: o usuário pode escolher ocultar o e-mail e a
Apple devolve um endereço relay privado (`...@privaterelay.appleid.com`) —
ele é aceito como está. O `id_token` é validado no servidor (assinatura
RS256 com as chaves públicas da Apple, `iss`, `aud` e `exp`).

### Como configurar o envio de e-mail (Resend)

1. Crie uma conta no [Resend](https://resend.com) (o plano gratuito cobre o uso inicial).
2. Em **API Keys**, crie uma chave e copie para `RESEND_API_KEY` no Railway.
3. Opcional: verifique um domínio próprio e defina `RESEND_FROM` com ele
   (ex.: `Vendi <contato@seudominio.com>`). Sem domínio verificado, o
   remetente padrão `onboarding@resend.dev` só envia para o e-mail da
   própria conta Resend — qualquer outro destinatário recebe 403. O app
   registra um aviso bem visível na inicialização quando está nessa
   situação (e só um aviso, não uma falha: a produção atual funciona
   com o remetente padrão porque o único usuário é o dono da conta
   Resend; travar a inicialização aqui quebraria uma configuração que
   funciona). Para o app enviar códigos a outros e-mails, verificar o
   domínio e definir `RESEND_FROM` é obrigatório.

### OneDrive (Microsoft Graph) — importar e exportar arquivos

O app conecta o **OneDrive pessoal** do usuário para exportar os
registros em `.xlsx` e importar arquivos `.xlsx`/`.csv` direto de lá.
**Não é login:** a Microsoft é só uma conexão de arquivos, vinculada à
conta Vendi já logada (não vira método de entrada e não se mistura com
a vinculação de contas do Google/Apple).

Como funciona: no menu, "Conectar OneDrive" abre a tela da Microsoft;
depois de autorizar, o app guarda só o **refresh token criptografado**
(AES-256-GCM, chave em `MICROSOFT_TOKEN_KEY`) — o access token fica só
em memória durante a requisição. O refresh token rotaciona a cada uso
e expira após 90 dias sem uso; quando expira, o app responde pedindo
reconexão (nunca 500 genérico). "Exportar para o OneDrive" gera o
`.xlsx` e envia para a pasta `/Vendi/` com o nome
`registros-AAAA-MM-DD.xlsx` (sobrescreve se já existir). "Importar do
OneDrive" abre um seletor com as pastas e os arquivos `.xlsx`/`.csv`
do OneDrive (com busca), mostra a mesma prévia da importação de CSV e
só importa depois de confirmar — com as mesmas regras e os mesmos
limites (2 MB / 5000 linhas → 413; e-mail já cadastrado é erro de
linha). Sem as 3 variáveis, as rotas respondem 501 e o menu mostra
"OneDrive (em breve)".

Limites: com conta pessoal, a API do Graph **não permite editar a
planilha célula a célula** no Excel online — só subir/baixar o arquivo
inteiro. Não há sincronização automática nem acesso a arquivos de
outros usuários. A paginação da listagem segue o `@odata.nextLink`
do Graph, mas só quando o host é o do Graph (`graph.microsoft.com`):
um link para outro host é recusado com erro, sem enviar o Bearer —
um `nextLink` estranho receberia o token de acesso (item 38 da
auditoria).

#### Como criar as credenciais da Microsoft (Azure, grátis)

1. Crie uma conta gratuita no [Azure](https://portal.azure.com) (pede
   cartão só para verificação de identidade; não há cobrança pelo uso
   do app).
2. Em [entra.microsoft.com](https://entra.microsoft.com) (Microsoft
   Entra), vá em **App registrations > New registration**: nome `Vendi`,
   tipo de conta **Personal Microsoft accounts only** (só contas
   pessoais), e em **Redirect URI (Web)** adicione exatamente:
   `https://app-backend-em-kotlin-production.up.railway.app/api/auth/microsoft/callback`
   (para testar localmente, adicione também
   `http://localhost:8080/api/auth/microsoft/callback` e ajuste
   `APP_BASE_URL`).
3. Na página do app, em **API permissions > Add a permission >
   Microsoft Graph > Delegated permissions**, marque `Files.ReadWrite`,
   `User.Read` e `offline_access` (o `offline_access` é o que traz o
   refresh token) e confirme.
   > **Por que `Files.ReadWrite` e não o escopo restrito
   > `Files.ReadWrite.AppFolder` (item 37 da auditoria)?** O AppFolder
   > só enxerga a pasta própria do app no OneDrive — o usuário não
   > conseguiria escolher arquivos de outras pastas no seletor de
   > importação, que é o ponto da integração. O `Files.ReadWrite` é o
   > escopo mínimo que permite ler e escrever arquivos em qualquer
   > pasta do OneDrive do próprio usuário (e só dele: é permissão
   > delegada, nunca acesso a arquivos de outros usuários). O refresh
   > token (via `offline_access`) é usado de verdade e rotaciona a cada
   > uso. Já o Google NÃO pede refresh: o `access_type=offline` foi
   > removido da URL de autorização (item 37) porque o app nunca usou
   > o refresh token do Google — pedir um poder sem usar é pedir um
   > poder a mais.
4. Em **Certificates & secrets > New client secret**, crie um segredo
   (anote o **Value**, que só aparece uma vez). **Atenção: o segredo
   expira em no máximo 24 meses** — quando expirar, crie outro e
   atualize a variável; o app responde 501 até lá.
5. Gere a chave de criptografia do refresh token: `openssl rand -base64 32`.
6. No Railway, defina `MICROSOFT_CLIENT_ID` (Application (client) ID),
   `MICROSOFT_CLIENT_SECRET` (o Value do segredo) e `MICROSOFT_TOKEN_KEY`
   (a chave do passo 5). **Nunca compartilhe essas três variáveis nem o
   segredo do cliente.**

## Endpoints

| Método | Rota | Descrição |
| --- | --- | --- |
| GET | `/health` | Healthcheck |
| GET | `/` | Frontend (index.html) |
| GET | `/api/auth/config` | Diz se Google, Apple, e-mail e OneDrive (Microsoft) estão configurados |
| POST | `/api/auth/registrar` | Cria conta com e-mail + senha e envia o código (sempre 201 com a mesma mensagem genérica, exista a conta ou não — para não revelar quais e-mails têm conta; falha no envio vai só para o log, sem 502, pelo mesmo motivo). Se o cadastro está pendente (e-mail não confirmado), a senha nova passa a valer e as sessões da conta são revogadas (anti-sequestro); o código é reenviado só se passaram 60 s |
| POST | `/api/auth/verificar` | Confirma o código de 6 dígitos e devolve a sessão |
| POST | `/api/auth/login` | Entra com e-mail + senha (403 se o e-mail não foi confirmado — o login NÃO reenvia o código sozinho; usa-se o botão "Reenviar código" da tela de verificação. Conta só-OAuth (sem senha) ou e-mail inexistente responde 401 genérico após um hash falso com o mesmo custo, para não revelar a existência por tempo) |
| POST | `/api/auth/reenviar-codigo` | Envia um novo código (mín. 60s entre envios; 502 se o envio falhar) |
| POST | `/api/auth/esqueci-senha` | Envia o código de redefinição de senha (6 dígitos, 10 min). Responde sempre 200 genérico — e-mail inexistente ou conta OAuth respondem igual, sem enviar nada. Mín. 60s entre códigos; falha no envio não vira 502 (revelaria que a conta existe) |
| POST | `/api/auth/redefinir-senha` | Redefine a senha com o código (mesmas regras: 10 min, máx. 5 tentativas, consumo único). No sucesso, revoga TODAS as sessões da conta. Não cria sessão — entre com a senha nova no `/login` |
| POST | `/api/auth/trocar-senha` | Troca a senha logado (exige login): confere a senha atual, grava a nova e revoga as OUTRAS sessões (a atual continua válida) |
| POST | `/api/auth/logout` | Revoga a sessão atual (exige login) |
| POST | `/api/auth/logout-todos` | Revoga TODAS as sessões do usuário EXCETO a atual (exige login) |
| DELETE | `/api/auth/conta` | Exclui a conta e TODOS os dados do usuário (registros, sessões, códigos, conexão OneDrive e órfãos vinculados — numa transação só; exige login). Confirmação explícita: conta de e-mail+senha exige a senha atual no corpo (`{ "senha": ... }`, senha errada → 401 e nada é apagado); conta OAuth (Google/Apple, sem senha) exige `{ "confirmacao": "EXCLUIR" }` (outro valor → 400 e nada é apagado). Irreversível; a sessão atual morre junto (item 36, LGPD — menu "Excluir minha conta") |
| GET | `/api/auth/eu` | Dados do usuário logado (exige login) |
| GET | `/api/auth/google` | Inicia o login com Google (501 sem credenciais; rate limit de 200/IP/15 min; emite o cookie de state `HttpOnly; Secure; SameSite=Lax`) |
| GET | `/api/auth/google/callback` | Callback do Google (cria a sessão e volta com `#token=...`; rejeita sem o cookie de state batendo com o `state` da URL; se o e-mail já tem conta com outro login, volta com `#erro=conta-outro-login&provedor=...` e não emite sessão; se o Google não confirmou o e-mail como verificado e a conta ainda não existe, volta com `#erro=email-nao-verificado&provedor=google` e não cria a conta — usuário já existente entra normalmente) |
| GET | `/api/auth/apple` | Inicia o login com Apple (501 sem credenciais; rate limit de 200/IP/15 min; emite o cookie de state `HttpOnly; Secure; SameSite=None` — o callback é um POST cross-site e o Lax não seria enviado) |
| POST | `/api/auth/apple/callback` | Callback da Apple (form_post; cria a sessão e volta com `#token=...`; rejeita sem o cookie de state batendo com o `state` do form; mesmo erro de vinculação do callback do Google; usuário já cadastrado é reconhecido só pelo `sub` e entra mesmo sem e-mail no id_token — a Apple só envia o e-mail no primeiro login; sem conta existente e sem e-mail, volta com `#erro=apple-sem-email` e não cria a conta). O JWKS da Apple é buscado com cache de 1 h (se a busca falhar e houver cache vencido, ele é usado; sem cache, 502 com mensagem clara) |
| GET | `/favicon.ico` | Ícone do Vendi |
| GET | `/api/resumo` | Resumo do dashboard (exige login; só os registros do usuário). Todos os valores de dinheiro são CENTAVOS (inteiros): `ticketMedio` EXCLUI as Canceladas (o backend é a fonte da verdade) e `somaGeral` (faturamento bruto) INCLUI as Canceladas |
| GET | `/api/registros` | Lista registros com `{ "registros": [...], "total": N, "page": P, "limit": L }` (ver paginação abaixo; exige login) |
| POST | `/api/registros` | Cria um registro (exige login). O `valor` é em CENTAVOS (inteiro, ex.: 1990 = R$ 19,90); e-mail já cadastrado para o usuário responde 409 |
| PUT | `/api/registros/{id}` | Atualiza um registro (exige login; só os próprios). O `valor` é em CENTAVOS; e-mail já cadastrado para o usuário responde 409 |
| DELETE | `/api/registros/{id}` | Exclui um registro (exige login; só os próprios) |
| GET | `/api/exportar-csv` | Exporta todos os registros em CSV (exige login). Valores que começam com `=`, `+`, `-` ou `@` ganham um apóstrofo na frente para o Excel não executá-los como fórmula; a importação desfaz o prefixo (round-trip exato) |
| GET | `/api/exportar-xlsx` | Exporta todos os registros em Excel (.xlsx) de verdade (exige login). Não precisa da proteção de fórmula do CSV: os valores são células de texto tipadas, nunca fórmulas |
| POST | `/api/importar-csv/preview` | Prévia da importação: analisa o arquivo sem importar nada (exige login) |
| POST | `/api/importar-csv` | Importa registros de um CSV (multipart, campo `arquivo`; exige login) |
| GET | `/api/auth/microsoft` | Inicia a conexão com o OneDrive: devolve `{ "url": ... }` para abrir a tela da Microsoft (exige login; 501 sem credenciais; emite o cookie de state `HttpOnly; Secure; SameSite=Lax`, como no Google) |
| GET | `/api/auth/microsoft/callback` | Callback da Microsoft (usa o `state` anti-CSRF; rejeita sem o cookie de state batendo com o `state` da URL — o mesmo ataque de vinculação do login: sem o cookie, um atacante iniciava a conexão e fazia a vítima completá-la; salva a conexão e volta com `#microsoft=conectado` ou `#microsoft=erro`) |
| GET | `/api/microsoft/status` | Diz se o OneDrive está conectado e com qual e-mail (`{ "conectado": bool, "emailMicrosoft": ... }`; exige login) |
| POST | `/api/microsoft/desconectar` | Remove a conexão com o OneDrive (exige login) |
| POST | `/api/exportar-onedrive` | Gera o `.xlsx` e envia para `/Vendi/registros-AAAA-MM-DD.xlsx` no OneDrive; responde `{ "nome": ..., "webUrl": ..., "tamanho": N }` (exige login e conexão; 401 sem conexão, 502 se o Graph falhar) |
| GET | `/api/onedrive/arquivos?pasta=&q=` | Lista pastas e arquivos `.xlsx`/`.csv` do OneDrive (raiz ou pasta `pasta`; busca por nome com `q`; exige login e conexão) |
| POST | `/api/onedrive/preview` | Prévia da importação de um arquivo do OneDrive (`{ "itemId": ..., "nome": ... }`; baixa e analisa sem importar; exige login e conexão) |
| POST | `/api/importar-onedrive` | Importa os registros de um arquivo do OneDrive (`{ "itemId": ..., "nome": ... }`; exige login e conexão) |

Toda rota `/api/*` (exceto `/health` e `/api/auth/*`) exige o header
`Authorization: Bearer <token>` e responde 401 sem sessão válida. O
código de verificação tem 6 dígitos, vale 10 minutos e no máximo
5 tentativas.

Vinculação de contas: um login Google/Apple nunca é vinculado
automaticamente a uma conta existente só porque o e-mail é o mesmo.
A identificação é pelo `sub` validado do provedor; se o e-mail já
pertence a uma conta de outro método, o callback não emite sessão e
redireciona para a tela de login com o erro. O cadastro por e-mail
também não revela a existência: responde sempre 201 com a mesma
mensagem genérica, exista a conta ou não (o 409 antigo, que nomeava o
método original da conta, foi removido na auditoria de segurança).

Login social: o Google só cria conta quando confirma o e-mail como
verificado (`email_verified=true`); com `false` e sem conta existente,
o callback recusa e não cria nada — quem já tem conta entra normalmente
(a identidade já foi provada pelo `sub`). A Apple só envia o e-mail no
primeiro login, então um usuário Apple já cadastrado é reconhecido só
pelo `sub` e entra mesmo sem e-mail no id_token; sem conta existente e
sem e-mail, o callback recusa. O `state` anti-CSRF do OAuth expira em
10 minutos, tem teto de 1000 states em memória (acima disso, o mais
antigo é descartado) e NÃO sobrevive a um restart do servidor (o usuário
só precisa clicar de novo no botão do provedor); os expirados não usados
são expurgados a cada novo login. O state é vinculado ao navegador por
um cookie (`vendi_oauth_state`, `HttpOnly`, 10 min, só para `/api/auth`):
o callback rejeita sem o cookie batendo com o `state` — sem ele, um
atacante iniciava o fluxo e fazia a vítima completá-lo na conta do
atacante. O cookie é `SameSite=Lax` no Google (o callback é um GET de
navegação top-level) e `SameSite=None; Secure` na Apple (o callback é
um POST cross-site e o Lax não seria enviado); `Secure` só quando a
base é https (em desenvolvimento local a base é http). O callback da
Microsoft usa o MESMO cookie (`SameSite=Lax`, como no Google): o
state dela guarda o usuário Vendi que iniciou a conexão, então sem o
cookie o mesmo ataque de vinculação valeria para o OneDrive.

### Headers de segurança e privacidade (LGPD)

Toda resposta do servidor — incluindo o `index.html` e as rotas
`/api/*` — traz: `Content-Security-Policy` (scripts e estilos inline
do próprio app, imagens só de si mesmo e do `images.unsplash.com`,
chamadas só à própria API; nada de plugins, `<base>` injetada,
formulário para fora ou `<iframe>`), `X-Content-Type-Options:
nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` (o
app não tem nenhum uso legítimo do Referer — e as fotos do Unsplash
são carregadas cross-origin) e `Permissions-Policy: camera=(),
microphone=(), geolocation=()`.

Privacidade: o e-mail do usuário NÃO aparece em logs de aviso e o
código de verificação NUNCA aparece em log — nem em modo dev (a flag
antiga `DEV_MOSTRAR_CODIGO` foi removida; os testes locais carimbam o
código direto no banco). Exclusão de conta: menu "Excluir minha
conta" (`DELETE /api/auth/conta`, ver a tabela acima) — apaga a conta
e todos os dados dela numa transação só; é irreversível.

### Paginação de GET /api/registros

Query params opcionais:

- `page`: página, padrão `1`. Valores menores que 1 ou não numéricos retornam 400.
- `limit`: itens por página, padrão `100`, máximo `200`. Fora de 1–200 ou não numérico retorna 400.

Exemplo: `GET /api/registros?q=ana&status=Todos&sort=recentes&page=2&limit=20`

A resposta é `{ "registros": [...], "total": N, "page": P, "limit": L }`:
o `total` é contado com os MESMOS filtros da consulta (busca e status),
então o frontend decide se há próxima página pelo total — sem a
heurística antiga ("veio cheio = tem mais", que errava quando a última
página vinha exatamente cheia) — e mostra "Página X de Y". Os filtros
`q`, `status` e `sort` (`recentes`, `maior-valor`, `menor-valor`,
`nome-az`) continuam iguais. A exportação de CSV não é paginada e continua
trazendo todos os registros.

### Importação de CSV (POST /api/importar-csv)

O formato é o mesmo da exportação — e o mesmo que o Excel abre e salva:
células entre aspas duplas, BOM UTF-8, valores em pt-BR (`1.234,56`) e
datas `dd/MM/yyyy`. O delimitador é detectado automaticamente (`,`, `;`,
tab ou `|` — contando ocorrências fora de aspas nas primeiras linhas;
em empate ou sem delimitador claro, vale `;`, o formato da exportação).
Arquivos exportados por outros programas (vírgula, tab, pipe) importam
sem precisar converter antes.

- O arquivo vai em `multipart/form-data`, campo `arquivo`, com no máximo
  2 MB e 5000 linhas de dados (acima disso, 413). O teto de 2 MB é aplicado
  DURANTE a leitura do upload (em blocos de 8 KiB, abortando ao passar do
  teto), não depois de ler o arquivo inteiro. Arquivo vazio ou sem
  linhas de dados responde 400.
- O `.xlsx` passa pelos mesmos tetos antes de abrir o workbook (2 MB) e
  durante a descompressão (limites do `ZipSecureFile`: no máximo 50:1 de
  expansão, 16 MB por entrada, 100 entradas); o teto de 5000 linhas aborta
  a leitura ao ser ultrapassado, sem materializar a planilha inteira.
- O cabeçalho é mapeado pelo nome da coluna (qualquer ordem, sem
  diferenciar maiúsculas/minúsculas). Colunas obrigatórias: `Nome`,
  `E-mail`, `Telefone`, `Valor (R$)` e `Status` (coluna faltando responde
  400 nomeando a coluna). `ID` e `Data de Cadastro`, quando presentes
  (arquivo exportado pelo próprio app), são ignoradas: o registro ganha
  ID novo e data atual.
- Cada linha passa pelas mesmas regras do cadastro manual. Linhas
  inválidas são puladas e reportadas; as válidas são importadas numa
  única transação. E-mail já cadastrado para o usuário — no banco ou
  repetido no próprio arquivo — é erro da linha, não duplicata
  silenciosa. A análise é só um atalho para o erro amigável: a
  autoridade é o índice único do banco (`registros(usuario_id,
  email_normalizado)`) — se outro cadastro com o mesmo e-mail entrar entre
  a análise e o INSERT, a linha vira erro sem abortar o lote.
- O valor é lido em CENTAVOS com regras estritas (ver "Dinheiro em
  centavos" abaixo): aceita pt-BR (`1.234,56`, `1234,56`, `1234`) e
  decimal simples (`1234.56`); RECUSA formatos ambíguos como
  `1,234.56`, `1.234.56`, `1,234,56`, `12,34.56` e `1.234` — a recusa
  é erro da linha, não conversão silenciosa.
- Resposta: `{ "importados": N, "ignorados": M, "erros": [{ "linha": N,
  "motivo": "..." }] }` (no máximo os primeiros 50 erros; o total de
  ignorados vai em `ignorados`). No menu, o item "Importar CSV" fica ao
  lado de "Exportar CSV" e mostra o resumo e os erros na tela.

O mesmo pipeline vale para importar do OneDrive (`.xlsx` ou `.csv`
direto do OneDrive conectado, com a mesma prévia e os mesmos limites) —
ver a seção OneDrive e as rotas `/api/onedrive/*`.

#### Pré-visualização (POST /api/importar-csv/preview)

Antes de importar, o app mostra a tabela formatada com o que vai
entrar: o delimitador detectado, as colunas reconhecidas e as primeiras
10 linhas, com o resumo de válidas e inválidas e os primeiros 10 erros.
A prévia usa o mesmo parser e a mesma validação da importação, mas não
importa nada — nada é salvo até o usuário tocar em "Confirmar
importação" (e "Cancelar" fecha sem importar). Resposta:
`{ "delimitador": ";", "colunas": [...], "linhas": [[...]],
"totalLinhas": N, "validas": N, "invalidas": N, "erros": [...] }`.

### Exportação para Excel (GET /api/exportar-xlsx)

Além do CSV, o app exporta um `.xlsx` de verdade (Apache POI), com as
mesmas colunas da exportação CSV: cabeçalho em negrito com fundo índigo
(#4f46e5), Valor como número (formato `#,##0.00`, exibido como
`1.234,56` em pt-BR), Data como data (`dd/MM/yyyy`), linhas zebradas e
a linha do cabeçalho congelada. No menu, o item "Exportar Excel" fica
ao lado de "Exportar CSV".

### Dinheiro em centavos, resumo e migrações do esquema

**Dinheiro em centavos (nunca `Double`/`REAL`).** O valor de um
registro é guardado como `Long` de centavos (`valor_centavos INTEGER`)
e a API fala em centavos em todos os campos de dinheiro
(`RegistroInput.valor`, `RegistroVenda.valor`, `StatusResumo.totalValor`,
`ResumoDashboard.*`); o frontend formata em pt-BR a partir dos
centavos e o `.xlsx` continua gravando número — o double mais próximo
do valor exato em reais (`centavos / 100.0`, ex.: 1990 → 19.9). A
coluna antiga `valor REAL` saiu de uso na migração (ver abaixo).

Regra de arredondamento (migração de bancos antigos): o valor decimal
que o `REAL` representa (`Double.toString`, o decimal digitado) vezes
100, meio para cima — `19.90` → 1990, `0.10` → 10, `2.675` → 268.

**Formato do valor na importação e na digitação.** Aceita pt-BR
(`1.234,56`, `1234,56`, `1234`) e decimal simples (`1234.56`); RECUSA
formatos ambíguos — `1,234.56` (vírgula de milhar + ponto decimal),
`1.234.56`, `1,234,56`, `12,34.56` e `1.234` (3 casas após o ponto,
ambíguo com o milhar pt-BR) — como erro de validação (400 no
cadastro/edição, erro de linha na importação), nunca como conversão
silenciosa. O campo de valor do formulário aceita os dois formatos.

**Ticket médio e faturamento bruto (decisões de produto).** O backend
é a fonte da verdade do ticket médio e ele EXCLUI as Canceladas (o
frontend exibe `resumo.ticketMedio`, sem calcular no front) — quem
tem canceladas pode ver o ticket médio exibido mudar em relação ao
cálculo antigo do front, que as incluía. O "faturamento bruto"
(`somaGeral`) é bruto mesmo: INCLUI as Canceladas. Os campos
`valorEmAberto`/`qtdEmAberto` foram removidos da resposta do resumo:
nada os usava.

**E-mail único por usuário.** Índice único
`registros(usuario_id, email_normalizado)`: cadastro/edição com e-mail
duplicado responde 409; na importação vira erro da linha. A coluna
`email_normalizado` guarda o e-mail sem acento e em minúsculas, então
`JOÃO@x` e `joão@x` são o mesmo e-mail para o índice (o `lower()` do
SQLite é ASCII e não pegava esse caso — resolvido na migração v4).
A busca também é sem acento e sem caixa: buscar "JOSÉ", "jose" ou
"JOSE" acha "José" (coluna `nome_normalizado`, mesma normalização).

**Migrações do esquema (`PRAGMA user_version`, versão atual 4).** As
migrações são numeradas e aplicadas em ordem na abertura do banco; um
banco novo já nasce na versão atual. `PRAGMA foreign_keys = ON` é
ligado em toda conexão aberta (sem ele, a FK não tem efeito).

- **v1 — centavos:** coluna nova `valor_centavos`, backfill com a
  regra acima e remoção da coluna antiga `valor` (`DROP COLUMN`).
- **v2 — e-mail único:** duplicatas legadas vão para
  `registros_orfaos` antes de o índice único ser criado.
- **v3 — `usuario_id NOT NULL` + FK para `usuarios(id)`:** a tabela
  é reconstruída e as linhas com `usuario_id` NULL vão para
  `registros_orfaos`.
- **v4 — índices e normalização sem acento:** índices
  `(usuario_id, created_at)` e `(usuario_id, status)`; colunas
  `nome_normalizado` / `email_normalizado` com backfill; o índice único
  de e-mail passa de `(usuario_id, lower(email))` para
  `(usuario_id, email_normalizado)` — duplicatas que só aparecem após
  a normalização vão para `registros_orfaos` antes de o índice novo ser
  criado (nada é apagado).

**Registros órfãos (`registros_orfaos`).** Nada é apagado na migração:
as linhas sem dono e as duplicatas de e-mail legadas ficam
preservadas nessa tabela (mesmo esquema da principal, mais o `motivo`
da saída e a data), para inspeção e re-atribuição futura. O código
novo nunca cria registro sem `usuario_id`.

### Modo claro / escuro

No menu (OPÇÕES), o item "Modo escuro" alterna o tema do app na hora,
sem recarregar a página. A escolha fica salva no navegador
(`localStorage`, chave `vendi-tema`: `claro` ou `escuro`); sem nada
salvo, vale a preferência do sistema (`prefers-color-scheme`). O tema
salvo é aplicado antes da pintura da página, para não piscar o tema
errado ao abrir. O header índigo escuro fica igual nos dois modos; o
modo claro continua exatamente como antes.

### Edição inline na tabela (estilo Excel)

Na tabela de registros (lista completa e "Últimos Registros" do
painel), Nome, E-mail, Telefone, Valor e Status são editáveis direto
na célula — ID e Data de Cadastro não são. Um clique (ou toque) na
célula abre o editor; Status vira uma lista com os status válidos e
Valor aceita o formato pt-BR (`1.234,56`) ou simples (`1234.56`) — e
recusa formatos ambíguos (`1,234.56`, `1.234.56`, `1.234`) com erro de
validação, sem converter silenciosamente. O valor é enviado em
centavos para a API. O campo de valor do formulário aceita os mesmos
formatos.

- **Enter** ou sair da célula salva (o mesmo `PUT /api/registros/{id}`
  do formulário, com as mesmas regras de validação e o mesmo usuário).
- **Esc** cancela e restaura o valor anterior.
- **Tab** salva e abre a próxima célula editável (seguinte na mesma
  linha ou primeira da próxima linha).
- Erro de validação mostra a mensagem do servidor num toast e numa
  borda vermelha na célula, sem perder o valor digitado — a célula
  continua em edição até corrigir ou cancelar com Esc.

Depois de salvar, a linha é atualizada no lugar e os KPIs do painel
são recarregados, sem recarregar a página e sem trocar de página. O
botão "Editar" (abre o formulário) e "Excluir" (com confirmação)
continuam funcionando como antes.
