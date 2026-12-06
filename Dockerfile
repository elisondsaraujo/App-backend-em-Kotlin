FROM gradle:8.14-jdk17 AS build
WORKDIR /app
COPY build.gradle.kts settings.gradle.kts ./
COPY src ./src
RUN gradle installDist --no-daemon

FROM eclipse-temurin:17-jre
# Item 30 — o servidor roda como usuário não-root (vendi, uid 1000).
#
# SEM `USER` de propósito: o volume do Railway é montado como root (0:0,
# modo 0755) quando o container sobe, e um `chown` feito no build NÃO se
# aplica a ele — um `USER vendi` direto deixaria o app sem conseguir
# escrever em /data/vendaflow.db (o banco de produção) e o deploy
# quebraria. Em vez disso, o entrypoint começa como root só para assumir
# o volume (`chown -R /data`) e depois derruba os privilégios com
# `setpriv` (util-linux, presente na imagem base) ANTES de executar o
# app: o processo do servidor nunca roda como root. Os arquivos do app
# já são copiados com o dono certo (`--chown=vendi:vendi`).
RUN groupadd -r vendi && useradd -r -g vendi -d /app vendi \
    && apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build --chown=vendi:vendi /app/build/install/vendaflow-sqlite/ ./
COPY docker/entrypoint.sh /usr/local/bin/entrypoint.sh
RUN chmod +x /usr/local/bin/entrypoint.sh
# Flags JVM: respeita o limite de RAM do container (o launcher gerado
# pelo Gradle honra JAVA_OPTS) e limita o heap a 75% da memória do
# container. `+UseContainerSupport` já é padrão no JDK 17, mas fica
# explícito para o comportamento não depender da versão do JDK.
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"
EXPOSE 8080
# HEALTHCHECK no /health (que checa o banco desde o item 31): o Railway
# também usa /health como healthcheck do deploy (railway.json).
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${PORT:-8080}/health" || exit 1
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
CMD ["./bin/vendaflow-sqlite"]
