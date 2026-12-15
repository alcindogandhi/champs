package io.github.alcindogandhi.champs.data

import io.github.alcindogandhi.champs.Fixtures
import io.github.alcindogandhi.champs.data.remote.EspnClient
import io.github.alcindogandhi.champs.domain.PhaseKind
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

class EspnDataSourceTest {

    @get:Rule
    val folder = TemporaryFolder()

    // O interceptor roda em várias threads (os meses são baixados em paralelo).
    private val requests = CopyOnWriteArrayList<String>()

    /** ESPN falsa: sem data → datas da temporada; mês → temporada inteira; dia → placar do dia alterado. */
    private fun dataSource(): EspnDataSource {
        val season = Fixtures.read("season_bra1_2026.json")
        val seasonDates = Fixtures.read("scoreboard_bra1_month.json")
        // No placar do dia, o Athletico (mandante) marcou mais um: 5 x 2 em vez de 4 x 2.
        val day = Fixtures.read("scoreboard_bra1_day.json")
            .replace("\"homeAway\":\"home\",\"winner\":true,\"form\":\"VDDDE\",\"score\":\"4\"", "\"homeAway\":\"home\",\"winner\":true,\"form\":\"VDDDE\",\"score\":\"5\"")
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            requests += url.toString()
            val dates = url.queryParameter("dates")
            val body = when (dates?.length) {
                null -> seasonDates
                6 -> season
                else -> day
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return EspnDataSource(
            EspnClient(http, folder.newFolder("espn")),
            zone = { ZoneId.of("America/Sao_Paulo") },
            // 25/11, 19:00 em São Paulo (17:00 em Nova York): um único dia da ESPN cobre os jogos ao vivo.
            now = { Instant.parse("2026-11-25T22:00:00Z") },
        )
    }

    /**
     * ESPN falsa da Copa Intercontinental 2026: sem data → as datas que a ESPN informa (01/09/2026 a
     * 31/05/2027); mês → só os jogos daquele mês, da temporada gravada.
     */
    private fun intercontinentalSource(): EspnDataSource {
        val season = Fixtures.json.parseToJsonElement(Fixtures.read("season_intercontinental_2026.json")).jsonObject
        val seasonDates = """{"leagues":[{"season":{"year":2026,"startDate":"2026-09-01T04:00Z","endDate":"2027-06-01T03:59Z"}}],"events":[]}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            requests += url.toString()
            val body = url.queryParameter("dates")?.let { month ->
                val prefix = "${month.take(4)}-${month.drop(4)}"
                val events = season.getValue("events").jsonArray
                    .filter { it.jsonObject.getValue("date").jsonPrimitive.content.startsWith(prefix) }
                JsonObject(season + ("events" to JsonArray(events))).toString()
            } ?: seasonDates
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return EspnDataSource(
            EspnClient(http, folder.newFolder("espn-intercontinental")),
            zone = { ZoneId.of("America/Sao_Paulo") },
            now = { Instant.parse("2026-12-14T22:00:00Z") },
        )
    }

    @Test
    fun `intercontinental busca o mes anterior ao inicio informado pela ESPN`() = runTest {
        val season = intercontinentalSource().season("fifa.intercontinental_cup").last().data

        assertTrue(requests.joinToString("\n"), requests.any { it.contains("dates=202608&") })
        // A 1ª fase (Auckland FC x Al Ahli, 26/08) fica antes de 01/09.
        assertTrue(season.matches.any { it.id == "401909659" })
        assertEquals(listOf("first-round", "second-round", "playoff", "final"), season.phases.map { it.slug })
        assertTrue(season.phases.all { it.kind == PhaseKind.KNOCKOUT })
        // Duas partidas na 2ª fase, cada uma um confronto.
        assertEquals(2, season.phases[1].ties.size)
    }

    @Test
    fun `atualizacao ao vivo baixa so o placar do dia e aplica sobre a temporada em cache`() = runTest {
        val source = dataSource()
        val before = source.season("bra.1").last().data
        assertEquals(4, before.matches.first { it.id == "401841318" }.home.score)
        requests.clear()

        val live = source.seasonLive("bra.1").last().data

        assertEquals(5, live.matches.first { it.id == "401841318" }.home.score)
        // Só o placar de hoje da ESPN; nenhum mês é baixado de novo.
        assertEquals(1, requests.size)
        assertTrue(requests.single().contains("dates=20261125&"))
        assertTrue(requests.all { (Regex("dates=(\\d+)").find(it)?.groupValues?.get(1)?.length ?: 0) == 8 })
        // As rodadas continuam as mesmas.
        assertEquals(before.phases.single().rounds.size, live.phases.single().rounds.size)
    }

    @Test
    fun `vigia de jogos baixa um unico dia da ESPN, no horario de Nova York`() = runTest {
        val source = dataSource()
        // 03/12 às 00:30 UTC é 02/12 às 19:30 em Nova York: a ESPN lista o jogo no dia 02.
        val kickoff = Instant.parse("2026-12-03T00:30:00Z")
        source.matchesOfEspnDay("bra.1", kickoff, force = true).last()
        assertEquals(1, requests.size)
        assertTrue(requests.single().contains("dates=20261202&"))
        requests.clear()
        source.matchesOfEspnDay("bra.1", kickoff, dayOffset = 1, force = true).last()
        assertTrue(requests.single().contains("dates=20261203&"))
    }

    @Test
    fun `forcar a temporada baixa todos os meses de novo`() = runTest {
        val source = dataSource()
        source.season("bra.1").last()
        requests.clear()
        source.season("bra.1", force = true).last()
        assertTrue(requests.joinToString("\n"), requests.count { Regex("dates=\\d{6}&").containsMatchIn(it) } >= 12)
    }
}
