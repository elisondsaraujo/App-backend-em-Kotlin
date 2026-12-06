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

> **Atenção (deploy):** o Railway só lê a configuração de
> `railway.json` — o arquivo se chamava `rall.json`, que o Railway
> ignora. O `railway.json` atual define o builder **RAILPACK**, mas o
> projeto tem um `Dockerfile` que hoje é usado no deploy. Se essa config
> passar a valer, o build pode mudar de Dockerfile para Railpack:
> **valide o comportamento no próximo deploy antes de considerar o
> merge** (o app precisa subir, servir o frontend e manter o volume do
> banco em `/data`).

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

## Configuração

- `PORT` (padrão `8080`)
- `DB_PATH` (padrão `vendi.db`): aponte para um volume para persistir os dados no Railway.
- `APP_BASE_URL` (opcional): URL pública do app, ex.: `https://app-backend-em-kotlin-production.up.railway.app`. Usada nas URIs de redirecionamento do Google/Apple. Sem ela, o padrão é `http://localhost:$PORT`.
- `GET /health` para healthcheck. Responde `{"status": "ok"}`.

O banco começa vazio: não há dados de exemplo. Cadastre seus clientes reais
pela interface (aba Novo Cadastro) — os registros ficam salvos no SQLite.

## Autenticação

O app tem login: **e-mail + senha (com verificação por código)**,
**Entrar com Google** e **Entrar com Apple**. Sem login, nenhuma rota
`/api/*` funciona (só `/health` e as rotas `/api/auth/*` são públicas).
Cada usuário só vê os próprios registros — o token vai no header
`Authorization: Bearer <token>` e vale por 30 dias.

Senhas usam PBKDF2-HMAC-SHA256 (210.000 iterações, salt aleatório) e nunca
são guardadas em texto claro. A senha tem no mínimo 8 e no máximo 128
caracteres no cadastro (sem teto, o PBKDF2 vira DoS de CPU); no login, o
teto é 1024 (para não trancar contas legadas) e acima dele a resposta é o
401 genérico. O token de sessão também não é guardado em texto claro (só
o hash SHA-256). As rotas `/api/auth/*` têm rate limit de 10 tentativas
por IP+e-mail a cada 15 minutos, mais um teto agregado de 200 tentativas
por IP a cada 15 minutos (429 ao estourar). Atrás do Railway, o IP usado
pelo rate limit é o último do `X-Forwarded-For` (o que o proxy
acrescenta); o primeiro da lista pode ser falsificado pelo cliente e por
isso não é usado. Sessões e códigos expirados são apagados quando
consultados; o mapa do rate limit expurga janelas expiradas acima de
~1000 chaves.

> **Atenção:** registros criados antes da autenticação (com `usuario_id`
> NULL) não aparecem para nenhum usuário depois do login. A produção atual
> tem 0 registros, então não há perda.

### Variáveis de ambiente da autenticação

