package io.github.alcindogandhi.champs.data

import io.github.alcindogandhi.champs.catalog.CompetitionCatalog
import io.github.alcindogandhi.champs.data.remote.Body
import io.github.alcindogandhi.champs.data.remote.EspnClient
import io.github.alcindogandhi.champs.data.remote.EspnClient.Companion.localeQuery
import io.github.alcindogandhi.champs.data.remote.EspnClient.Companion.SITE
import io.github.alcindogandhi.champs.data.remote.EspnClient.Companion.STANDINGS
import io.github.alcindogandhi.champs.data.remote.EspnMapper
import io.github.alcindogandhi.champs.data.remote.LeadersDto
import io.github.alcindogandhi.champs.data.remote.ScheduleDto
import io.github.alcindogandhi.champs.data.remote.ScoreboardDto
import io.github.alcindogandhi.champs.data.remote.StandingsDto
import io.github.alcindogandhi.champs.data.remote.SummaryDto
import io.github.alcindogandhi.champs.data.remote.TeamsDto
import io.github.alcindogandhi.champs.domain.Match
import io.github.alcindogandhi.champs.domain.MatchDetail
import io.github.alcindogandhi.champs.domain.MatchState
import io.github.alcindogandhi.champs.domain.Scorer
import io.github.alcindogandhi.champs.domain.Season
import io.github.alcindogandhi.champs.domain.SeasonBuilder
import io.github.alcindogandhi.champs.domain.StandingGroup
import io.github.alcindogandhi.champs.domain.Team
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Dado carregado: [fresh] indica que veio da rede agora; senão é o último guardado em cache. */
data class Loaded<T>(val data: T, val fetchedAt: Long, val fresh: Boolean)

data class TeamSchedule(val results: List<Match>, val fixtures: List<Match>)

/**
 * Fonte de dados de futebol. Cada função devolve um fluxo que emite primeiro o que estiver em cache e,
 * se o cache estiver vencido (ou [force] for true), o dado novo da rede. Erros de rede são lançados no fluxo.
 */
interface FootballDataSource {
    fun season(slug: String, force: Boolean = false): Flow<Loaded<Season>>

    /**
     * Temporada com os placares de hoje buscados agora na rede, para atualizar jogos ao vivo. Baixa só os
     * jogos do dia (dezenas de KB) e aplica sobre a temporada em cache, em vez de baixar o mês inteiro.
     */
    fun seasonLive(slug: String): Flow<Loaded<Season>>
    fun standings(slug: String, force: Boolean = false): Flow<Loaded<List<StandingGroup>>>
    fun scorers(slug: String, force: Boolean = false): Flow<Loaded<List<Scorer>>>
    fun matchesOn(slug: String, date: LocalDate, force: Boolean = false): Flow<Loaded<List<Match>>>

    /**
     * Jogos do "dia da ESPN" em que [instant] cai: um único pedido, sem filtrar pelo fuso do aparelho.
     * [dayOffset] pega um dia vizinho (-1, +1). Usado para vigiar jogos acompanhados com o mínimo de dados.
     */
    fun matchesOfEspnDay(slug: String, instant: Instant, dayOffset: Long = 0, force: Boolean = false): Flow<Loaded<List<Match>>>
    fun matchDetail(slug: String, eventId: String, force: Boolean = false): Flow<Loaded<MatchDetail>>
    fun teams(slug: String, force: Boolean = false): Flow<Loaded<List<Team>>>
    fun teamSchedule(slug: String, teamId: String, force: Boolean = false): Flow<Loaded<TeamSchedule>>

    /** Só os próximos jogos do time (resposta pequena), para acompanhar os jogos do time do coração. */
    fun teamFixtures(slug: String, teamId: String, force: Boolean = false): Flow<Loaded<List<Match>>>
    suspend fun clearCache()
}

