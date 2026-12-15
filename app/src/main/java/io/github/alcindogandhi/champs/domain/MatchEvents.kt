package io.github.alcindogandhi.champs.domain

import java.time.Duration
import java.time.Instant

/**
 * Último estado de um jogo acompanhado, guardado entre uma consulta e outra. [period] e [paused] seguem
 * [MatchStatus]; [redHome] e [redAway] são os cartões vermelhos já avisados de cada time.
 */
data class LastSeen(
    val state: MatchState,
    val home: Int?,
    val away: Int?,
    val period: Int = 0,
    val paused: Boolean = false,
    val redHome: Int = 0,
    val redAway: Int = 0,
)

sealed interface MatchEvent {
    data object Started : MatchEvent

    /**
     * Gol de [teamId]; [home] × [away] é o placar logo depois desse gol (vários gols numa mesma consulta saem
     * com os placares parciais, em ordem). [goal] traz autor e minuto, se a ESPN informou.
     */
    data class GoalScored(val teamId: String, val home: Int, val away: Int, val goal: Goal?) : MatchEvent

    /**
     * Cartão vermelho para [teamId], o [number]º do time no jogo, com o placar do momento; [card] traz jogador
     * e minuto, se informados.
     */
    data class RedCard(val teamId: String, val number: Int, val home: Int?, val away: Int?, val card: Card?) : MatchEvent

    /** Fim do período [period] (1: intervalo; 2: fim do tempo normal, antes da prorrogação; 3; 4). */
    data class PeriodEnded(val period: Int, val home: Int?, val away: Int?) : MatchEvent

    /** Começo do período [period] (2: 2º tempo; 3 e 4: prorrogação; 5: pênaltis). O 1º é [Started]. */
    data class PeriodStarted(val period: Int, val home: Int?, val away: Int?) : MatchEvent

    /** Apito final, com o placar e, se houve, os pênaltis. */
    data class Finished(val home: Int?, val away: Int?, val homeShootout: Int?, val awayShootout: Int?) : MatchEvent
}

/** Consulta que contradiz o último estado visto: provavelmente uma resposta atrasada da ESPN. */
enum class Regression {
    /** O jogo em andamento "volta" a não ter começado, ou a um período anterior. Nunca é real: a consulta é descartada. */
    STATE,

    /** O placar diminui. Pode ser gol anulado; só vale se a consulta seguinte confirmar. */
    SCORE,
}

object MatchEvents {

    /**
     * Avisos a mandar comparando o último estado visto com o atual, nesta ordem:
     * - início: o jogo estava agendado (ou adiado) e agora está em andamento;
     * - começo de período: o jogo sai de uma pausa ou passa a um período seguinte (2º tempo, prorrogação, pênaltis);
     * - gols e cartões vermelhos novos, enquanto o jogo está em andamento ou logo ao terminar;
     * - fim de período: o jogo entra numa pausa (intervalo, fim do tempo normal antes da prorrogação);
     * - fim de jogo: estava em andamento e terminou.
     * Um jogo inteiro perdido entre duas consultas não gera avisos atrasados. Placar que diminui (gol anulado)
     * só atualiza o estado, sem aviso.
     */
    fun detect(previous: LastSeen, current: Match): List<MatchEvent> {
        val events = mutableListOf<MatchEvent>()
        val state = current.status.state
        val wasPending = previous.state == MatchState.SCHEDULED || previous.state == MatchState.POSTPONED
        if (state == MatchState.LIVE && wasPending) events += MatchEvent.Started

        val wasLive = previous.state == MatchState.LIVE
        val home = current.home.score
        val away = current.away.score
        val status = current.status
        // Funciona quer a ESPN avance o período já no intervalo, quer só na volta: o fim usa o período que
        // estava em jogo, e o começo, o período atual. Sem período conhecido (ge), não há esses avisos.
        val periodStarted = wasLive && state == MatchState.LIVE && !status.paused && previous.period > 0 &&
            (previous.paused || status.period > previous.period)
        if (periodStarted && status.period in 2..5) events += MatchEvent.PeriodStarted(status.period, home, away)

        val countsPlays = state == MatchState.LIVE || state == MatchState.FINISHED && wasLive
        if (countsPlays) {
            events += goals(previous, current)
            events += redCards(previous, current)
        }

        val periodEnded = wasLive && state == MatchState.LIVE && status.paused && !previous.paused
        val ended = previous.period.takeIf { it > 0 } ?: status.period
        if (periodEnded && ended in 1..4) events += MatchEvent.PeriodEnded(ended, home, away)

        if (wasLive && state == MatchState.FINISHED) {
            events += MatchEvent.Finished(home, away, current.home.shootout, current.away.shootout)
        }
        return events
    }

