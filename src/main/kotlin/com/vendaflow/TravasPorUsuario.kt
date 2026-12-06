package com.vendaflow

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Um [Mutex] por chave (aqui: por usuário), com limpeza das entradas
 * sem uso (item 25).
 *
 * O lock global anterior serializava a renovação do refresh da
 * Microsoft de TODOS os usuários — e segurava um HTTP dentro. Com o
 * lock por usuário, a renovação de um usuário não bloqueia a de outro
 * nem as demais rotas; a do MESMO usuário continua serializada (sem a
 * corrida do refresh que a fase do OneDrive corrigiu).
 *
 * Limpeza: cada trava conta quantas corrotinas a têm referenciada
 * (`emUso`: quem espera o lock + quem o tem). Quem solta e vê o
 * contador chegar a zero remove a entrada do mapa — sem isso, um
 * usuário novo por dia faria o mapa crescer sem fim. O contador é
 * incrementado ANTES de esperar o lock e decrementado DEPOIS de
 * soltar, então a remoção só acontece quando ninguém mais usa a trava.
 *
 * Corrida na remoção: `computeIfAbsent` e o incremento não são
 * atômicos juntos — uma corrotina pode pegar a trava antiga do mapa
 * um instante antes de outra removê-la ao zerar o contador. Por isso,
 * depois de adquirir o lock, a corrotina confere se a trava que ela
 * tem AINDA é a do mapa (`travas[chave] === trava`); se não for,
 * solta e tenta de novo com a trava atual — sem essa checagem, duas
 * corrotinas do mesmo usuário poderiam entrar na seção crítica ao
 * mesmo tempo, uma na trava velha e outra na nova.
 */
class TravasPorUsuario {
    private class Trava(val mutex: Mutex = Mutex()) {
        val emUso = AtomicInteger(0)
    }

    private val travas = ConcurrentHashMap<Long, Trava>()

    suspend fun <T> comTrava(chave: Long, bloco: suspend () -> T): T {
        while (true) {
            val trava = travas.computeIfAbsent(chave) { Trava() }
            trava.emUso.incrementAndGet()
            trava.mutex.lock()
            try {
                // Trava velha (removida do mapa enquanto esta corrotina
                // esperava)? Solta e tenta de novo com a trava atual.
                if (travas[chave] !== trava) continue
                return bloco()
            } finally {
                trava.mutex.unlock()
                if (trava.emUso.decrementAndGet() == 0) travas.remove(chave, trava)
            }
        }
    }

    /** Quantas travas estão guardadas — usado pelos testes. */
    fun tamanho(): Int = travas.size
}
