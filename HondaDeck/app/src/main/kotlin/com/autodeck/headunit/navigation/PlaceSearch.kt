package com.autodeck.headunit.navigation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.LinkedHashMap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

data class PlaceSearchResult(
    val name: String,
    val address: String,
    val lat: Double,
    val lon: Double,
    val distanceKm: Double
)

data class PlaceSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val results: List<PlaceSearchResult> = emptyList()
)

/** Sugestão local (favorito ou pesquisa recente) usada para mesclar resultados instantaneamente. */
data class LocalPlaceHint(
    val name: String,
    val address: String,
    val lat: Double,
    val lon: Double,
    val isFavorite: Boolean = false
)

/**
 * Busca inteligente de lugares sem chave de API:
 * - Consulta Photon (`https://photon.komoot.io/api/`) com viés na posição atual (tolerante a erros de
 *   digitação e nomes incompletos).
 * - Complementa com Nominatim (OpenStreetMap) com intervalo mínimo de 1 s quando o Photon retornar
 *   poucos resultados ou falhar.
 * - Mescla e prioriza favoritos e pesquisas recentes correspondentes (também tolerante a acentos e
 *   pequenos erros de digitação).
 * - Cache em memória (TTL 10 min) e ordenação por relevância + proximidade.
 */
class PlaceSearch(
    private val httpFetcher: suspend (String) -> String = { url -> defaultHttpGet(url) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val minIntervalMs: Long = 1_000L,
    /** Chave do TomTom (a mesma do trânsito): busca de estabelecimentos quando há internet. */
    private val tomtomKey: () -> String = { "" }
) {
    private data class CacheEntry(
        val savedAtMs: Long,
        val results: List<PlaceSearchResult>
    )

    private val nominatimMutex = Mutex()
    private var lastNominatimCallMs = 0L

    private val cache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    suspend fun search(
        query: String,
        originLat: Double,
        originLon: Double,
        localHints: List<LocalPlaceHint> = emptyList()
    ): List<PlaceSearchResult> {
        val raw = query.trim()
        if (raw.length < 2) return emptyList()

        // Coordenadas digitadas ("-16.3281, -48.9534"): vai direto, sem internet
        parseCoordinates(raw)?.let { (lat, lon) ->
            return listOf(
                PlaceSearchResult(
                    name = "Coordenadas ${formatCoord(lat)}, ${formatCoord(lon)}",
                    address = "Ponto marcado pelas coordenadas",
                    lat = lat,
                    lon = lon,
                    distanceKm = calcDistanceKm(originLat, originLon, lat, lon)
                )
            )
        }

        val localHits = matchLocalHints(raw, localHints, originLat, originLon)
        val localPriority = localHits.filter { it.priority }
        val localDistantRecents = localHits.filterNot { it.priority }.map { it.result }
        val effectiveQuery = expandQuery(raw)
        val cacheKey = buildCacheKey(effectiveQuery, originLat, originLon)
        val now = clockMs()

        val cachedRemote = synchronized(cache) {
            val hit = cache[cacheKey]
            if (hit != null && now - hit.savedAtMs <= CACHE_TTL_MS) {
                hit.results.map { r ->
                    r.copy(distanceKm = calcDistanceKm(originLat, originLon, r.lat, r.lon))
                }.let { sortPlaces(it, effectiveQuery, raw) }
            } else {
                null
            }
        }
        if (cachedRemote != null) {
            return mergeResults(localPriority.map { it.result }, sortPlaces(cachedRemote + localDistantRecents, effectiveQuery, raw))
        }

        // 0) TomTom (estabelecimentos comerciais: postos, lojas, restaurantes), se houver chave.
        //    Com 4+ resultados perto já basta; senão completa com Photon/Nominatim.
        val key = tomtomKey().trim()
        if (key.isNotEmpty()) {
            val tomtom = runCatching {
                parseTomTomResults(httpFetcher(buildTomTomUrl(effectiveQuery, originLat, originLon, key)), originLat, originLon)
            }.getOrDefault(emptyList())
            if (tomtom.count { it.distanceKm <= REGIONAL_KM } >= 4) {
                synchronized(cache) { cache[cacheKey] = CacheEntry(clockMs(), tomtom) }
                return mergeResults(
                    localPriority.map { it.result },
                    sortPlaces(tomtom + localDistantRecents, effectiveQuery, raw)
                )
            }
            if (tomtom.isNotEmpty()) {
                val rest = searchOpenStreetMap(raw, effectiveQuery, originLat, originLon)
                val remote = deduplicateAndSort(tomtom + rest)
                synchronized(cache) { cache[cacheKey] = CacheEntry(clockMs(), remote) }
                return mergeResults(
                    localPriority.map { it.result },
                    sortPlaces(remote + localDistantRecents, effectiveQuery, raw)
                )
            }
        }

        val remote = searchOpenStreetMap(raw, effectiveQuery, originLat, originLon)
        synchronized(cache) {
            cache[cacheKey] = CacheEntry(clockMs(), remote)
        }
        return mergeResults(
            localPriority.map { it.result },
            sortPlaces(remote + localDistantRecents, effectiveQuery, raw)
        )
    }

    /** Photon + Nominatim (OpenStreetMap, sem chave). */
    private suspend fun searchOpenStreetMap(
        raw: String,
        effectiveQuery: String,
        originLat: Double,
        originLon: Double
    ): List<PlaceSearchResult> {
        // 1) Photon (rápido, tolerante a typos/incompletos, com viés na posição atual)
        var photonResults: List<PlaceSearchResult> = emptyList()
        var alreadyGotNominatimArray = false
        val photonUrl = buildPhotonUrl(effectiveQuery, originLat, originLon)
        val photonBody = runCatching { httpFetcher(photonUrl) }.getOrNull()
        if (!photonBody.isNullOrBlank()) {
            val trimmedBody = photonBody.trimStart()
            if (trimmedBody.startsWith("[")) {
                // Compatibilidade com fetcher de teste que devolve JSONArray no formato Nominatim
                photonResults = runCatching { parseResults(trimmedBody, originLat, originLon) }.getOrDefault(emptyList())
                alreadyGotNominatimArray = true
            } else {
                photonResults = runCatching { parsePhotonResults(trimmedBody, originLat, originLon) }.getOrDefault(emptyList())
            }
        }

        // Se a consulta expandida (ex.: "posto de combustível") não trouxe resultados próximos (<=25 km),
        // busca também o termo original ("posto") no Photon para encontrar nomes reais locais (Posto Shell/BR/Alé).
        if (!alreadyGotNominatimArray && effectiveQuery != raw && photonResults.count { it.distanceKm <= 25.0 } < 3) {
            val rawPhotonUrl = buildPhotonUrl(raw, originLat, originLon)
            val rawPhotonBody = runCatching { httpFetcher(rawPhotonUrl) }.getOrNull()
            if (!rawPhotonBody.isNullOrBlank()) {
                val rawParsed = runCatching {
                    parsePhotonResults(rawPhotonBody.trimStart(), originLat, originLon)
                }.getOrDefault(emptyList())
                if (rawParsed.isNotEmpty()) {
                    photonResults = deduplicateAndSort(rawParsed + photonResults)
                }
            }
        }

        // 2) Complemento via Nominatim se Photon falhou ou trouxe poucos resultados próximos (<=25 km)
        var remote = photonResults
        val nearbyCount = photonResults.count { it.distanceKm <= 25.0 }
        if (!alreadyGotNominatimArray && (photonResults.size < 4 || nearbyCount < 3)) {
            val nearUrl = buildUrl(raw, originLat, originLon, radiusDeg = 0.20, bounded = true)
            val nearBody = runCatching { fetchNominatimRateLimited(nearUrl) }.getOrNull()
            var nomParsed = if (!nearBody.isNullOrBlank()) {
                runCatching { parseResults(nearBody, originLat, originLon) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            if (nomParsed.size < 4) {
                val nomUrl = buildUrl(effectiveQuery, originLat, originLon)
                val nomBody = runCatching { fetchNominatimRateLimited(nomUrl) }.getOrNull()
                if (!nomBody.isNullOrBlank()) {
                    val broadParsed = runCatching { parseResults(nomBody, originLat, originLon) }.getOrDefault(emptyList())
                    nomParsed = deduplicateAndSort(nomParsed + broadParsed)
                }
            }

            remote = deduplicateAndSort(photonResults + nomParsed)
        }
        return remote
    }

    private suspend fun fetchNominatimRateLimited(url: String): String = nominatimMutex.withLock {
        val elapsed = clockMs() - lastNominatimCallMs
        if (lastNominatimCallMs > 0L && elapsed in 0 until minIntervalMs) {
            delay(minIntervalMs - elapsed)
        }
        lastNominatimCallMs = clockMs()
        httpFetcher(url)
    }

    companion object {
        private const val USER_AGENT = "HondaDeck/3.0 (Android)"
        private const val CACHE_TTL_MS = 10 * 60_000L
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_RESULTS = 8
        private const val REGIONAL_KM = 80.0
        private const val FAR_CUTOFF_KM = 250.0

        private val COORD_NUMBER = Regex("-?\\d+(?:[.,]\\d+)?")
        private val COORD_ONLY = Regex("^[\\s\\d.,;°+\\-/()]+$")

        /**
         * "-16.3281, -48.9534", "-16,3281; -48,9534" ou "-16.3281 -48.9534" -> (lat, lon).
         * Só aceita dois números com casas decimais dentro dos limites do planeta.
         */
        fun parseCoordinates(raw: String): Pair<Double, Double>? {
            val text = raw.trim()
            if (text.length < 7 || !COORD_ONLY.matches(text)) return null
            val nums = COORD_NUMBER.findAll(text).map { it.value }.toList()
            if (nums.size != 2) return null
            if (nums.any { !it.contains('.') && !it.contains(',') }) return null // "123 45" não é coordenada
            val lat = nums[0].replace(',', '.').toDoubleOrNull() ?: return null
            val lon = nums[1].replace(',', '.').toDoubleOrNull() ?: return null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            if (lat == 0.0 && lon == 0.0) return null
            return lat to lon
        }

        fun formatCoord(v: Double): String = String.format(Locale.US, "%.5f", v)

        /** TomTom Fuzzy Search (plano gratuito, mesma chave do trânsito), com viés na posição atual. */
        fun buildTomTomUrl(query: String, lat: Double, lon: Double, key: String): String {
            val q = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
            return "https://api.tomtom.com/search/2/search/$q.json?key=${URLEncoder.encode(key, "UTF-8")}" +
                "&lat=${formatCoord(lat)}&lon=${formatCoord(lon)}&countrySet=BR&language=pt-BR" +
                "&limit=$MAX_RESULTS&typeahead=true&idxSet=POI,PAD,Addr,Str,Geo"
        }

        fun parseTomTomResults(json: String, originLat: Double, originLon: Double): List<PlaceSearchResult> {
            val results = JSONObject(json).optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<PlaceSearchResult>()
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val pos = r.optJSONObject("position") ?: continue
                val lat = pos.optDouble("lat", Double.NaN)
                val lon = pos.optDouble("lon", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val addr = r.optJSONObject("address") ?: JSONObject()
                val poiName = r.optJSONObject("poi")?.optString("name")?.trim().orEmpty()
                val street = addr.optString("streetName").trim()
                val number = addr.optString("streetNumber").trim()
                val streetFull = when {
                    street.isNotBlank() && number.isNotBlank() -> "$street, $number"
                    else -> street
                }
                val district = addr.optString("municipalitySubdivision").trim()
                val city = addr.optString("municipality").trim()
                val uf = addr.optString("countrySubdivisionCode").trim()
                    .ifBlank { abbreviateBrState(addr.optString("countrySubdivision").trim()) }
                val name = poiName
                    .ifBlank { streetFull }
                    .ifBlank { addr.optString("freeformAddress").trim() }
                    .ifBlank { "Local" }
                val parts = mutableListOf<String>()
                if (streetFull.isNotBlank() && !streetFull.equals(name, ignoreCase = true)) parts += streetFull
                if (district.isNotBlank() && !district.equals(name, ignoreCase = true)) parts += district
                if (city.isNotBlank()) parts += if (uf.isNotBlank()) "$city - $uf" else city
                out += PlaceSearchResult(
                    name = name,
                    address = parts.distinct().joinToString(", "),
                    lat = lat,
                    lon = lon,
                    distanceKm = calcDistanceKm(originLat, originLon, lat, lon)
                )
            }
            return deduplicateAndSort(out)
        }

        /** Expande atalhos comuns de direção para consultas melhores. */
        fun expandQuery(raw: String): String {
            val trimmed = raw.trim()
            val norm = normalizeText(trimmed)
            return when (norm) {
                "posto", "postos", "posto de gasolina", "gasolina" -> "posto de combustível"
                "oficina", "oficinas", "mecanico", "mecanica" -> "oficina mecânica"
                else -> trimmed
            }
        }

        /** URL do Photon (Komoot) com viés geográfico na posição atual. */
        fun buildPhotonUrl(
            query: String,
            lat: Double,
            lon: Double,
            limit: Int = MAX_RESULTS
        ): String {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val latStr = String.format(Locale.US, "%.5f", lat)
            val lonStr = String.format(Locale.US, "%.5f", lon)
            // zoom=14 + location_bias_scale=0: prioriza o que está perto do carro em vez de lugares "famosos"
            // de outras cidades (testado: "supermercado" passou de Senador Canedo/Abadia para Anápolis)
            return "https://photon.komoot.io/api/?q=$encoded&lat=$latStr&lon=$lonStr&lang=default&limit=$limit" +
                "&zoom=14&location_bias_scale=0"
        }

        /** URL do Nominatim (OpenStreetMap) usada como complemento/fallback. */
        fun buildUrl(
            query: String,
            lat: Double,
            lon: Double,
            radiusDeg: Double = 0.35,
            bounded: Boolean = false
        ): String {
            val left = String.format(Locale.US, "%.5f", lon - radiusDeg)
            val top = String.format(Locale.US, "%.5f", lat + radiusDeg)
            val right = String.format(Locale.US, "%.5f", lon + radiusDeg)
            val bottom = String.format(Locale.US, "%.5f", lat - radiusDeg)
            val encoded = URLEncoder.encode(query, "UTF-8")
            val b = if (bounded) 1 else 0
            return "https://nominatim.openstreetmap.org/search?format=jsonv2" +
                "&q=$encoded&limit=$MAX_RESULTS&countrycodes=br&accept-language=pt-BR" +
                "&viewbox=$left,$top,$right,$bottom&bounded=$b"
        }

        /** Faz parse do GeoJSON retornado pelo Photon, formatando nome + bairro/cidade + distância. */
        fun parsePhotonResults(
            json: String,
            originLat: Double,
            originLon: Double
        ): List<PlaceSearchResult> {
            val root = JSONObject(json)
            val features = root.optJSONArray("features") ?: return emptyList()
            val out = mutableListOf<PlaceSearchResult>()
            for (i in 0 until features.length()) {
                val feat = features.optJSONObject(i) ?: continue
                val geom = feat.optJSONObject("geometry") ?: continue
                val coords = geom.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val lon = coords.optDouble(0, Double.NaN)
                val lat = coords.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue

                val props = feat.optJSONObject("properties") ?: JSONObject()
                val rawName = props.optString("name").trim()
                val street = props.optString("street").trim()
                val house = props.optString("housenumber").trim()
                val district = props.optString("district").trim()
                    .ifBlank { props.optString("suburb").trim() }
                    .ifBlank { props.optString("locality").trim() }
                val city = props.optString("city").trim()
                    .ifBlank { props.optString("town").trim() }
                    .ifBlank { props.optString("village").trim() }
                    .ifBlank { props.optString("county").trim() }
                val state = props.optString("state").trim()

                val streetFull = when {
                    street.isNotBlank() && house.isNotBlank() -> "$street, $house"
                    street.isNotBlank() -> street
                    else -> ""
                }
                val name = rawName
                    .ifBlank { streetFull }
                    .ifBlank { district }
                    .ifBlank { city }
                    .ifBlank { "Local" }

                val addrParts = mutableListOf<String>()
                if (streetFull.isNotBlank() && !streetFull.equals(name, ignoreCase = true)) {
                    addrParts += streetFull
                }
                if (district.isNotBlank() && !district.equals(name, ignoreCase = true)) {
                    addrParts += district
                }
                val cityState = when {
                    city.isNotBlank() && state.isNotBlank() -> "$city - ${abbreviateBrState(state)}"
                    city.isNotBlank() -> city
                    state.isNotBlank() -> state
                    else -> ""
                }
                if (cityState.isNotBlank() && !city.equals(name, ignoreCase = true)) {
                    addrParts += cityState
                }

                val distKm = calcDistanceKm(originLat, originLon, lat, lon)
                out += PlaceSearchResult(
                    name = name,
                    address = addrParts.distinct().joinToString(", "),
                    lat = lat,
                    lon = lon,
                    distanceKm = distKm
                )
            }
            return deduplicateAndSort(out)
        }

        /** Faz parse do JSONArray retornado pelo Nominatim. */
        fun parseResults(
            json: String,
            originLat: Double,
            originLon: Double
        ): List<PlaceSearchResult> {
            val arr = JSONArray(json)
            val out = mutableListOf<PlaceSearchResult>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lat = obj.optString("lat").toDoubleOrNull() ?: continue
                val lon = obj.optString("lon").toDoubleOrNull() ?: continue
                val displayName = obj.optString("display_name").trim()
                val rawName = obj.optString("name").trim()
                val name = rawName.ifBlank { displayName.substringBefore(",").trim() }
                    .ifBlank { "Local" }
                val address = formatShortAddress(name, displayName)
                val distKm = calcDistanceKm(originLat, originLon, lat, lon)
                out += PlaceSearchResult(
                    name = name,
                    address = address,
                    lat = lat,
                    lon = lon,
                    distanceKm = distKm
                )
            }
            return deduplicateAndSort(out)
        }

        internal data class MatchedLocalHint(
            val result: PlaceSearchResult,
            val priority: Boolean
        )

        /** Filtra favoritos e recentes tolerando acentos, nomes incompletos e pequenos erros de digitação. */
        internal fun matchLocalHints(
            query: String,
            hints: List<LocalPlaceHint>,
            originLat: Double,
            originLon: Double
        ): List<MatchedLocalHint> {
            if (hints.isEmpty()) return emptyList()
            val qNorm = normalizeText(query)
            if (qNorm.length < 2) return emptyList()
            val qTokens = qNorm.split(" ").filter { it.isNotBlank() }

            val scored = mutableListOf<Pair<Int, MatchedLocalHint>>()
            for (h in hints) {
                if (!h.lat.isFinite() || !h.lon.isFinite() || (h.lat == 0.0 && h.lon == 0.0)) continue
                val nameNorm = normalizeText(h.name)
                val addrNorm = normalizeText(h.address)
                val combined = "$nameNorm $addrNorm".trim()
                val score = fuzzyScore(qNorm, qTokens, nameNorm, combined)
                if (score > 0) {
                    val bonus = if (h.isFavorite) 20 else 0
                    val distKm = calcDistanceKm(originLat, originLon, h.lat, h.lon)
                    val res = PlaceSearchResult(
                        name = h.name,
                        address = h.address,
                        lat = h.lat,
                        lon = h.lon,
                        distanceKm = distKm
                    )
                    // Favoritos sempre têm prioridade; recentes só têm prioridade se estiverem na região (<= 25 km)
                    val priority = h.isFavorite || distKm <= NEARBY_LOCAL_HINT_MAX_KM
                    scored += (score + bonus) to MatchedLocalHint(res, priority)
                }
            }
            return scored
                .sortedWith(compareByDescending<Pair<Int, MatchedLocalHint>> { it.first }.thenBy { it.second.result.distanceKm })
                .map { it.second }
        }

        private const val NEARBY_LOCAL_HINT_MAX_KM = 25.0

        private fun isNonFuelPosto(name: String): Boolean {
            val n = normalizeText(name)
            return n.contains("posto de saude") ||
                n.contains("posto policial") ||
                n.contains("posto fiscal") ||
                n.contains("posto de coleta") ||
                n.contains("posto medico")
        }

        /**
         * Ordena: primeiro o quanto o nome bate com o que foi pedido ([relevanceTier]), depois a distância.
         * Assim "Aeroporto de Brasília" traz o aeroporto antes de um "Supermercado Aeroporto" perto,
         * e buscas genéricas ("supermercado", "posto") continuam pela distância, porque todos empatam.
         * [rawQuery] é o texto digitado/falado: a expansão ("posto de combustível") não entra no cálculo.
         */
        internal fun sortPlaces(
            list: List<PlaceSearchResult>,
            effectiveQuery: String,
            rawQuery: String = effectiveQuery
        ): List<PlaceSearchResult> {
            val fuelSearch = effectiveQuery == "posto de combustível"
            val tokens = queryTokens(rawQuery)
            val unique = list.distinctBy { dedupKey(it) }
            val tiers = unique.associateWith { relevanceTier(it, tokens) }
            // Resultado de outro estado (ex.: "Posto Shell" em SP/PE) só sai da lista quando já existe
            // na região um resultado tão bom quanto ele
            val bestRegionalTier = unique.filter { it.distanceKm <= REGIONAL_KM }
                .maxOfOrNull { tiers.getValue(it) } ?: -1
            return unique
                .filter { it.distanceKm <= FAR_CUTOFF_KM || tiers.getValue(it) > bestRegionalTier }
                .sortedWith(
                    compareBy<PlaceSearchResult> { if (fuelSearch && isNonFuelPosto(it.name)) 1 else 0 }
                        .thenByDescending { tiers.getValue(it) }
                        .thenBy { it.distanceKm }
                )
                .take(MAX_RESULTS)
        }

        private val QUERY_STOPWORDS = setOf(
            "de", "da", "do", "das", "dos", "e", "a", "o", "as", "os", "em", "na", "no", "nas", "nos",
            "para", "pra", "perto", "proximo", "mais"
        )

        /** Palavras que importam na busca (sem acento, sem "de/da/do" e sem número de casa). */
        internal fun queryTokens(query: String): List<String> =
            normalizeText(query).split(NON_WORD_REGEX)
                .filter { it.length >= 2 && it !in QUERY_STOPWORDS && !it.all(Char::isDigit) }
                .distinct()

        /**
         * 3 = todas as palavras no nome; 2 = todas no nome + endereço (ex.: cidade);
         * 1 = pelo menos metade; 0 = quase nada em comum. Tolera um erro de digitação em palavras longas.
         */
        internal fun relevanceTier(r: PlaceSearchResult, tokens: List<String>): Int {
            if (tokens.isEmpty()) return 0
            val nameWords = normalizeText(r.name).split(NON_WORD_REGEX).filter { it.isNotBlank() }
            val allWords = nameWords + normalizeText(r.address).split(NON_WORD_REGEX).filter { it.isNotBlank() }
            fun hit(words: List<String>, t: String) = words.any { w ->
                w.startsWith(t) || (t.length >= 5 && w.length >= 5 && editDistanceAtMostOne(t, w.take(t.length + 1)))
            }
            val inName = tokens.count { hit(nameWords, it) }
            val inAll = tokens.count { hit(allWords, it) }
            return when {
                inName == tokens.size -> 3
                inAll == tokens.size -> 2
                inAll * 2 >= tokens.size -> 1
                else -> 0
            }
        }

        private val NON_WORD_REGEX = Regex("[^a-z0-9]+")

        private fun mergeResults(
            localHits: List<PlaceSearchResult>,
            remoteHits: List<PlaceSearchResult>
        ): List<PlaceSearchResult> {
            val seen = LinkedHashSet<String>()
            val merged = mutableListOf<PlaceSearchResult>()
            for (item in localHits) {
                val key = dedupKey(item)
                if (seen.add(key)) merged += item
            }
            for (item in remoteHits) {
                val key = dedupKey(item)
                if (seen.add(key)) merged += item
            }
            return merged.take(MAX_RESULTS)
        }

        private fun deduplicateAndSort(list: List<PlaceSearchResult>): List<PlaceSearchResult> =
            list.distinctBy { dedupKey(it) }
                .sortedBy { it.distanceKm }
                .take(MAX_RESULTS * 3) // o corte final para 8 é no sortPlaces, já por relevância

        private fun dedupKey(r: PlaceSearchResult): String =
            "${normalizeText(r.name)}|${(r.lat * 1000).roundToInt()}|${(r.lon * 1000).roundToInt()}"

        private fun fuzzyScore(
            qNorm: String,
            qTokens: List<String>,
            nameNorm: String,
            combined: String
        ): Int {
            if (nameNorm.startsWith(qNorm)) return 100
            if (nameNorm.contains(qNorm)) return 80
            if (combined.contains(qNorm)) return 60
            val words = combined.split(" ").filter { it.isNotBlank() }
            if (words.isEmpty() || qTokens.isEmpty()) return 0
            var matched = 0
            for (qt in qTokens) {
                val hit = words.any { w ->
                    w.startsWith(qt) || (qt.length >= 4 && w.length >= 4 && editDistanceAtMostOne(qt, w.take(qt.length + 1)))
                }
                if (hit) matched++
            }
            return if (matched == qTokens.size) 50 else 0
        }

        private fun editDistanceAtMostOne(a: String, b: String): Boolean {
            if (a == b) return true
            if (abs(a.length - b.length) > 1) return false
            var i = 0
            var j = 0
            var edits = 0
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) {
                    i++
                    j++
                } else {
                    edits++
                    if (edits > 1) return false
                    if (a.length > b.length) i++
                    else if (b.length > a.length) j++
                    else {
                        i++
                        j++
                    }
                }
            }
            if (i < a.length || j < b.length) edits++
            return edits <= 1
        }

        private fun abbreviateBrState(state: String): String = when (normalizeText(state)) {
            "goias" -> "GO"
            "distrito federal" -> "DF"
            "sao paulo" -> "SP"
            "rio de janeiro" -> "RJ"
            "minas gerais" -> "MG"
            "bahia" -> "BA"
            "parana" -> "PR"
            "santa catarina" -> "SC"
            "rio grande do sul" -> "RS"
            "mato grosso" -> "MT"
            "mato grosso do sul" -> "MS"
            "tocantins" -> "TO"
            else -> state
        }

        internal fun normalizeText(raw: String): String =
            Normalizer.normalize(raw.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()

        private fun formatShortAddress(name: String, displayName: String): String {
            if (displayName.isBlank()) return ""
            val parts = displayName.split(",")
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (parts.isEmpty()) return ""
            val withoutTitle = if (parts.first().equals(name, ignoreCase = true)) parts.drop(1) else parts
            return withoutTitle.take(3).joinToString(", ")
        }

        private fun buildCacheKey(query: String, lat: Double, lon: Double): String {
            val qNorm = normalizeText(query)
            val latBucket = (lat * 100.0).roundToInt()
            val lonBucket = (lon * 100.0).roundToInt()
            return "$qNorm|$latBucket|$lonBucket"
        }

        private fun calcDistanceKm(originLat: Double, originLon: Double, lat: Double, lon: Double): Double =
            roundKm(
                InAppRouteNavigator.haversineM(
                    RoutePoint(originLat, originLon),
                    RoutePoint(lat, lon)
                ) / 1000.0
            )

        private fun roundKm(km: Double): Double = (km * 10.0).roundToInt() / 10.0

        private suspend fun defaultHttpGet(url: String): String = withContext(Dispatchers.IO) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    error("PlaceSearch HTTP ${conn.responseCode} em ${url.substringBefore('?')}") // sem a chave
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }
}