class EspnDataSource(
    private val client: EspnClient,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Instant = Instant::now,
) : FootballDataSource {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
    }

    private fun <T> resource(
        url: String,
        force: Boolean,
        parse: (String) -> T,
        maxAge: (T?) -> Long,
    ): Flow<Loaded<T>> = flow<Loaded<T>> {
        val cached = client.cached(url)
        val cachedValue = cached?.let { body -> runCatching { parse(body.text) }.getOrNull() }
        if (cached != null && cachedValue != null) emit(Loaded(cachedValue, cached.fetchedAt, false))
        val expired = cached == null || cachedValue == null || client.currentTime() - cached.fetchedAt > maxAge(cachedValue)
        if (force || expired) {
            val body = client.fetch(url)
            emit(Loaded(parse(body.text), body.fetchedAt, true))
        }
    }.flowOn(Dispatchers.Default)

    override fun standings(slug: String, force: Boolean) = resource(
        url = "$STANDINGS/$slug/standings?${localeQuery()}",
        force = force,
        parse = { EspnMapper.standings(json.decodeFromString<StandingsDto>(it), CompetitionCatalog.get(slug)) },
        maxAge = { FIVE_MINUTES },
    )

    override fun scorers(slug: String, force: Boolean) = resource(
        url = "$SITE/$slug/statistics?${localeQuery()}",
        force = force,
        parse = { EspnMapper.scorers(json.decodeFromString<LeadersDto>(it)) },
        maxAge = { ONE_HOUR },
    )

    /**
     * A ESPN agrupa os jogos por dia no horário de Nova York. Um dia no fuso do aparelho cobre dois dias
     * de lá: o anterior, se o aparelho está a leste (Brasil, Europa), ou o seguinte, se está a oeste.
     */
    private fun espnDays(date: LocalDate): List<LocalDate> {
        val instant = date.atStartOfDay(zone()).toInstant()
        val eastOfEspn = zone().rules.getOffset(instant).totalSeconds >= ESPN_ZONE.rules.getOffset(instant).totalSeconds
        return if (eastOfEspn) listOf(date.minusDays(1), date) else listOf(date, date.plusDays(1))
    }

    private fun dayUrl(slug: String, day: LocalDate) = "$SITE/$slug/scoreboard?dates=${day.format(DAY)}&${localeQuery()}"

    override fun matchesOn(slug: String, date: LocalDate, force: Boolean): Flow<Loaded<List<Match>>> {
        val today = LocalDate.now(zone())
        val urls = espnDays(date).map { dayUrl(slug, it) }
        return multi(
            urls = urls,
            force = force,
            maxAge = { if (date == today) THIRTY_SECONDS else TEN_MINUTES },
        ) { bodies ->
            bodies.flatMap { EspnMapper.matches(json.decodeFromString<ScoreboardDto>(it), slug) }
                .distinctBy { it.id }
                .filter { m -> m.date?.atZone(zone())?.toLocalDate() == date }
                .sortedBy { it.date }
        }
    }

    override fun matchesOfEspnDay(slug: String, instant: Instant, dayOffset: Long, force: Boolean) = resource(
        url = dayUrl(slug, instant.atZone(ESPN_ZONE).toLocalDate().plusDays(dayOffset)),
        force = force,
        parse = { EspnMapper.matches(json.decodeFromString<ScoreboardDto>(it), slug) },
        maxAge = { THIRTY_SECONDS },
    )

    override fun season(slug: String, force: Boolean): Flow<Loaded<Season>> = seasonFlow(slug, force, emptyMap())

    override fun seasonLive(slug: String): Flow<Loaded<Season>> = flow {
        // Jogos ao vivo agora estão no dia de hoje da ESPN; de madrugada em Nova York, também no de ontem.
        val espnNow = now().atZone(ESPN_ZONE)
        val days = listOfNotNull(espnNow.toLocalDate(), espnNow.toLocalDate().minusDays(1).takeIf { espnNow.hour < 6 })
        val fetched = days.map { client.fetch(dayUrl(slug, it)) }
        val today = fetched.flatMap { EspnMapper.matches(json.decodeFromString<ScoreboardDto>(it.text), slug) }
            .associateBy { it.id }
        seasonFlow(slug, force = false, overrides = today).collect { emit(it) }
    }.flowOn(Dispatchers.Default)

    /** [overrides]: jogos mais novos que os do cache dos meses (por id), vindos do placar do dia. */
    private fun seasonFlow(slug: String, force: Boolean, overrides: Map<String, Match>): Flow<Loaded<Season>> = flow {
        // 1. Datas da temporada atual, informadas pelo scoreboard sem data.
        val currentUrl = "$SITE/$slug/scoreboard?${localeQuery()}"
        val cachedCurrent = client.cached(currentUrl)
        val current = cachedCurrent?.takeIf { client.currentTime() - it.fetchedAt < SIX_HOURS && !force }
            ?: runCatching { client.fetch(currentUrl) }.getOrElse { error -> cachedCurrent ?: throw error }
        val months = seasonMonths(
            json.decodeFromString<ScoreboardDto>(current.text),
            monthsBefore = CompetitionCatalog.get(slug).monthsBeforeSeason,
        )
        val urls = months.map { "$SITE/$slug/scoreboard?dates=${it.format(MONTH)}&${localeQuery()}" }
        val thisMonth = YearMonth.now(zone())
        // 2. Jogos mês a mês: meses passados quase não mudam, o mês corrente muda o tempo todo.
        multi(urls, force, maxAge = { url ->
            val month = months[urls.indexOf(url)]
            when {
                // Com o placar do dia aplicado por cima, o mês inteiro não precisa ser baixado a cada minuto.
                month == thisMonth || month == thisMonth.minusMonths(1) && LocalDate.now(zone()).dayOfMonth <= 2 ->
                    if (overrides.isEmpty()) ONE_MINUTE else FIFTEEN_MINUTES
                month < thisMonth -> ONE_WEEK
                else -> ONE_HOUR
            }
        }) { bodies ->
            val matches = bodies.flatMap { EspnMapper.matches(json.decodeFromString<ScoreboardDto>(it), slug) }
                .distinctBy { it.id }
                .map { overrides[it.id] ?: it }
            SeasonBuilder.build(matches)
        }.collect { emit(it) }
    }.flowOn(Dispatchers.Default)

    private fun seasonMonths(dto: ScoreboardDto, monthsBefore: Int): List<YearMonth> {
        val league = dto.leagues.firstOrNull()
        val start = EspnMapper.parseInstant(league?.season?.startDate ?: league?.calendarStartDate)
        val end = EspnMapper.parseInstant(league?.season?.endDate ?: league?.calendarEndDate)
        if (start == null || end == null) return listOf(YearMonth.now(zone()))
        // As datas da ESPN são meia-noite no fuso dos EUA: em UTC, o início cai no mês certo.
        var month = YearMonth.from(start.atZone(ZoneOffset.UTC)).minusMonths(monthsBefore.toLong())
        val last = YearMonth.from(end.atZone(ZoneOffset.UTC))
        val result = mutableListOf<YearMonth>()
        while (month <= last && result.size < 14 + monthsBefore) {
            result += month
            month = month.plusMonths(1)
        }
        return result
    }

    /** Vários endereços que formam um único dado: emite o cache completo e, depois, a versão atualizada. */
    private fun <T> multi(
        urls: List<String>,
        force: Boolean,
        maxAge: (String) -> Long,
        combine: (List<String>) -> T,
    ): Flow<Loaded<T>> = flow<Loaded<T>> {
        val cached = urls.associateWith { client.cached(it) }
        val complete = cached.values.all { it != null }
        if (complete) {
            runCatching { combine(urls.map { cached.getValue(it)!!.text }) }.getOrNull()?.let { value ->
                emit(Loaded(value, cached.values.minOf { it!!.fetchedAt }, false))
            }
        }
        val now = client.currentTime()
        val stale = urls.filter { url -> force || cached[url]?.let { now - it.fetchedAt > maxAge(url) } ?: true }
        if (stale.isEmpty()) return@flow
        val semaphore = Semaphore(4)
        val fetched: Map<String, Body> = coroutineScope {
            stale.map { url -> url to async { semaphore.withPermit { client.fetch(url) } } }
                .associate { (url, deferred) -> url to deferred.await() }
        }
        val bodies = urls.map { (fetched[it] ?: cached.getValue(it)!!) }
        emit(Loaded(combine(bodies.map { it.text }), bodies.minOf { it.fetchedAt }, true))
    }

    override fun matchDetail(slug: String, eventId: String, force: Boolean) = resource(
        url = "$SITE/$slug/summary?event=$eventId&${localeQuery()}",
        force = force,
        parse = { text ->
            EspnMapper.matchDetail(json.decodeFromString<SummaryDto>(text), slug, eventId, null)
                ?: error("Jogo $eventId sem dados")
        },
        maxAge = { detail ->
            when (detail?.match?.status?.state) {
                MatchState.FINISHED -> ONE_DAY
                MatchState.LIVE -> TWENTY_SECONDS
                else -> ONE_MINUTE
            }
        },
    )

    override fun teams(slug: String, force: Boolean) = resource(
        url = "$SITE/$slug/teams?${localeQuery()}",
        force = force,
        parse = { EspnMapper.teams(json.decodeFromString<TeamsDto>(it)) },
        maxAge = { ONE_DAY },
    )

    override fun teamSchedule(slug: String, teamId: String, force: Boolean): Flow<Loaded<TeamSchedule>> = multi(
        urls = listOf(
            "$SITE/$slug/teams/$teamId/schedule?${localeQuery()}",
            "$SITE/$slug/teams/$teamId/schedule?fixture=true&${localeQuery()}",
        ),
        force = force,
        maxAge = { TEN_MINUTES },
    ) { (results, fixtures) ->
        TeamSchedule(
            results = EspnMapper.schedule(json.decodeFromString<ScheduleDto>(results), slug)
                .filter { it.isFinished || it.isLive }
                .sortedByDescending { it.date },
            fixtures = EspnMapper.schedule(json.decodeFromString<ScheduleDto>(fixtures), slug)
                .filterNot { it.isFinished }
                .sortedBy { it.date },
        )
    }

    override fun teamFixtures(slug: String, teamId: String, force: Boolean) = resource(
        url = "$SITE/$slug/teams/$teamId/schedule?fixture=true&${localeQuery()}",
        force = force,
        parse = { text ->
            EspnMapper.schedule(json.decodeFromString<ScheduleDto>(text), slug).filterNot { it.isFinished }.sortedBy { it.date }
        },
        maxAge = { THREE_HOURS },
    )

    override suspend fun clearCache() = client.clear().let { }

    private companion object {
        val ESPN_ZONE: ZoneId = ZoneId.of("America/New_York")
        val DAY: DateTimeFormatter = DateTimeFormatter.BASIC_ISO_DATE
        val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMM")
        const val TWENTY_SECONDS = 20_000L
        const val THIRTY_SECONDS = 30_000L
        const val ONE_MINUTE = 60_000L
        const val FIVE_MINUTES = 5 * ONE_MINUTE
        const val TEN_MINUTES = 10 * ONE_MINUTE
        const val FIFTEEN_MINUTES = 15 * ONE_MINUTE
        const val ONE_HOUR = 60 * ONE_MINUTE
        const val THREE_HOURS = 3 * ONE_HOUR
        const val SIX_HOURS = 6 * ONE_HOUR
        const val ONE_DAY = 24 * ONE_HOUR
        const val ONE_WEEK = 7 * ONE_DAY
    }
}