| Variável | Obrigatória? | Para quê |
| --- | --- | --- |
| `RESEND_API_KEY` | Para enviar e-mail de verdade | Chave da API do [Resend](https://resend.com) para o código de verificação |
| `RESEND_FROM` | Não (padrão `Vendi <onboarding@resend.dev>`) | Remetente do e-mail de verificação |
| `DEV_MOSTRAR_CODIGO` | Não (padrão: desligado) | Teste local: `true` mostra o código de verificação no log do servidor quando o e-mail não está configurado. Nunca ative em produção. |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | Para o login com Google | Credenciais OAuth do Google Cloud |
| `APPLE_CLIENT_ID` | Para o login com Apple | Service ID do Sign in with Apple |
| `APPLE_TEAM_ID` / `APPLE_KEY_ID` / `APPLE_PRIVATE_KEY` | Para o login com Apple | Team ID, Key ID e o conteúdo PEM da chave `.p8` (aceita `\n` escapado) |
| `MICROSOFT_CLIENT_ID` / `MICROSOFT_CLIENT_SECRET` | Para conectar o OneDrive | Credenciais OAuth do app registrado no Azure (ver seção OneDrive) |
| `MICROSOFT_TOKEN_KEY` | Para conectar o OneDrive | Chave de 32 bytes em base64 que criptografa o refresh token da Microsoft (AES-256-GCM). Gere com `openssl rand -base64 32`. Sem ela, o OneDrive fica desabilitado (501). |

Sem `RESEND_API_KEY`, o envio fica em **modo dev**: o código de
verificação é gerado e salvo, mas **não é registrado no log** — só um
aviso genérico (`EMAIL NÃO CONFIGURADO — modo dev`). O código nunca vai
na resposta da API. Para teste local, defina
`DEV_MOSTRAR_CODIGO=true` e o código passa a aparecer no log do
servidor. **Nunca use o modo dev em produção e nunca ative
`DEV_MOSTRAR_CODIGO` em produção.** Enquanto o Resend não estiver
configurado, dá para ligar a flag temporariamente no Railway e pegar o
código no log (ele expira em 10 minutos) — desligue-a assim que o
e-mail passar a funcionar. Sem as chaves do Google/Apple, os endpoints
respondem 501 e o frontend desabilita os botões ("em breve").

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
   própria conta Resend.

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
outros usuários.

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
| POST | `/api/auth/registrar` | Cria conta com e-mail + senha e envia o código (201). Se o envio do código falhar, responde 502 — a conta fica salva e uma nova tentativa reenvia o código. Se o e-mail já está cadastrado e verificado, responde 409 nomeando o método original quando a conta é Google ou Apple |
| POST | `/api/auth/verificar` | Confirma o código de 6 dígitos e devolve a sessão |
| POST | `/api/auth/login` | Entra com e-mail + senha (403 se o e-mail não foi confirmado; se o reenvio do código falhar, o 403 avisa). Conta só-OAuth (sem senha) responde 401 genérico |
| POST | `/api/auth/reenviar-codigo` | Envia um novo código (mín. 60s entre envios; 502 se o envio falhar) |
| POST | `/api/auth/logout` | Revoga a sessão atual (exige login) |
| GET | `/api/auth/eu` | Dados do usuário logado (exige login) |
| GET | `/api/auth/google` | Inicia o login com Google (501 sem credenciais) |
| GET | `/api/auth/google/callback` | Callback do Google (cria a sessão e volta com `#token=...`; se o e-mail já tem conta com outro login, volta com `#erro=conta-outro-login&provedor=...` e não emite sessão; se o Google não confirmou o e-mail como verificado e a conta ainda não existe, volta com `#erro=email-nao-verificado&provedor=google` e não cria a conta — usuário já existente entra normalmente) |
| GET | `/api/auth/apple` | Inicia o login com Apple (501 sem credenciais) |
| POST | `/api/auth/apple/callback` | Callback da Apple (form_post; cria a sessão e volta com `#token=...`; mesmo erro de vinculação do callback do Google; usuário já cadastrado é reconhecido só pelo `sub` e entra mesmo sem e-mail no id_token — a Apple só envia o e-mail no primeiro login; sem conta existente e sem e-mail, volta com `#erro=apple-sem-email` e não cria a conta) |
| GET | `/favicon.ico` | Ícone do Vendi |
| GET | `/api/resumo` | Resumo do dashboard (exige login; só os registros do usuário) |
| GET | `/api/registros` | Lista registros (ver paginação abaixo; exige login) |
| POST | `/api/registros` | Cria um registro (exige login) |
| PUT | `/api/registros/{id}` | Atualiza um registro (exige login; só os próprios) |
| DELETE | `/api/registros/{id}` | Exclui um registro (exige login; só os próprios) |
| GET | `/api/exportar-csv` | Exporta todos os registros em CSV (exige login) |
| GET | `/api/exportar-xlsx` | Exporta todos os registros em Excel (.xlsx) de verdade (exige login) |
| POST | `/api/importar-csv/preview` | Prévia da importação: analisa o arquivo sem importar nada (exige login) |
| POST | `/api/importar-csv` | Importa registros de um CSV (multipart, campo `arquivo`; exige login) |
| GET | `/api/auth/microsoft` | Inicia a conexão com o OneDrive: devolve `{ "url": ... }` para abrir a tela da Microsoft (exige login; 501 sem credenciais) |
| GET | `/api/auth/microsoft/callback` | Callback da Microsoft (usa o `state` anti-CSRF; salva a conexão e volta com `#microsoft=conectado` ou `#microsoft=erro`) |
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
redireciona para a tela de login com o erro, e o cadastro por e-mail
responde 409 nomeando o método original.

Login social: o Google só cria conta quando confirma o e-mail como
verificado (`email_verified=true`); com `false` e sem conta existente,
o callback recusa e não cria nada — quem já tem conta entra normalmente
(a identidade já foi provada pelo `sub`). A Apple só envia o e-mail no
primeiro login, então um usuário Apple já cadastrado é reconhecido só
pelo `sub` e entra mesmo sem e-mail no id_token; sem conta existente e
sem e-mail, o callback recusa. O `state` anti-CSRF do OAuth expira em
10 minutos e os expirados não usados são expurgados a cada novo login.

### Paginação de GET /api/registros

Query params opcionais:

- `page`: página, padrão `1`. Valores menores que 1 ou não numéricos retornam 400.
- `limit`: itens por página, padrão `100`, máximo `200`. Fora de 1–200 ou não numérico retorna 400.

Exemplo: `GET /api/registros?q=ana&status=Todos&sort=recentes&page=2&limit=20`

A resposta continua sendo o mesmo array JSON de antes, sem envelope. Os
filtros `q`, `status` e `sort` (`recentes`, `maior-valor`, `menor-valor`,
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
  2 MB e 5000 linhas de dados (acima disso, 413). Arquivo vazio ou sem
  linhas de dados responde 400.
- O cabeçalho é mapeado pelo nome da coluna (qualquer ordem, sem
  diferenciar maiúsculas/minúsculas). Colunas obrigatórias: `Nome`,
  `E-mail`, `Telefone`, `Valor (R$)` e `Status` (coluna faltando responde
  400 nomeando a coluna). `ID` e `Data de Cadastro`, quando presentes
  (arquivo exportado pelo próprio app), são ignoradas: o registro ganha
  ID novo e data atual.
- Cada linha passa pelas mesmas regras do cadastro manual. Linhas
  inválidas são puladas e reportadas; as válidas são importadas numa
  única transação (se a inserção falhar, nada é importado). E-mail já
  cadastrado para o usuário — no banco ou repetido no próprio arquivo —
  é erro da linha, não duplicata silenciosa.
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
Valor aceita o formato pt-BR (`1.234,56`) ou simples (`1234.56`).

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
