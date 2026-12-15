package io.github.alcindogandhi.champs.domain

import io.github.alcindogandhi.champs.Fixtures
import io.github.alcindogandhi.champs.data.remote.EspnMapper
import io.github.alcindogandhi.champs.data.remote.ScoreboardDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MatchEventsTest {

    private val flamengo = Team("819", "Flamengo")
    private val palmeiras = Team("2029", "Palmeiras")

    private fun match(state: MatchState, home: Int?, away: Int?, goals: List<Goal> = emptyList()) = Match(
        id = "1",
        competitionSlug = "bra.1",
        date = Instant.parse("2026-11-25T22:00:00Z"),
        status = MatchStatus(state),
        home = MatchSide(flamengo, home),
        away = MatchSide(palmeiras, away),
        goals = goals,
    )

    @Test
    fun `inicio do jogo`() {
        val events = MatchEvents.detect(LastSeen(MatchState.SCHEDULED, null, null), match(MatchState.LIVE, 0, 0))
        assertEquals(listOf(MatchEvent.Started), events)
    }

    @Test
    fun `nada muda, nada avisa`() {
        assertTrue(MatchEvents.detect(LastSeen(MatchState.LIVE, 1, 0), match(MatchState.LIVE, 1, 0)).isEmpty())
        assertTrue(MatchEvents.detect(LastSeen(MatchState.SCHEDULED, null, null), match(MatchState.SCHEDULED, null, null)).isEmpty())
    }

    @Test
    fun `gol com autor e minuto`() {
        val goal = Goal("2029", "67'", "Vitor Roque")
        val events = MatchEvents.detect(
            LastSeen(MatchState.LIVE, 1, 0),
            match(MatchState.LIVE, 1, 1, listOf(Goal("819", "10'", "Pedro"), goal)),
        )
        assertEquals(listOf(MatchEvent.GoalScored("2029", 1, 1, goal)), events)
    }

    @Test
    fun `inicio e gol na mesma consulta, gols de dois times em ordem`() {
        val g1 = Goal("819", "3'", "Pedro")
        val g2 = Goal("2029", "5'", "Estêvão")
        val events = MatchEvents.detect(
            LastSeen(MatchState.SCHEDULED, null, null),
            match(MatchState.LIVE, 1, 1, listOf(g1, g2)),
        )
        assertEquals(
            listOf(MatchEvent.Started, MatchEvent.GoalScored("819", 1, 0, g1), MatchEvent.GoalScored("2029", 1, 1, g2)),
            events,
        )
    }

    @Test
    fun `gol ainda sem detalhe avisa sem autor`() {
        val events = MatchEvents.detect(LastSeen(MatchState.LIVE, 0, 0), match(MatchState.LIVE, 1, 0))
        assertEquals(listOf(MatchEvent.GoalScored("819", 1, 0, null)), events)
    }

    @Test
    fun `gol novo ainda fora do resumo nao repete o autor do gol anterior`() {
        // América 2 x 0 Pumas (Liga MX Feminina, 14/12/2026): o placar mudou antes de o resumo trazer o gol dos 74'.
        val first = Goal("819", "67'", "Pedro")
        val events = MatchEvents.detect(LastSeen(MatchState.LIVE, 1, 0), match(MatchState.LIVE, 2, 0, listOf(first)))
        assertEquals(listOf(MatchEvent.GoalScored("819", 2, 0, null)), events)
        // Quando o resumo alcança o placar, o gol novo é o que vem depois dos já vistos.
        val second = Goal("819", "74'", "Bruno Henrique")
        val caughtUp = MatchEvents.detect(LastSeen(MatchState.LIVE, 1, 0), match(MatchState.LIVE, 2, 0, listOf(first, second)))
        assertEquals(listOf(MatchEvent.GoalScored("819", 2, 0, second)), caughtUp)
    }

    @Test
    fun `resposta atrasada da ESPN e reconhecida`() {
        val live = LastSeen(MatchState.LIVE, 1, 0)
        assertEquals(Regression.STATE, MatchEvents.regression(live, match(MatchState.SCHEDULED, null, null)))
        assertEquals(Regression.STATE, MatchEvents.regression(live, match(MatchState.POSTPONED, null, null)))
        assertEquals(Regression.SCORE, MatchEvents.regression(live, match(MatchState.LIVE, 0, 0)))
        assertEquals(Regression.SCORE, MatchEvents.regression(live, match(MatchState.FINISHED, 0, 0)))
        // Avanços normais não são retrocesso.
        assertEquals(null, MatchEvents.regression(live, match(MatchState.LIVE, 1, 0)))
        assertEquals(null, MatchEvents.regression(live, match(MatchState.LIVE, 2, 0)))
        assertEquals(null, MatchEvents.regression(live, match(MatchState.FINISHED, 1, 0)))
        assertEquals(null, MatchEvents.regression(LastSeen(MatchState.SCHEDULED, null, null), match(MatchState.LIVE, 0, 0)))
        // Período que volta é resposta atrasada; período seguinte, não.
        assertEquals(Regression.STATE, MatchEvents.regression(seen(2, home = 1), live(1, home = 1)))
        assertEquals(null, MatchEvents.regression(seen(1, home = 1), live(2, home = 1)))
    }

    @Test
    fun `gol no fim do jogo avisa, jogo inteiro perdido nao`() {
        val goal = Goal("819", "90'+3'", "Bruno Henrique")
        val goals = listOf(Goal("819", "12'", "Pedro"), Goal("2029", "40'", "Vitor Roque"), goal)
        val lastMinute = MatchEvents.detect(LastSeen(MatchState.LIVE, 1, 1), match(MatchState.FINISHED, 2, 1, goals))
        assertEquals(listOf(MatchEvent.GoalScored("819", 2, 1, goal), MatchEvent.Finished(2, 1, null, null)), lastMinute)
        val missed = MatchEvents.detect(LastSeen(MatchState.SCHEDULED, null, null), match(MatchState.FINISHED, 3, 0))
        assertTrue(missed.isEmpty())
    }

    @Test
    fun `gol anulado nao avisa`() {
        assertTrue(MatchEvents.detect(LastSeen(MatchState.LIVE, 2, 0), match(MatchState.LIVE, 1, 0)).isEmpty())
    }

    private fun live(period: Int, paused: Boolean = false, home: Int = 0, away: Int = 0, reds: List<Card> = emptyList()) =
        match(MatchState.LIVE, home, away).copy(
            status = MatchStatus(MatchState.LIVE, period = period, paused = paused, halftime = paused && period <= 2),
            redCards = reds,
        )

    private fun seen(period: Int, paused: Boolean = false, home: Int = 0, away: Int = 0, redHome: Int = 0, redAway: Int = 0) =
        LastSeen(MatchState.LIVE, home, away, period, paused, redHome, redAway)

    @Test
    fun `intervalo e 2o tempo, avance a ESPN o periodo no intervalo ou so na volta`() {
        val halftime = listOf(MatchEvent.PeriodEnded(1, 1, 0))
        assertEquals(halftime, MatchEvents.detect(seen(1, home = 1), live(1, paused = true, home = 1)))
        assertEquals(halftime, MatchEvents.detect(seen(1, home = 1), live(2, paused = true, home = 1)))
        val secondHalf = listOf(MatchEvent.PeriodStarted(2, 1, 0))
        assertEquals(secondHalf, MatchEvents.detect(seen(1, paused = true, home = 1), live(2, home = 1)))
        assertEquals(secondHalf, MatchEvents.detect(seen(2, paused = true, home = 1), live(2, home = 1)))
        // Intervalo inteiro entre duas consultas: só o começo do 2º tempo.
        assertEquals(secondHalf, MatchEvents.detect(seen(1, home = 1), live(2, home = 1)))
        // Nada muda, nada avisa.
        assertTrue(MatchEvents.detect(seen(2), live(2)).isEmpty())
        assertTrue(MatchEvents.detect(seen(1, paused = true), live(1, paused = true)).isEmpty())
    }

    @Test
    fun `prorrogacao e penaltis`() {
        assertEquals(listOf(MatchEvent.PeriodEnded(2, 1, 1)), MatchEvents.detect(seen(2, home = 1, away = 1), live(2, paused = true, home = 1, away = 1)))
        assertEquals(listOf(MatchEvent.PeriodStarted(3, 1, 1)), MatchEvents.detect(seen(2, paused = true, home = 1, away = 1), live(3, home = 1, away = 1)))
        assertEquals(listOf(MatchEvent.PeriodEnded(3, 1, 1)), MatchEvents.detect(seen(3, home = 1, away = 1), live(3, paused = true, home = 1, away = 1)))
        assertEquals(listOf(MatchEvent.PeriodStarted(4, 1, 1)), MatchEvents.detect(seen(3, paused = true, home = 1, away = 1), live(4, home = 1, away = 1)))
        assertEquals(listOf(MatchEvent.PeriodStarted(5, 1, 1)), MatchEvents.detect(seen(4, home = 1, away = 1), live(5, home = 1, away = 1)))
    }

    @Test
    fun `fim de jogo com placar e penaltis`() {
        val final = match(MatchState.FINISHED, 0, 0).let { it.copy(home = it.home.copy(shootout = 4), away = it.away.copy(shootout = 5)) }
        assertEquals(listOf(MatchEvent.Finished(0, 0, 4, 5)), MatchEvents.detect(seen(5), final))
        assertEquals(listOf(MatchEvent.Finished(2, 1, null, null)), MatchEvents.detect(seen(2, home = 2, away = 1), match(MatchState.FINISHED, 2, 1)))
        // Jogo inteiro perdido entre duas consultas: nenhum aviso atrasado.
        assertTrue(MatchEvents.detect(LastSeen(MatchState.SCHEDULED, null, null), match(MatchState.FINISHED, 2, 1)).isEmpty())
    }

    @Test
    fun `sem periodo informado (ge ou estado antigo) nao inventa avisos de periodo`() {
        assertTrue(MatchEvents.detect(LastSeen(MatchState.LIVE, 0, 0), live(0)).isEmpty())
        // Estado gravado antes desta versão (período 0) e o jogo já no 2º tempo.
        assertTrue(MatchEvents.detect(LastSeen(MatchState.LIVE, 0, 0), live(2)).isEmpty())
    }

    @Test
    fun `cartao vermelho avisa uma vez`() {
        val first = Card("2029", "31'", "Gustavo Gómez")
        val second = Card("2029", "82'", "Murilo")
        assertEquals(
            listOf(MatchEvent.RedCard("2029", 1, 1, 0, first)),
            MatchEvents.detect(seen(1, home = 1), live(1, home = 1, reds = listOf(first))),
        )
        // Já avisado o primeiro, só o segundo.
        assertEquals(
            listOf(MatchEvent.RedCard("2029", 2, 1, 0, second)),
            MatchEvents.detect(seen(2, home = 1, redAway = 1), live(2, home = 1, reds = listOf(first, second))),
        )
        // Resposta atrasada sem o cartão: a contagem guardada não diminui, então ele não é avisado de novo.
        val stale = live(2, home = 1)
        assertEquals(1, MatchEvents.redCount(1, stale, "2029"))
        assertTrue(MatchEvents.detect(seen(2, home = 1, redAway = 1), live(2, home = 1, reds = listOf(first))).isEmpty())
    }

    @Test
    fun `cartoes vermelhos do scoreboard real`() {
        // São Paulo x Corinthians: dois vermelhos do mesmo time (31' e 82').
        val real = EspnMapper.matches(Fixtures.decode<ScoreboardDto>("scoreboard_bra1_month.json"), "bra.1")
            .first { it.id == "401841298" }
        assertEquals(listOf("31'" to "Matheus Pereira", "82'" to "Yuri Alberto"), real.redCards.map { it.clock to it.player })
        val team = real.redCards.first().teamId
        val previous = if (team == real.home.team.id) seen(2, redHome = 1) else seen(2, redAway = 1)
        val events = MatchEvents.detect(previous, real.copy(status = MatchStatus(MatchState.LIVE, period = 2)))
            .filterIsInstance<MatchEvent.RedCard>()
        assertEquals(listOf(2 to "Yuri Alberto"), events.map { it.number to it.card?.player })
    }

    @Test
    fun `gols do scoreboard real`() {
        // Athletico-PR 4 x 2 Remo: visto pela última vez 2 x 1, terminou 4 x 2 logo depois.
        val real = EspnMapper.matches(Fixtures.decode<ScoreboardDto>("scoreboard_bra1_day.json"), "bra.1")
            .first { it.id == "401841318" }
        assertEquals(6, real.goals.size)
        val events = MatchEvents.detect(LastSeen(MatchState.LIVE, 2, 1), real)
        val goals = events.filterIsInstance<MatchEvent.GoalScored>()
        assertEquals(listOf("Leozinho", "Jorge Rivaldo", "Antonio Galeano"), goals.map { it.goal?.scorer })
        assertEquals(listOf("68'", "84'", "90'"), goals.map { it.goal?.clock })
        // Cada aviso com o placar parcial daquele gol.
        assertEquals(listOf(3 to 1, 4 to 1, 4 to 2), goals.map { it.home to it.away })
    }

    @Test
    fun `intervalo entre consultas`() {
        val rolling = match(MatchState.LIVE, 0, 0)
        val halftime = rolling.copy(status = MatchStatus(MatchState.LIVE, halftime = true))
        val scheduled = match(MatchState.SCHEDULED, null, null)
        assertEquals(java.time.Duration.ofSeconds(30), MatchEvents.pollInterval(listOf(scheduled, rolling), batterySaver = false))
        assertEquals(java.time.Duration.ofMinutes(1), MatchEvents.pollInterval(listOf(halftime, scheduled), batterySaver = false))
        assertEquals(java.time.Duration.ofMinutes(1), MatchEvents.pollInterval(emptyList(), batterySaver = false))
        assertEquals(java.time.Duration.ofMinutes(2), MatchEvents.pollInterval(listOf(rolling), batterySaver = true))
        assertEquals(java.time.Duration.ofMinutes(3), MatchEvents.pollInterval(listOf(halftime), batterySaver = true))
    }

    @Test
    fun `janela de consulta`() {
        val kickoff = Instant.parse("2026-11-25T22:00:00Z")
        assertFalse(MatchEvents.isDue(kickoff, MatchState.SCHEDULED, kickoff.minusSeconds(5 * 60)))
        assertTrue(MatchEvents.isDue(kickoff, MatchState.SCHEDULED, kickoff.minusSeconds(60)))
        assertTrue(MatchEvents.isDue(kickoff, MatchState.LIVE, kickoff.plusSeconds(5 * 3600)))
        assertFalse(MatchEvents.isDue(kickoff, MatchState.SCHEDULED, kickoff.plusSeconds(5 * 3600)))
        assertFalse(MatchEvents.isDue(kickoff, MatchState.LIVE, kickoff.plusSeconds(7 * 3600)))
    }
}
