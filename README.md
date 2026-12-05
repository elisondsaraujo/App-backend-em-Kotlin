# App-backend-em-Kotlin

Backend em Kotlin com Ktor e SQLite (VendaFlow).

Produção: https://app-backend-em-kotlin-production.up.railway.app

## Estrutura

```
.
├── build.gradle.kts
├── settings.gradle.kts
├── Dockerfile
├── rall.json
└── src/
    └── main/
        ├── kotlin/com/vendaflow/
        │   ├── Application.kt  # servidor Ktor e rotas /api
        │   ├── Database.kt     # SQLite (registros, resumo, CSV)
        │   ├── Validacao.kt    # validação de RegistroInput
        │   ├── Paginacao.kt    # paginação de GET /api/registros
        │   └── CsvUtils.kt     # escape de células do CSV
        └── resources/static/index.html  # frontend servido em /
```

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
- `DB_PATH` (padrão `vendaflow.db`): aponte para um volume para persistir os dados no Railway.
- `GET /health` para healthcheck. Responde `{"status": "ok"}`.

O banco começa vazio: não há dados de exemplo. Cadastre seus clientes reais
pela interface (aba Novo Cadastro) — os registros ficam salvos no SQLite.

## Endpoints

| Método | Rota | Descrição |
| --- | --- | --- |
| GET | `/health` | Healthcheck |
| GET | `/` | Frontend (index.html) |
| GET | `/api/resumo` | Resumo do dashboard |
| GET | `/api/registros` | Lista registros (ver paginação abaixo) |
| POST | `/api/registros` | Cria um registro |
| PUT | `/api/registros/{id}` | Atualiza um registro |
| DELETE | `/api/registros/{id}` | Exclui um registro |
| GET | `/api/exportar-csv` | Exporta todos os registros em CSV |

### Paginação de GET /api/registros

Query params opcionais:

- `page`: página, padrão `1`. Valores menores que 1 ou não numéricos retornam 400.
- `limit`: itens por página, padrão `100`, máximo `200`. Fora de 1–200 ou não numérico retorna 400.

Exemplo: `GET /api/registros?q=ana&status=Todos&sort=recentes&page=2&limit=20`

A resposta continua sendo o mesmo array JSON de antes, sem envelope. Os
filtros `q`, `status` e `sort` (`recentes`, `maior-valor`, `menor-valor`,
`nome-az`) continuam iguais. A exportação de CSV não é paginada e continua
trazendo todos os registros.
