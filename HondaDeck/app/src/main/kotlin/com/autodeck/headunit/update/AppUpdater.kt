package com.autodeck.headunit.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.autodeck.headunit.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Botão "Atualizar app" (só na versão completo, a instalada pelo USB).
 *
 * 1. Lê `version.json` da release fixa `hondadeck-latest` no GitHub (publicada pelo
 *    workflow build-hondadeck.yml junto com os APKs).
 * 2. Se o `versionCode` de lá for maior que o instalado, baixa `HondaDeck-completo.apk`.
 * 3. Abre o instalador do Android (o usuário só toca em "Atualizar"). Mesmo pacote e mesma
 *    assinatura (keystore do repositório): configurações e dados são mantidos.
 *
 * A primeira vez o Android pede para liberar "Instalar apps desconhecidos" para o HondaDeck.
 * As chaves de API sobrevivem à troca pelo APK do GitHub (sem chaves) via [com.autodeck.headunit.data.BakedKeys].
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val RELEASE_BASE = "https://github.com/gabrieljoffre/AutoDeck/releases/download/hondadeck-latest/"
    const val VERSION_URL = RELEASE_BASE + "version.json"
    const val APK_URL = RELEASE_BASE + "HondaDeck-completo.apk"
    private const val USER_AGENT = "HondaDeck-Updater"

    const val HISTORY_URL = RELEASE_BASE + "versions.json"
    private const val DISPATCH_URL =
        "https://api.github.com/repos/gabrieljoffre/AutoDeck/actions/workflows/build-hondadeck.yml/dispatches"
    private const val DISPATCH_REF = "hondadeck-web"
    private const val PREFS = "app_updater"
    private const val KEY_GH_TOKEN = "github_token"
    private const val REBUILD_POLL_MS = 30_000L
    private const val REBUILD_MAX_MS = 25 * 60_000L

    enum class Status { IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, NEEDS_PERMISSION, REBUILDING, ERROR }

    data class UpdateState(
        val supported: Boolean = BuildConfig.HAS_SELF_UPDATE,
        val status: Status = Status.IDLE,
        val currentCode: Int = BuildConfig.VERSION_CODE,
        val currentName: String = BuildConfig.VERSION_NAME,
        val latestCode: Int = 0,
        val latestName: String = "",
        val latestDate: String = "",
        val progressPct: Int = 0,
        val message: String = "",
        val checkedAtMs: Long = 0L,
        /** Tela "Versões anteriores". */
        val history: List<VersionEntry> = emptyList(),
        val historyLoading: Boolean = false,
        val historyMessage: String = "",
        val rebuildCommit: String = "",
        val tokenSet: Boolean = false
    )

    data class RemoteVersion(
        val code: Int,
        val name: String,
        val date: String,
        val sizeBytes: Long,
        val commitFull: String = "",
        val rebuiltFrom: String = ""
    )

    /** Uma linha do versions.json. versionCode 0 = commit antigo, anterior ao histórico. */
    data class VersionEntry(
        val code: Int,
        val name: String,
        val date: String,
        val commit: String,
        val commitFull: String,
        val message: String,
        val rebuiltFrom: String
    ) {
        /** Commit de onde o código saiu (uma reconstrução aponta para o original). */
        val sourceCommit: String get() = rebuiltFrom.ifBlank { commitFull.ifBlank { commit } }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile
    private var job: Job? = null

    @Volatile
    private var historyJob: Job? = null

    @Volatile
    private var rebuildJob: Job? = null

    @Volatile
    private var remote: RemoteVersion? = null

    /** Lê se o token do GitHub já foi salvo (chamado quando a tela liga). */
    fun init(context: Context) {
        val set = token(context).isNotBlank()
        if (_state.value.tokenSet != set) _state.value = _state.value.copy(tokenSet = set)
    }

    /** Token do GitHub (só no tablet; nunca vai para a tela nem para o repositório). */
    fun setToken(context: Context, value: String) {
        val v = value.trim()
        prefs(context).edit().putString(KEY_GH_TOKEN, v).apply()
        _state.value = _state.value.copy(tokenSet = v.isNotBlank())
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun token(context: Context): String = prefs(context).getString(KEY_GH_TOKEN, "").orEmpty()

    /** Baixa a lista das últimas versões publicadas. */
    fun loadHistory() {
        if (!BuildConfig.HAS_SELF_UPDATE || historyJob?.isActive == true) return
        historyJob = scope.launch {
            _state.value = _state.value.copy(historyLoading = true, historyMessage = "Carregando versões...")
            runCatching { parseHistoryJson(httpGet(HISTORY_URL + "?t=" + System.currentTimeMillis() / 60_000L)) }
                .onSuccess { list ->
                    _state.value = _state.value.copy(
                        history = list,
                        historyLoading = false,
                        historyMessage = if (list.isEmpty()) "Nenhuma versão no histórico ainda" else ""
                    )
                }
                .onFailure { err ->
                    Log.w(TAG, "Falha ao ler histórico: ${err.message}")
                    _state.value = _state.value.copy(
                        historyLoading = false,
                        historyMessage = "Não deu para carregar as versões. Confira a internet."
                    )
                }
        }
    }

    fun parseHistoryJson(body: String): List<VersionEntry> {
        val arr = org.json.JSONArray(body)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val full = o.optString("commitFull")
            val short = o.optString("commit").ifBlank { full.take(7) }
            if (short.isBlank()) return@mapNotNull null
            VersionEntry(
                code = o.optInt("versionCode", 0),
                name = o.optString("versionName"),
                date = o.optString("builtAt"),
                commit = short,
                commitFull = full,
                message = o.optString("message"),
                rebuiltFrom = o.optString("rebuiltFrom")
            )
        }
    }

    /**
     * Voltar para uma versão: o Android recusa instalar um número de versão menor por cima,
     * então o GitHub gera de novo aquele commit com número novo e publica como a mais nova.
     * O tablet espera ficar pronto (uns 8 min) e aí é só tocar em "Atualizar agora".
     */
    fun rebuild(context: Context, commit: String) {
        if (!BuildConfig.HAS_SELF_UPDATE) return
        val sha = commit.trim()
        if (sha.length < 40 || !sha.all { it.isLetterOrDigit() }) {
            _state.value = _state.value.copy(status = Status.ERROR, message = "Commit inválido para gerar de novo")
            return
        }
        val tk = token(context)
        if (tk.isBlank()) {
            _state.value = _state.value.copy(
                status = Status.ERROR,
                message = "Salve o token do GitHub abaixo para poder voltar de versão"
            )
            return
        }
        rebuildJob?.cancel()
        rebuildJob = scope.launch {
            _state.value = _state.value.copy(
                status = Status.REBUILDING,
                rebuildCommit = sha,
                progressPct = 0,
                message = "Pedindo ao GitHub a versão ${sha.take(7)}..."
            )
            try {
                dispatchRebuild(tk, sha)
                val started = System.currentTimeMillis()
                while (true) {
                    delay(REBUILD_POLL_MS)
                    val elapsed = System.currentTimeMillis() - started
                    val r = runCatching { fetchRemoteVersion() }.getOrNull()
                    if (r != null && r.rebuiltFrom.equals(sha, ignoreCase = true) && r.code > BuildConfig.VERSION_CODE) {
                        remote = r
                        _state.value = _state.value.copy(
                            status = Status.AVAILABLE,
                            latestCode = r.code,
                            latestName = r.name,
                            latestDate = r.date,
                            progressPct = 0,
                            rebuildCommit = "",
                            checkedAtMs = System.currentTimeMillis(),
                            message = "Versão ${sha.take(7)} pronta. Toque em Atualizar agora."
                        )
                        loadHistory()
                        return@launch
                    }
                    if (elapsed > REBUILD_MAX_MS) error("o GitHub demorou demais (mais de 25 min)")
                    val min = elapsed / 60_000L
                    _state.value = _state.value.copy(
                        progressPct = ((elapsed * 100) / (9 * 60_000L)).toInt().coerceIn(1, 95),
                        message = "GitHub gerando a versão ${sha.take(7)}... ${min} min (leva uns 8 min)"
                    )
                }
            } catch (err: kotlinx.coroutines.CancellationException) {
                throw err
            } catch (err: Exception) {
                Log.w(TAG, "Reconstrução falhou: ${err.message}", err)
                _state.value = _state.value.copy(
                    status = Status.ERROR,
                    rebuildCommit = "",
                    message = "Não deu para voltar de versão: ${err.message ?: "erro desconhecido"}"
                )
            }
        }
    }

    fun cancelRebuild() {
        if (rebuildJob?.isActive != true) return
        rebuildJob?.cancel()
        _state.value = _state.value.copy(
            status = Status.IDLE,
            rebuildCommit = "",
            progressPct = 0,
            message = "Espera cancelada (o GitHub pode terminar mesmo assim; use Procurar atualização)"
        )
    }

    private fun dispatchRebuild(token: String, sha: String) {
        val conn = open(DISPATCH_URL).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val body = JSONObject()
                .put("ref", DISPATCH_REF)
                .put("inputs", JSONObject().put("commit", sha))
                .toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            when (val code = conn.responseCode) {
                in 200..299 -> Unit
                401 -> error("token do GitHub inválido ou vencido")
                403, 404 -> error("o token não tem permissão de Actions no AutoDeck (HTTP $code)")
                422 -> error("o GitHub recusou o pedido (HTTP 422)")
                else -> error("GitHub respondeu HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Consulta a versão publicada. [quiet] = checagem automática (não mostra erro de rede). */
    fun check(quiet: Boolean = false) {
        if (!BuildConfig.HAS_SELF_UPDATE || job?.isActive == true) return
        if (rebuildJob?.isActive == true) return // esperando o GitHub gerar a versão escolhida
        job = scope.launch {
            if (!quiet) _state.value = _state.value.copy(status = Status.CHECKING, message = "Procurando atualização...")
            val result = runCatching { fetchRemoteVersion() }
            result.onSuccess { r ->
                remote = r
                val newer = r.code > BuildConfig.VERSION_CODE
                _state.value = _state.value.copy(
                    status = if (newer) Status.AVAILABLE else Status.UP_TO_DATE,
                    latestCode = r.code,
                    latestName = r.name,
                    latestDate = r.date,
                    progressPct = 0,
                    checkedAtMs = System.currentTimeMillis(),
                    message = if (newer) "Nova versão ${r.name} disponível" else "O app já está na versão mais nova"
                )
            }.onFailure { err ->
                Log.w(TAG, "Falha ao consultar versão: ${err.message}")
                _state.value = if (quiet) {
                    _state.value.copy(status = Status.IDLE)
                } else {
                    _state.value.copy(status = Status.ERROR, message = "Sem conexão com o GitHub. Tente de novo com internet.")
                }
            }
        }
    }

    /** Baixa o APK novo e abre o instalador do Android. */
    fun downloadAndInstall(context: Context) {
        if (!BuildConfig.HAS_SELF_UPDATE || job?.isActive == true) return
        val appContext = context.applicationContext
        if (!canInstall(appContext)) {
            _state.value = _state.value.copy(
                status = Status.NEEDS_PERMISSION,
                message = "Ative \"Permitir desta fonte\" para o HondaDeck e toque em Atualizar de novo."
            )
            openInstallPermissionScreen(appContext)
            return
        }
        job = scope.launch {
            try {
                val r = remote ?: fetchRemoteVersion().also { remote = it }
                if (r.code <= BuildConfig.VERSION_CODE) {
                    _state.value = _state.value.copy(status = Status.UP_TO_DATE, message = "O app já está na versão mais nova")
                    return@launch
                }
                _state.value = _state.value.copy(status = Status.DOWNLOADING, progressPct = 0, message = "Baixando ${r.name}...")
                val apk = downloadApk(appContext, r)
                verifyApk(appContext, apk, r)
                _state.value = _state.value.copy(status = Status.READY, progressPct = 100, message = "Toque em Atualizar na janela do Android")
                launchInstaller(appContext, apk)
            } catch (err: Exception) {
                Log.w(TAG, "Atualização falhou: ${err.message}", err)
                _state.value = _state.value.copy(status = Status.ERROR, message = "Não deu para atualizar: ${err.message ?: "erro desconhecido"}")
            }
        }
    }

    private fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    private fun openInstallPermissionScreen(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "Tela de permissão indisponível: ${it.message}") }
    }

    private fun fetchRemoteVersion(): RemoteVersion {
        val body = httpGet(VERSION_URL + "?t=" + System.currentTimeMillis() / 60_000L)
        return parseVersionJson(body)
    }

    fun parseVersionJson(body: String): RemoteVersion {
        val json = JSONObject(body)
        val code = json.optInt("versionCode", 0)
        require(code > 0) { "version.json sem versionCode" }
        return RemoteVersion(
            code = code,
            name = json.optString("versionName").ifBlank { code.toString() },
            date = json.optString("builtAt"),
            sizeBytes = json.optLong("completoBytes", 0L),
            commitFull = json.optString("commitFull"),
            rebuiltFrom = json.optString("rebuiltFrom")
        )
    }

    private fun httpGet(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = true // GitHub redireciona para objects.githubusercontent.com
            setRequestProperty("User-Agent", USER_AGENT)
        }

    private fun downloadApk(context: Context, r: RemoteVersion): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "HondaDeck-completo-${r.code}.apk")
        val conn = open(APK_URL)
        try {
            if (conn.responseCode !in 200..299) error("download HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.sizeBytes
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                _state.value = _state.value.copy(progressPct = pct, message = "Baixando ${r.name}... $pct%")
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (r.sizeBytes > 0 && target.length() != r.sizeBytes) {
            target.delete()
            error("arquivo incompleto (${target.length()} de ${r.sizeBytes} bytes)")
        }
        return target
    }

    /** Confere se o arquivo é mesmo o HondaDeck e é mais novo antes de abrir o instalador. */
    private fun verifyApk(context: Context, apk: File, r: RemoteVersion) {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: error("APK baixado está corrompido")
        require(info.packageName == context.packageName) { "APK de outro aplicativo (${info.packageName})" }
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else info.versionCode
        require(code == r.code) { "versão do APK ($code) diferente do anunciado (${r.code})" }
    }

    private fun launchInstaller(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (err: ActivityNotFoundException) {
            error("instalador do Android não encontrado")
        }
    }
}
