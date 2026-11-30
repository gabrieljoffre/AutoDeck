package com.autodeck.headunit.web

import com.autodeck.headunit.data.FavoritePlace
import com.autodeck.headunit.data.HeadUnitConfig
import com.autodeck.headunit.data.RecentPlace
import com.autodeck.headunit.media.MediaPlaybackState
import com.autodeck.headunit.media.SpotifyItem
import com.autodeck.headunit.media.SpotifyItemKind
import com.autodeck.headunit.media.SpotifyLinkStatus
import com.autodeck.headunit.media.WhatsAppNotificationItem
import com.autodeck.headunit.navigation.GpsLocationState
import com.autodeck.headunit.navigation.InAppRouteState
import com.autodeck.headunit.navigation.ManeuverIcon
import com.autodeck.headunit.navigation.PlaceSearchResult
import com.autodeck.headunit.navigation.PlaceSearchState
import com.autodeck.headunit.navigation.RoutePoint
import com.autodeck.headunit.navigation.RouteStep
import com.autodeck.headunit.service.HeadUnitUiState
import com.autodeck.headunit.weather.WeatherKind
import com.autodeck.headunit.weather.WeatherNow
import com.autodeck.headunit.weather.WeatherState
import com.autodeck.protocol.coordinator.HeadUnitState
import com.autodeck.protocol.coordinator.LinkStatus
import com.autodeck.protocol.obd2.DerivedTelemetry
import com.autodeck.protocol.obd2.DtcCode
import com.autodeck.protocol.obd2.DtcSystem
import com.autodeck.protocol.obd2.FuelEntry
import com.autodeck.protocol.obd2.FuelLogSummary
import com.autodeck.protocol.obd2.ObdSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StateDtoTest {

    @Test
    fun `estado padrao gera JSON valido com todas as chaves do contrato`() {
        val json = StateDto.buildStateJson(
            ui = HeadUnitUiState(),
            extras = WebExtras(nowEpochMs = 1_760_000_000_000L, wifiConnected = true)
        )

        assertEquals(1, json.getInt("v"))
        assertEquals("#22D3EE", json.getString("accent"))
        assertEquals("HONDA", json.getString("brand"))

        val expectedTopLevelKeys = listOf(
            "v", "accent", "brand", "clock", "weather", "calendar", "status", "telemetry",
            "media", "spotify", "map", "copilot", "audio", "notification",
            "vehicle", "settings"
        )
        for (key in expectedTopLevelKeys) {
            assertTrue("Chave '$key' ausente no JSON", json.has(key))
        }

        assertEquals(1_760_000_000_000L, json.getJSONObject("clock").getLong("epochMs"))
        assertTrue(json.getJSONObject("status").getBoolean("wifi"))
        assertEquals("DISCONNECTED", json.getJSONObject("status").getString("obd"))
        assertTrue(json.isNull("notification"))

        val settings = json.getJSONObject("settings")
        assertEquals(5, settings.getJSONArray("accentOptions").length())
        assertEquals("ANIMATION", settings.getString("introMode"))
        assertEquals("3.0.0", settings.getString("version"))

        val maintenance = json.getJSONObject("vehicle").getJSONObject("maintenance")
        assertNotNull(maintenance.getJSONArray("items"))
    }

    @Test
    fun `serializa telemetria, rota, spotify, favoritos, notificacao e abastecimento`() {
        val ui = HeadUnitUiState(
            headUnit = HeadUnitState(
                audioBtStatus = LinkStatus.CONNECTED,
                audioBtDeviceName = "Taramps",
                obdStatus = LinkStatus.CONNECTED,
                obdSnapshot = ObdSnapshot(
                    rpm = 2450.0,
                    speedKmh = 62.0,
                    batteryVoltageV = 14.1,
                    coolantTempC = 88.0,
                    engineLoadPct = 34.0,
                    derived = DerivedTelemetry(
                        correctedSpeedKmh = 63.5,
                        estimatedGearLabel = "3ª",
                        virtualTankRemainingLiters = 32.5,
                        virtualTankPercent = 65.0
                    )
                ),
                dtcCodes = listOf(DtcCode("P0443", DtcSystem.POWERTRAIN, "Válvula de purga EVAP"))
            ),
            config = HeadUnitConfig(
                useSimulatedObd = true,
                accentColor = "#A3E635",
                introMode = "VIDEO",
                geminiApiKey = "chave-teste"
            ),
            mediaState = MediaPlaybackState(
                title = "Bem Querer",
                artist = "Maurício Manieri",
                album = "A Noite Inteira",
                contextLabel = "Minhas curtidas",
                hasCover = true,
                coverVersion = 7L,
                isPlaying = true,
                positionMs = 42_000L,
                durationMs = 210_000L,
                shuffle = true,
                repeatMode = "all",
                liked = true,
                hasActiveTrack = true
            ),
            spotifyStatus = SpotifyLinkStatus.CONNECTED,
            spotifyAllPlaylists = listOf(
                SpotifyItem(SpotifyItemKind.PLAYLIST, "Honda Civic Hits", "Ana", "spotify:playlist:123", "https://img")
            ),
            spotifyRecentSearches = listOf("Panda", "Coldplay"),
            gpsState = GpsLocationState(latitude = -16.3281, longitude = -48.9534, bearingDeg = 90f, hasFix = true),
            route = InAppRouteState(
                destinationLabel = "Posto Ipiranga",
                polyline = listOf(RoutePoint(-16.32, -48.95), RoutePoint(-16.33, -48.96)),
                nextStep = RouteStep("Vire à direita", "Av. Brasil", ManeuverIcon.SHARP_RIGHT, 300.0),
                distanceToNextM = 250.0,
                remainingDistanceM = 1500.0,
                remainingDurationS = 180.0
            ),
            weather = WeatherState(
                now = WeatherNow(26, 28, WeatherKind.CLEAR, true),
                todayMinC = 18,
                todayMaxC = 29
            ),
            whatsAppMessages = listOf(
                WhatsAppNotificationItem(
                    key = "k1",
                    packageName = "com.whatsapp",
                    appLabel = "WhatsApp",
                    sender = "João",
                    message = "Chegando em 5 min",
                    timestampMs = 1_760_000_000_000L
                )
            ),
            fuelEntries = listOf(
                FuelEntry(
                    timestampMs = 1_760_000_000_000L,
                    odometerKm = 123456.0,
                    liters = 30.0,
                    pricePerLiter = 6.19,
                    fullTank = true
                )
            ),
            fuelSummary = FuelLogSummary(
                entryCount = 1,
                lastKmPerL = 11.4,
                averageKmPerL = 11.2,
                averagePricePerLiter = 6.19,
                spentLast30Days = 185.7,
                costPerKm = 0.55
            ),
            masterVolumePct = 55,
            isAudioMuted = true,
            favoritePlaces = listOf(
                FavoritePlace("casa", "Casa", "Centro, Anápolis", -16.328, -48.953, "ir para casa", "home")
            ),
            recentPlaces = listOf(
                RecentPlace("Shopping", "Av. Brasil", -16.33, -48.94)
            ),
            placeSearch = PlaceSearchState(
                query = "posto",
                loading = false,
                results = listOf(PlaceSearchResult("Posto Shell", "Av. Brasil", -16.329, -48.952, 0.8))
            )
        )

        val json = StateDto.buildStateJson(ui, WebExtras(nowEpochMs = 1_760_000_000_000L, wifiConnected = true))

        assertEquals("#A3E635", json.getString("accent"))
        assertEquals("SIMULATED", json.getJSONObject("status").getString("obd"))
        assertEquals("Taramps", json.getJSONObject("status").getString("btName"))
        assertTrue(json.getJSONObject("weather").getBoolean("available"))
        assertEquals(26, json.getJSONObject("weather").getInt("tempC"))

        val tel = json.getJSONObject("telemetry")
        assertEquals(63.5, tel.getDouble("speedKmh"), 0.01)
        assertEquals(2450, tel.getInt("rpm"))
        assertEquals("3", tel.getString("gear"))
        assertEquals(65.0, tel.getDouble("fuelPct"), 0.01)

        val media = json.getJSONObject("media")
        assertEquals("CONNECTED", media.getString("status"))
        assertTrue(media.getBoolean("playing"))
        assertEquals("/cover/current.jpg?t=7", media.getString("coverUrl"))
        assertEquals("all", media.getString("repeat"))
        assertTrue(media.getBoolean("liked"))

        val pl0 = json.getJSONObject("spotify").getJSONArray("playlists").getJSONObject(0)
        assertTrue(pl0.getBoolean("honda"))

        val route = json.getJSONObject("map").getJSONObject("route")
        assertTrue(route.getBoolean("active"))
        assertEquals("Vire à direita na Av. Brasil", route.getString("nextInstruction"))
        assertEquals("RIGHT", route.getString("nextIcon"))
        assertEquals(2, route.getJSONArray("polyline").length())

        val notif = json.getJSONObject("notification")
        assertEquals("k1", notif.getString("id"))
        assertEquals("João", notif.getString("title"))

        val audio = json.getJSONObject("audio")
        assertEquals(55, audio.getInt("volumePct"))
        assertTrue(audio.getBoolean("muted"))

        val dtc0 = json.getJSONObject("vehicle").getJSONArray("dtcCodes").getJSONObject(0)
        assertEquals("P0443", dtc0.getString("code"))
        assertTrue(json.getJSONObject("settings").getBoolean("geminiKeySet"))
        assertEquals("VIDEO", json.getJSONObject("settings").getString("introMode"))

        val fastTel = StateDto.buildTelemetryJson(ui)
        assertEquals(63.5, fastTel.getDouble("speedKmh"), 0.01)
        assertEquals("3", fastTel.getString("gear"))
        assertFalse(fastTel.has("voltage"))
    }

    @Test
    fun `map provider e jsKey alternam entre esri e google e exporta mapTheme`() {
        val ui = HeadUnitUiState(config = HeadUnitConfig(mapTheme = "LIGHT"))

        val esriJson = StateDto.buildStateJson(ui, WebExtras(mapsJsApiKey = ""))
        assertEquals("esri", esriJson.getJSONObject("map").getString("provider"))
        assertEquals("", esriJson.getJSONObject("map").getString("jsKey"))
        assertEquals("LIGHT", esriJson.getJSONObject("settings").getString("mapTheme"))

        val googleJson = StateDto.buildStateJson(ui, WebExtras(mapsJsApiKey = "AIzaTestKey123"))
        assertEquals("google", googleJson.getJSONObject("map").getString("provider"))
        assertEquals("AIzaTestKey123", googleJson.getJSONObject("map").getString("jsKey"))
    }

    @Test
    fun `exporta campos do Gemini Live em copilot e copilotLevel na telemetria quando ativo`() {
        val ui = HeadUnitUiState(
            agentState = com.autodeck.headunit.agent.AgentUiState(
                isListening = true,
                copilotMode = "live",
                livePhase = "listening",
                audioLevel = 0.64f,
                userText = "Como está o motor?",
                replyText = "Motor a 89 graus."
            )
        )
        val json = StateDto.buildStateJson(ui)
        val copilot = json.getJSONObject("copilot")
        assertEquals("live", copilot.getString("mode"))
        assertEquals(0.64, copilot.getDouble("level"), 0.02)
        assertEquals("Como está o motor?", copilot.getString("userText"))
        assertEquals("Motor a 89 graus.", copilot.getString("replyText"))
        assertEquals(
            com.autodeck.headunit.data.DEFAULT_GEMINI_LIVE_MODEL,
            json.getJSONObject("settings").getString("geminiLiveModel")
        )

        val fastTel = StateDto.buildTelemetryJson(ui)
        assertEquals(0.64, fastTel.getDouble("copilotLevel"), 0.02)
    }

    @Test
    fun `serializa estado da Ponte celular, banner de chamada e mensagens do celular`() {
        val ui = HeadUnitUiState(
            phoneLink = com.autodeck.headunit.phone.PhoneLinkUiState(
                connectionState = com.autodeck.headunit.phone.PhoneConnectionState.CONNECTED,
                paired = true,
                phoneName = "Samsung S23",
                host = "192.168.43.1",
                phoneLocked = false,
                accessibilityEnabled = true,
                notificationsEnabled = true,
                recordingVoiceNote = true,
                voiceNoteStatus = "Gravando… (4s)",
                callState = com.autodeck.protocol.phone.PhoneCallInfo(
                    status = com.autodeck.protocol.phone.PhoneCallStatus.RINGING,
                    number = "+5562999998888",
                    displayName = "Ana",
                    isWhatsApp = false,
                    startedAtMs = 1_760_000_000_000L
                ),
                messages = listOf(
                    com.autodeck.protocol.phone.PhoneMessageNotification(
                        id = "m-phone-1",
                        packageName = "com.whatsapp",
                        appLabel = "WhatsApp",
                        sender = "Ana",
                        text = "Já chegou?",
                        timestampMs = 1_760_000_000_000L,
                        canReply = true
                    )
                )
            )
        )

        val json = StateDto.buildStateJson(ui)
        assertTrue(json.getJSONObject("status").getBoolean("phone"))
        assertEquals("Samsung S23", json.getJSONObject("status").getString("phoneName"))

        val phone = json.getJSONObject("phone")
        assertTrue(phone.getBoolean("connected"))
        assertTrue(phone.getBoolean("recordingVoiceNote"))
        assertEquals("RINGING", phone.getJSONObject("call").getString("status"))
        assertEquals("Ana", phone.getJSONObject("call").getString("displayName"))
        assertEquals(1, phone.getJSONArray("messages").length())

        val notif = json.getJSONObject("notification")
        assertEquals("m-phone-1", notif.getString("id"))
        assertEquals("Ana", notif.getString("title"))
        assertEquals("phone", notif.getString("source"))
    }

    @Test
    fun `bridge js aceita todos os comandos de WebBridge e normaliza phone`() {
        val candidates = listOf(
            File("src/main/assets/web/js/bridge.js"),
            File("app/src/main/assets/web/js/bridge.js")
        )
        val bridgeFile = candidates.firstOrNull { it.exists() }
            ?: error("Arquivo bridge.js não encontrado")
        val content = bridgeFile.readText()

        val missing = WebBridge.ALLOWED_COMMANDS.filterNot { cmd ->
            content.contains("'$cmd'") || content.contains("\"$cmd\"")
        }
        assertTrue("Comandos de WebBridge ausentes em bridge.js: $missing", missing.isEmpty())
        assertTrue("bridge.js deve declarar DEFAULT_STATE.phone", content.contains("phone:"))
        assertTrue("bridge.js deve normalizar s.phone", content.contains("asObj(s.phone)"))
    }

    @Test
    fun `painel Iniciando avisa Wi-Fi sem dados e some quando tudo conecta`() {
        val waiting = HeadUnitUiState(
            config = HeadUnitConfig(obdDeviceMac = "00:11:22:33:44:55"),
            spotifyStatus = com.autodeck.headunit.media.SpotifyLinkStatus.FAILED
        )
        val early = WebExtras(netState = "NO_INTERNET", startupElapsedMs = 10_000L)
        val startup = StateDto.buildStateJson(waiting, early).getJSONObject("status").getJSONObject("startup")
        assertTrue(startup.getBoolean("active"))
        val items = startup.getJSONArray("items")
        assertEquals("net", items.getJSONObject(0).getString("key"))
        assertEquals("warn", items.getJSONObject(0).getString("state"))
        assertTrue(items.getJSONObject(0).getString("detail").contains("dados móveis"))
        assertEquals("wait", items.getJSONObject(1).getString("state"))
        assertEquals("Aguardando internet…", items.getJSONObject(2).getString("detail"))
        assertEquals(
            "NO_INTERNET",
            StateDto.buildStateJson(waiting, early).getJSONObject("status").getString("net")
        )

        val ready = waiting.copy(
            headUnit = waiting.headUnit.copy(obdStatus = LinkStatus.CONNECTED),
            spotifyStatus = com.autodeck.headunit.media.SpotifyLinkStatus.CONNECTED
        )
        val online = WebExtras(netState = "ONLINE", startupElapsedMs = 10_000L)
        assertFalse(
            StateDto.buildStateJson(ready, online).getJSONObject("status")
                .getJSONObject("startup").getBoolean("active")
        )

        // Depois de 2 minutos o painel some mesmo com algo pendente
        val late = WebExtras(netState = "OFFLINE", startupElapsedMs = StateDto.STARTUP_PANEL_MAX_MS + 1)
        assertFalse(
            StateDto.buildStateJson(waiting, late).getJSONObject("status")
                .getJSONObject("startup").getBoolean("active")
        )
    }

    @Test
    fun `serializa padrao de video e ajustes de imagem da camera de re em settings`() {
        val ui = HeadUnitUiState(
            config = HeadUnitConfig(
                cameraStandardMode = com.autodeck.protocol.camera.CameraVideoStandardMode.PAL_M,
                cameraBrightness = 62,
                cameraContrast = 55,
                cameraSaturation = 48
            ),
            cameraHardware = com.autodeck.headunit.hardware.CameraHardwareStatus(
                detectedStandard = com.autodeck.protocol.camera.AnalogVideoStandard.PAL_M,
                connectedDeviceLabel = "EasyCap STK1160 • Cam 1 • PAL-M (720×480)"
            )
        )
        val settings = StateDto.buildStateJson(ui).getJSONObject("settings")
        assertEquals("PAL_M", settings.getString("cameraStandardMode"))
        assertEquals("PAL_M", settings.getString("cameraDetectedStandard"))
        assertEquals(62, settings.getInt("cameraBrightness"))
        assertEquals(55, settings.getInt("cameraContrast"))
        assertEquals(48, settings.getInt("cameraSaturation"))
        assertTrue(settings.getString("cameraStatusLabel").contains("PAL-M"))
    }
}
