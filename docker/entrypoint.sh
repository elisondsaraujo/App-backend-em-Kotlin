#!/bin/sh
# Entrypoint do Vendi (item 30 da auditoria).
#
# O volume do Railway é montado como root (0:0, modo 0755) quando o
# container sobe — o `chown` feito no build NÃO se aplica a ele. Por isso
# o entrypoint começa como root só para assumir o volume e depois derruba
# os privilégios com `setpriv` (util-linux, presente na imagem base)
# antes de executar o app: o processo do servidor nunca roda como root.
# Sem esse passo, um `USER vendi` direto no Dockerfile deixaria o app sem
# conseguir escrever em /data/vendaflow.db (o banco de produção).
#
# Se o container já começa como não-root (ex.: `docker run --user`), o
# chown é pulado e o app executa direto. Sem volume montado (dev local),
# não há nada para assumir.
set -eu

if [ "$(id -u)" = "0" ]; then
    if [ -d /data ]; then
        # Só o volume: os arquivos do app já são do vendi (COPY --chown).
        chown -R vendi:vendi /data
    fi
    exec setpriv --reuid=vendi --regid=vendi --clear-groups "$@"
fi

exec "$@"