    private fun goals(previous: LastSeen, current: Match): List<MatchEvent> {
        val home = current.home.score ?: return emptyList()
        val away = current.away.score ?: return emptyList()
        val newHome = (home - (previous.home ?: 0)).coerceAtLeast(0)
        val newAway = (away - (previous.away ?: 0)).coerceAtLeast(0)
        if (newHome == 0 && newAway == 0) return emptyList()

        // Os gols novos são os que vêm depois dos já vistos de cada time no resumo (não os últimos: o resumo
        // pode ainda não ter o gol novo, e o último seria o anterior). Mantém a ordem cronológica entre os dois.
        val homeId = current.home.team.id
        val awayId = current.away.team.id
        val indexed = current.goals.withIndex()
        val homeGoals = indexed.filter { it.value.teamId == homeId }.drop(previous.home ?: 0).take(newHome)
        val awayGoals = indexed.filter { it.value.teamId == awayId }.drop(previous.away ?: 0).take(newAway)
        val known = (homeGoals + awayGoals).sortedBy { it.index }.map { it.value }
        // Placar parcial a cada gol, a partir do último placar visto.
        val events = mutableListOf<MatchEvent>()
        var runningHome = previous.home ?: 0
        var runningAway = previous.away ?: 0
        fun scored(teamId: String, goal: Goal?) {
            if (teamId == homeId) runningHome++ else runningAway++
            events += MatchEvent.GoalScored(teamId, runningHome, runningAway, goal)
        }
        known.forEach { scored(it.teamId, it) }
        // Gols sem detalhe no resumo ainda: avisa mesmo assim, sem autor.
        repeat(newHome - homeGoals.size) { scored(homeId, null) }
        repeat(newAway - awayGoals.size) { scored(awayId, null) }
        return events
    }

    /** Vermelhos que vêm depois dos já avisados de cada time; o resumo é a única fonte deles. */
    private fun redCards(previous: LastSeen, current: Match): List<MatchEvent> {
        val homeId = current.home.team.id
        val awayId = current.away.team.id
        val indexed = current.redCards.withIndex()
        fun newOf(teamId: String, seen: Int) = indexed.filter { it.value.teamId == teamId }
            .mapIndexed { n, card -> Triple(card.index, n + 1, card.value) }
            .drop(seen)
        val cards = newOf(homeId, previous.redHome) + newOf(awayId, previous.redAway)
        return cards.sortedBy { it.first }.map { (_, number, card) ->
            MatchEvent.RedCard(card.teamId, number, current.home.score, current.away.score, card)
        }
    }

    /** Vermelhos de cada time a guardar: nunca diminui, para uma resposta atrasada não repetir o aviso. */
    fun redCount(previous: Int, current: Match, teamId: String): Int =
        maxOf(previous, current.redCards.count { it.teamId == teamId })

    /**
     * A ESPN às vezes devolve uma resposta atrasada: o jogo em andamento aparece como agendado, ou com um placar
     * anterior. Gravada como estado novo, ela faria a consulta seguinte avisar de novo o início e os gols.
     */
    fun regression(previous: LastSeen, current: Match): Regression? {
        if (previous.state != MatchState.LIVE) return null
        val state = current.status.state
        if (state == MatchState.SCHEDULED || state == MatchState.POSTPONED) return Regression.STATE
        // Período que volta (2º tempo que vira 1º) é resposta atrasada: repetiria o aviso de começo do período.
        if (state == MatchState.LIVE && current.status.period in 1 until previous.period) return Regression.STATE
        val home = current.home.score ?: return null
        val away = current.away.score ?: return null
        val lower = home < (previous.home ?: 0) || away < (previous.away ?: 0)
        return if (lower) Regression.SCORE else null
    }

    private val EARLY = Duration.ofMinutes(2)
    private val WINDOW = Duration.ofHours(4)
    private val LIVE_LIMIT = Duration.ofHours(6)

    /**
     * Jogo que precisa ser consultado agora: a partir de 2 min antes do início e até 4 h depois
     * (6 h se ainda está em andamento, para prorrogação, pênaltis ou atrasos).
     */
    fun isDue(kickoff: Instant?, lastState: MatchState, now: Instant): Boolean {
        if (kickoff == null) return lastState == MatchState.LIVE
        if (now < kickoff.minus(EARLY)) return false
        val limit = if (lastState == MatchState.LIVE) LIVE_LIMIT else WINDOW
        return now <= kickoff.plus(limit)
    }

    /**
     * Espera até a próxima consulta: curta com a bola rolando, maior antes do apito inicial e no intervalo
     * (quando não há gol a perder). Com [batterySaver], tudo fica mais espaçado.
     */
    fun pollInterval(matches: List<Match>, batterySaver: Boolean): Duration {
        val ballRolling = matches.any { it.status.state == MatchState.LIVE && !it.status.halftime && !it.status.paused }
        return when {
            ballRolling && batterySaver -> Duration.ofMinutes(2)
            ballRolling -> Duration.ofSeconds(30)
            batterySaver -> Duration.ofMinutes(3)
            else -> Duration.ofMinutes(1)
        }
    }

    /** Quando começar a consultar um jogo agendado. */
    fun watchStart(kickoff: Instant): Instant = kickoff.minus(EARLY)
}
