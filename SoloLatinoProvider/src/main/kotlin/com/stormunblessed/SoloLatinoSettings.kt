package com.stormunblessed

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.StateListDrawable
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.mainPageOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.app.Activity
import android.app.Application
import android.content.ContextWrapper
import android.os.Bundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import java.lang.ref.WeakReference
import android.view.WindowManager
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicLong

data class SectionItem(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
)

data class GenreOption(
    val value: String,
    val label: String,
)

data class PlatformOption(
    val name: String,
    val url: String,
)

data class MetadataSyncResult(
    val genres: List<GenreOption> = emptyList(),
    val platforms: List<PlatformOption> = emptyList(),
)

data class SoloLatinoFilters(
    val enabled: Boolean = false,
    val genero: String = "",
    val year: Int = 0,
    val nota: Int = 0,
    val sort: String = "popular",
)

object SoloLatinoSectionStore {
    private const val PREFS_NAME = "sololatino_prefs"
    private const val KEY_SECTIONS = "custom_sections_v1"
    private const val KEY_FILTERS = "global_filters_v1"
    private const val KEY_GENRES = "cached_genres_v1"
    private const val KEY_GENRES_INITIAL_SYNCED = "genres_initial_synced_v1"
    private const val KEY_GENRES_UPDATED_AT = "genres_updated_at_v1"
    private const val KEY_PLATFORMS = "cached_platforms_v1"
    private const val KEY_PLATFORMS_INITIAL_SYNCED = "platforms_initial_synced_v1"
    private const val KEY_PLATFORMS_UPDATED_AT = "platforms_updated_at_v1"
    private const val KEY_METADATA_MANUAL_DATE = "metadata_manual_date_v1"
    private const val KEY_METADATA_MANUAL_COUNT = "metadata_manual_count_v1"
    private const val MIN_REAL_GENRES = 3
    private const val MIN_REAL_PLATFORMS = 2

    const val MAX_MANUAL_METADATA_UPDATES_PER_DAY = 2
    
    @Volatile
    private var prefs: SharedPreferences? = null

    private val syncGeneration = AtomicLong(0L)
    private val activeSyncToken = AtomicLong(0L)
    
    val isFetchingMetadata: Boolean
        get() = activeSyncToken.get() != 0L

    fun beginMetadataSync(): Long? {
        val token = syncGeneration.incrementAndGet()
        return if (activeSyncToken.compareAndSet(0L, token)) token else null
    }

    fun endMetadataSync(token: Long) {
        activeSyncToken.compareAndSet(token, 0L)
    }

    val sortOptions: List<Pair<String, String>> = listOf(
        "popular" to "popular (Más popular)",
        "updated" to "updated (Más reciente)",
        "rating" to "rating (Mejor nota)",
        "az" to "az (Alfabético A-Z)",
    )

    private val validSortKeys: Set<String> = sortOptions.map { it.first }.toSet()

    val defaultGenres: List<GenreOption> = listOf(
        GenreOption("", "Género: Todos"),
        GenreOption("accion", "Acción"),
        GenreOption("animacion", "Animación"),
        GenreOption("anime", "Anime"),
        GenreOption("aventura", "Aventura"),
        GenreOption("belica", "Bélica"),
        GenreOption("ciencia-ficcion", "Ciencia Ficción"),
        GenreOption("comedia", "Comedia"),
        GenreOption("crimen", "Crimen"),
        GenreOption("documental", "Documental"),
        GenreOption("drama", "Drama"),
        GenreOption("familia", "Familia"),
        GenreOption("fantasia", "Fantasía"),
        GenreOption("historia", "Historia"),
        GenreOption("misterio", "Misterio"),
        GenreOption("musica", "Música"),
        GenreOption("romance", "Romance"),
        GenreOption("suspense", "Suspense"),
        GenreOption("terror", "Terror"),
        GenreOption("western", "Western"),
    )

    val defaultPlatforms: List<PlatformOption> = listOf(
        PlatformOption("Netflix", "red/netflix"),
        PlatformOption("Amazon Prime Video", "red/amazon-prime-video"),
        PlatformOption("Tokyo Mx", "red/tokyo-mx"),
        PlatformOption("Disney+", "red/disney"),
        PlatformOption("Apple TV+", "red/apple-tv"),
        PlatformOption("Tv Tokyo", "red/tv-tokyo"),
        PlatformOption("Hulu", "red/hulu"),
        PlatformOption("At-X", "red/at-x"),
        PlatformOption("HBO Max", "red/hbo-max"),
        PlatformOption("HBO", "red/hbo"),
        PlatformOption("Bs11", "red/bs11"),
        PlatformOption("Nbc", "red/nbc"),
    )

    val defaultFilters: SoloLatinoFilters = SoloLatinoFilters()

    val defaultSections: List<SectionItem> = listOf(
        SectionItem("Películas", "peliculas", enabled = true),
        SectionItem("Series", "series", enabled = true),
        SectionItem("Animes", "animes", enabled = true),
        SectionItem("Doramas", "doramas", enabled = true),
    )

    @Synchronized
    fun init(context: Context) {
        if (prefs == null) {
            val appContext = context.applicationContext ?: context
            prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    @Synchronized
    fun release() {
        prefs = null
        activeSyncToken.set(0L)
    }

    fun validSort(raw: String): String =
        raw.trim().lowercase().takeIf { it in validSortKeys } ?: "popular"

    fun getSections(): List<SectionItem> {
        val raw = prefs?.getString(KEY_SECTIONS, null).orEmpty()
        if (raw.isBlank()) return defaultSections

        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    val url = normalizeUrl(obj.optString("url"))
                    if (name.isNotBlank() && url.isNotBlank()) {
                        add(SectionItem(name, url, obj.optBoolean("enabled", true)))
                    }
                }
            }.ifEmpty { defaultSections }
        }.getOrDefault(defaultSections)
    }

    fun saveSections(sections: List<SectionItem>) {
        val arr = JSONArray()
        sections.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("name", item.name.trim())
                    put("url", normalizeUrl(item.url))
                    put("enabled", item.enabled)
                }
            )
        }
        prefs?.edit()?.putString(KEY_SECTIONS, arr.toString())?.commit()
    }

    fun getFilters(): SoloLatinoFilters {
        val raw = prefs?.getString(KEY_FILTERS, null).orEmpty()
        if (raw.isBlank()) return defaultFilters

        return runCatching {
            val obj = JSONObject(raw)
            SoloLatinoFilters(
                enabled = obj.optBoolean("enabled", false),
                genero = obj.optString("genero", "").trim().lowercase(),
                year = obj.optInt("year", 0).takeIf { it > 0 } ?: 0,
                nota = obj.optInt("nota", 0).coerceIn(0, 9),
                sort = validSort(obj.optString("sort", "popular")),
            )
        }.getOrDefault(defaultFilters)
    }

    fun saveFilters(filters: SoloLatinoFilters) {
        val clean = SoloLatinoFilters(
            enabled = filters.enabled,
            genero = filters.genero.trim().lowercase(),
            year = filters.year.takeIf { it > 0 } ?: 0,
            nota = filters.nota.coerceIn(0, 9),
            sort = validSort(filters.sort),
        )
        val obj = JSONObject().apply {
            put("enabled", clean.enabled)
            put("genero", clean.genero)
            put("year", clean.year)
            put("nota", clean.nota)
            put("sort", clean.sort)
        }
        prefs?.edit()?.putString(KEY_FILTERS, obj.toString())?.commit()
    }

    // --- Géneros ---

    fun getGenres(): List<GenreOption> {
        val raw = prefs?.getString(KEY_GENRES, null).orEmpty()
        if (raw.isBlank()) return defaultGenres

        return runCatching {
            val arr = JSONArray(raw)
            val parsed = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val value = obj.optString("value", "").trim().lowercase()
                    val label = obj.optString("label", "").trim()
                    if (label.isNotBlank()) add(GenreOption(value, label))
                }
            }
            if (parsed.count { it.value.isNotBlank() } >= MIN_REAL_GENRES) {
                ensureAllOptionFirst(parsed)
            } else {
                defaultGenres
            }
        }.getOrDefault(defaultGenres)
    }

    fun getGenresUpdatedAt(): String =
        prefs?.getString(KEY_GENRES_UPDATED_AT, "").orEmpty()

    fun isInitialGenresSynced(): Boolean =
        prefs?.getBoolean(KEY_GENRES_INITIAL_SYNCED, false) ?: false

    fun parseGenresFromDocument(document: Document): List<GenreOption> {
        val options = document.select("select[name=genero] option")
        if (options.isEmpty()) return emptyList()

        val seen = LinkedHashMap<String, GenreOption>()
        options.forEach { opt ->
            val slug = opt.attr("value").trim().lowercase()
            val label = opt.text().trim()
            if (label.isBlank()) return@forEach
            if (!seen.containsKey(slug)) {
                seen[slug] = GenreOption(
                    value = slug,
                    label = if (slug.isEmpty()) "Género: Todos" else label
                )
            }
        }
        return ensureAllOptionFirst(seen.values.toList())
    }

    private fun ensureAllOptionFirst(items: List<GenreOption>): List<GenreOption> {
        val list = items.toMutableList()
        val allIdx = list.indexOfFirst { it.value.isEmpty() }
        if (allIdx < 0) {
            list.add(0, GenreOption("", "Género: Todos"))
        } else if (allIdx > 0) {
            val allItem = list.removeAt(allIdx)
            list.add(0, allItem)
        }
        return list
    }

    fun saveGenres(genres: List<GenreOption>, markInitialSynced: Boolean = true): Boolean {
        val normalized = ensureAllOptionFirst(genres)
        if (normalized.count { it.value.isNotBlank() } < MIN_REAL_GENRES) return false

        val arr = JSONArray()
        normalized.forEach { g ->
            arr.put(
                JSONObject().apply {
                    put("value", g.value.trim().lowercase())
                    put("label", g.label.trim())
                }
            )
        }
        val editor = prefs?.edit() ?: return false
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        editor.putString(KEY_GENRES, arr.toString())
        editor.putString(KEY_GENRES_UPDATED_AT, stamp)
        if (markInitialSynced) {
            editor.putBoolean(KEY_GENRES_INITIAL_SYNCED, true)
        }
        editor.commit()
        return true
    }

    @Synchronized
    fun trySaveGenresFromDocument(document: Document): Boolean {
        if (isInitialGenresSynced()) return false
        val parsed = parseGenresFromDocument(document)
        val saved = saveGenres(parsed, markInitialSynced = true)
        if (saved) {
            Log.d(
                "SoloLatino",
                "GENRES initial sync ok: ${parsed.count { it.value.isNotBlank() }} géneros"
            )
        }
        return saved
    }

    // --- Plataformas ---

    fun getPlatforms(): List<PlatformOption> {
        val raw = prefs?.getString(KEY_PLATFORMS, null).orEmpty()
        if (raw.isBlank()) return defaultPlatforms

        return runCatching {
            val arr = JSONArray(raw)
            val parsed = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    val url = normalizeUrl(obj.optString("url", ""))
                    if (name.isNotBlank() && url.isNotBlank()) {
                        add(PlatformOption(name, url))
                    }
                }
            }.distinctBy { it.url.lowercase() }
            if (parsed.size >= MIN_REAL_PLATFORMS) parsed else defaultPlatforms
        }.getOrDefault(defaultPlatforms)
    }

    fun getPlatformsUpdatedAt(): String =
        prefs?.getString(KEY_PLATFORMS_UPDATED_AT, "").orEmpty()

    fun isInitialPlatformsSynced(): Boolean =
        prefs?.getBoolean(KEY_PLATFORMS_INITIAL_SYNCED, false) ?: false

    fun parsePlatformsFromDocument(document: Document): List<PlatformOption> {
        val candidates = document.select("a[href*='/red/']:has(img.platform-logo)")
            .ifEmpty { document.select("div.grid a[href*='/red/']") }
            .ifEmpty { document.select("a[href*='/red/']") }
        if (candidates.isEmpty()) return emptyList()

        val seen = LinkedHashMap<String, PlatformOption>()
        candidates.forEach { link ->
            val rawHref = link.attr("href").trim()
            if (rawHref.isBlank()) return@forEach
            val normalized = normalizeUrl(rawHref)
            val isPlatformPath = normalized.startsWith("red/", ignoreCase = true) ||
                normalized.contains("/red/", ignoreCase = true)
            if (!isPlatformPath) return@forEach

            val rawName = link.selectFirst("span")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: link.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: link.text().trim()
            if (rawName.isBlank()) return@forEach

            val key = normalized.lowercase()
            if (!seen.containsKey(key)) {
                seen[key] = PlatformOption(name = rawName, url = normalized)
            }
        }
        return seen.values.toList()
    }

    fun savePlatforms(platforms: List<PlatformOption>, markInitialSynced: Boolean = true): Boolean {
        val clean = platforms
            .mapNotNull { p ->
                val name = p.name.trim()
                val url = normalizeUrl(p.url)
                if (name.isBlank() || url.isBlank()) null else PlatformOption(name, url)
            }
            .distinctBy { it.url.lowercase() }
        if (clean.size < MIN_REAL_PLATFORMS) return false

        val arr = JSONArray()
        clean.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("name", p.name)
                    put("url", p.url)
                }
            )
        }
        val editor = prefs?.edit() ?: return false
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        editor.putString(KEY_PLATFORMS, arr.toString())
        editor.putString(KEY_PLATFORMS_UPDATED_AT, stamp)
        if (markInitialSynced) {
            editor.putBoolean(KEY_PLATFORMS_INITIAL_SYNCED, true)
        }
        editor.commit()
        return true
    }

    @Synchronized
    fun trySavePlatformsFromDocument(document: Document): Boolean {
        if (isInitialPlatformsSynced()) return false
        val parsed = parsePlatformsFromDocument(document)
        val saved = savePlatforms(parsed, markInitialSynced = true)
        if (saved) {
            Log.d("SoloLatino", "PLATFORMS initial sync ok: ${parsed.size} plataformas")
        }
        return saved
    }

    // --- Límite diario compartido (géneros + plataformas en 1 petición) ---

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    @Synchronized
    fun getRemainingManualMetadataUpdates(): Int {
        val p = prefs ?: return MAX_MANUAL_METADATA_UPDATES_PER_DAY
        val storedDate = p.getString(KEY_METADATA_MANUAL_DATE, "").orEmpty()
        if (storedDate != todayKey()) return MAX_MANUAL_METADATA_UPDATES_PER_DAY
        val used = p.getInt(KEY_METADATA_MANUAL_COUNT, 0).coerceAtLeast(0)
        return (MAX_MANUAL_METADATA_UPDATES_PER_DAY - used).coerceAtLeast(0)
    }

    @Synchronized
    fun consumeManualMetadataUpdate(): Boolean {
        val p = prefs ?: return false
        val today = todayKey()
        val storedDate = p.getString(KEY_METADATA_MANUAL_DATE, "").orEmpty()
        val used = if (storedDate == today) p.getInt(KEY_METADATA_MANUAL_COUNT, 0).coerceAtLeast(0) else 0
        if (used >= MAX_MANUAL_METADATA_UPDATES_PER_DAY) return false
        p.edit()
            .putString(KEY_METADATA_MANUAL_DATE, today)
            .putInt(KEY_METADATA_MANUAL_COUNT, used + 1)
            .commit()
        return true
    }

    fun filtersSummary(filters: SoloLatinoFilters): String {
        if (!filters.enabled) return "Desactivados (cada apartado usa su URL tal cual)"
        val genLabel = if (filters.genero.isBlank()) {
            "Todos (genero=)"
        } else {
            getGenres().firstOrNull { it.value == filters.genero }?.label ?: filters.genero
        }
        val yr = if (filters.year > 0) filters.year.toString() else "0 (Todos)"
        val rating = if (filters.nota > 0) "${filters.nota}+" else "0 (Todas)"
        return "Activos · Género: $genLabel · Año: $yr · Nota: $rating · Sort: ${validSort(filters.sort)}"
    }

    fun getEnabledMainPage(): List<MainPageData> {
        val enabled = getSections()
            .filter { it.enabled && it.name.isNotBlank() && it.url.isNotBlank() }
            .ifEmpty { defaultSections.filter { it.enabled } }
        Log.d("SoloLatino", "MAINPAGE -> ${enabled.joinToString { "${it.name}(${it.url})" }}")
        return mainPageOf(*enabled.map { it.url to it.name }.toTypedArray())
    }

    /**
     * Normaliza rutas relativas o URLs completas pegadas desde el navegador:
     * - Quita dominio sololatino.net si está presente (conserva otros dominios si cambia el mirror).
     * - Quita page=N para no chocar con la paginación de getMainPage.
     * - Quita orden=popularidad o sort=popular cuando es el único filtro (evita 404).
     * - Codifica espacios y "ñ" sin recodificar "%C3%B1" ya existente.
     */
    fun normalizeUrl(raw: String): String {
        val noFragment = raw.trim().substringBefore('#')
        if (noFragment.isBlank()) return ""

        val qIdx = noFragment.indexOf('?')
        val rawPath = if (qIdx >= 0) noFragment.substring(0, qIdx) else noFragment
        val rawQuery = if (qIdx >= 0) noFragment.substring(qIdx + 1) else ""

        val siteRegex = Regex("""^(?:https?://)?(?:www\.)?sololatino\.net(?:/|$)""", RegexOption.IGNORE_CASE)
        val cleanPath = when {
            siteRegex.containsMatchIn(rawPath) -> rawPath.replaceFirst(siteRegex, "").trim('/')
            rawPath.startsWith("http://", ignoreCase = true) ||
                rawPath.startsWith("https://", ignoreCase = true) -> rawPath.trimEnd('/')
            else -> rawPath.trim('/')
        }
        if (cleanPath.isBlank()) return ""

        val encodedPath = encodeSpecials(cleanPath)
        val queryParams = rawQuery
            .split("&")
            .filter { it.isNotBlank() }
            .filterNot { it.substringBefore('=').equals("page", ignoreCase = true) }
            .toMutableList()

        if (queryParams.size == 1 && (
                queryParams[0].equals("orden=popularidad", ignoreCase = true) ||
                    queryParams[0].equals("sort=popular", ignoreCase = true)
                )
        ) {
            queryParams.clear()
        }

        val cleanQuery = queryParams.joinToString("&") { encodeSpecials(it) }
        return if (cleanQuery.isEmpty()) encodedPath else "$encodedPath?$cleanQuery"
    }

    /**
     * Aplica los filtros globales en orden estricto:
     *   genero=<valor o vacío>&año=<0 o año>&nota=<0..9>&sort=<popular|updated|rating|az>
     * Si el apartado ya tiene genero=..., lo conserva.
     */
    fun applyFilters(
        rawUrl: String,
        filters: SoloLatinoFilters = getFilters(),
        urlEncode: Boolean = true,
    ): String {
        val noFragment = rawUrl.trim().substringBefore('#')
        if (!filters.enabled || noFragment.isBlank()) return noFragment

        val qIdx = noFragment.indexOf('?')
        val basePath = if (qIdx >= 0) noFragment.substring(0, qIdx) else noFragment
        val rawQuery = if (qIdx >= 0) noFragment.substring(qIdx + 1) else ""

        var existingGenero = ""
        val otherParams = mutableListOf<String>()
        val managedKeys = setOf("genero", "año", "a%c3%b1o", "ano", "nota", "sort", "orden", "page")

        rawQuery.split('&').filter { it.isNotBlank() }.forEach { pair ->
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            val lowerKey = key.lowercase()
            when {
                lowerKey == "genero" && value.isNotBlank() -> existingGenero = value
                lowerKey in managedKeys -> Unit
                else -> otherParams += pair
            }
        }

        val rawGenero = existingGenero.ifBlank { filters.genero.trim() }
        val finalGenero = if (urlEncode) encodeSpecials(rawGenero) else rawGenero
        val finalYear = filters.year.takeIf { it > 0 } ?: 0
        val finalNota = filters.nota.coerceIn(0, 9)
        val finalSort = validSort(filters.sort)
        val yearKey = if (urlEncode) encodeSpecials("año") else "año"

        val finalParams = otherParams + listOf(
            "genero=$finalGenero",
            "$yearKey=$finalYear",
            "nota=$finalNota",
            "sort=$finalSort",
        )
        return "$basePath?${finalParams.joinToString("&")}"
    }

    private fun encodeSpecials(value: String): String = value
        .replace(" ", "%20")
        .replace("ñ", "%C3%B1")
        .replace("Ñ", "%C3%91")
}

object SoloLatinoSettingsDialog {
    private const val TAG = "SoloLatino"
    private enum class RowAction { CHECK, INFO, UP, DOWN, EDIT }
    private val controllersLock = Any()
    private val activeControllers = mutableSetOf<DialogLifecycleController>()

    private fun registerController(controller: DialogLifecycleController) {
        synchronized(controllersLock) {
            activeControllers.add(controller)
        }
    }

    private fun unregisterController(controller: DialogLifecycleController) {
        synchronized(controllersLock) {
            activeControllers.remove(controller)
        }
    }

    fun releaseAll() {
        val snapshot = synchronized(controllersLock) {
            activeControllers.toList().also { activeControllers.clear() }
        }
        snapshot.forEach { it.dismissAndRelease() }
    }

    private fun dismissDialogSafely(dialog: AlertDialog) {
        runCatching {
            if (dialog.isShowing) {
                dialog.dismiss()
            }
        }.onFailure { e ->
            Log.w(TAG, "Error al cerrar AlertDialog de ajustes: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun showToast(context: Context, message: String, duration: Int) {
        val appContext = context.applicationContext ?: context
        Toast.makeText(appContext, message, duration).show()
    }

    fun show(
        context: Context,
        parentJob: Job? = null,
        fetchMetadata: (suspend () -> MetadataSyncResult?)? = null,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val contextRef = WeakReference(context)
            Handler(Looper.getMainLooper()).post {
                val ctx = contextRef.get() ?: return@post
                if (parentJob != null && !parentJob.isActive) return@post
                showOnMain(ctx, parentJob, fetchMetadata)
            }
            return
        }
        showOnMain(context, parentJob, fetchMetadata)
    }

    private fun showOnMain(
        context: Context,
        parentJob: Job?,
        fetchMetadata: (suspend () -> MetadataSyncResult?)?,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (resolveLiveActivity(context) == null) {
            Log.w(TAG, "Se omitió diálogo principal de ajustes: contexto sin Activity viva")
            return
        }

        SoloLatinoSectionStore.init(context)

        val textPrimary = resolveColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveColor(context, android.R.attr.textColorSecondary, Color.LTGRAY)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 18)
            setPadding(pad, dp(context, 14), pad, dp(context, 8))
        }

        val sectionsSummaryTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 4), 0, dp(context, 12))
        }

        val filtersSummaryTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 4), 0, dp(context, 6))
        }

        fun refreshSummaries() {
            val sections = SoloLatinoSectionStore.getSections()
            val visibleCount = sections.count { it.enabled }
            sectionsSummaryTv.text = "Apartados: $visibleCount visibles de ${sections.size} configurados."
            filtersSummaryTv.text = "Filtros: ${SoloLatinoSectionStore.filtersSummary(SoloLatinoSectionStore.getFilters())}"
        }

        var mainController: DialogLifecycleController? = null

        val sectionsBtn = Button(context).apply {
            text = "Apartados (ordenar, ocultar y plataformas)"
            isAllCaps = false
            setTextColor(textPrimary)
            setOnClickListener {
                if (mainController?.isAlive() != true) return@setOnClickListener
                showSectionsDialog(context, parentJob, fetchMetadata) {
                    if (mainController?.isAlive() == true) refreshSummaries()
                }
            }
        }

        val filtersBtn = Button(context).apply {
            text = "Filtros (género, año, nota y sort)"
            isAllCaps = false
            setTextColor(textPrimary)
            setOnClickListener {
                if (mainController?.isAlive() != true) return@setOnClickListener
                showFiltersDialog(context, parentJob, fetchMetadata) {
                    if (mainController?.isAlive() == true) refreshSummaries()
                }
            }
        }

        root.addView(sectionsBtn)
        root.addView(sectionsSummaryTv)
        root.addView(filtersBtn)
        root.addView(filtersSummaryTv)

        refreshSummaries()

        val dialog = AlertDialog.Builder(context)
            .setTitle("Ajustes de SoloLatino")
            .setView(root)
            .setNegativeButton("Cerrar", null)
            .create()

        mainController = showManagedDialog(context, parentJob, dialog)
    }

    private fun findActivity(context: Context?): Activity? {
        var current = context
        var depth = 0
        while (current is ContextWrapper && depth < 16) {
            if (current is Activity) return current
            current = current.baseContext
            depth++
        }
        return current as? Activity
    }

    private fun isActivityAlive(activity: Activity?): Boolean {
        if (activity == null) return false
        if (activity.isFinishing) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed) {
            return false
        }
        return true
    }

    private fun resolveLiveActivity(context: Context?): Activity? {
        val activity = findActivity(context)
        return if (isActivityAlive(activity)) activity else null
    }

    private fun showManagedDialog(
        context: Context,
        parentJob: Job?,
        dialog: AlertDialog,
    ): DialogLifecycleController? {
        if (parentJob != null && !parentJob.isActive) return null
        val activity = resolveLiveActivity(context) ?: run {
            Log.w(TAG, "No se mostró AlertDialog: Activity no válida, finalizándose o destruida")
            return null
        }
        val controller = DialogLifecycleController(
            activity = activity,
            dialog = dialog,
            parentJob = parentJob,
        )
        registerController(controller)
        if (!controller.isAliveBeforeShow()) {
            controller.release()
            return null
        }
        val shown = try {
            dialog.show()
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "No se pudo mostrar AlertDialog (BadTokenException): ${e.message}")
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "No se pudo mostrar AlertDialog (IllegalStateException): ${e.message}")
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "No se pudo mostrar AlertDialog (IllegalArgumentException): ${e.message}")
            false
        }
        if (!shown) {
            controller.release()
            return null
        }
        if (!controller.isAlive()) {
            dismissDialogSafely(dialog)
            controller.release()
            return null
        }
        return controller
    }

    private class SyncUiCallbacks(
        @Volatile var setLoading: ((Boolean) -> Unit)?,
        @Volatile var onComplete: ((Boolean, Boolean, MetadataSyncResult?) -> Unit)?,
    ) {
        fun clear() {
            setLoading = null
            onComplete = null
        }
    }

    private class DialogLifecycleController(
        activity: Activity,
        dialog: AlertDialog,
        private val parentJob: Job?,
    ) {
        private val lock = Any()
        private val job = if (parentJob != null) SupervisorJob(parentJob) else SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val dialogRef = WeakReference(dialog)
        private val activityRef = WeakReference(activity)
        private val applicationRef = activity.application?.let { WeakReference(it) }
        private var activeCallbacks: SyncUiCallbacks? = null
        private var pendingUiRunnable: Runnable? = null

        @Volatile
        private var released = false

        private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) {
                if (a === activityRef.get() && a.isFinishing) {
                    dismissAndRelease()
                }
            }
            override fun onActivityStopped(a: Activity) {
                if (a === activityRef.get() && a.isFinishing) {
                    dismissAndRelease()
                }
            }
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) {
                if (a === activityRef.get()) {
                    dismissAndRelease()
                }
            }
        }

        init {
            applicationRef?.get()?.registerActivityLifecycleCallbacks(lifecycleCallbacks)
            dialog.setOnDismissListener {
                release()
            }
        }

        fun attachCallbacks(callbacks: SyncUiCallbacks): Boolean = synchronized(lock) {
            if (released || !isAliveUnsafe()) {
                callbacks.clear()
                return false
            }
            activeCallbacks?.clear()
            activeCallbacks = callbacks
            true
        }

        fun finishCallbacks(callbacks: SyncUiCallbacks) {
            synchronized(lock) {
                if (activeCallbacks === callbacks) {
                    activeCallbacks = null
                }
            }
            callbacks.clear()
        }

        fun postIfAlive(action: (SyncUiCallbacks) -> Unit): Boolean {
            val runnable = Runnable {
                val cbToRun: SyncUiCallbacks?
                val cbToClear: SyncUiCallbacks?
                synchronized(lock) {
                    pendingUiRunnable = null
                    if (!released && isAliveUnsafe()) {
                        cbToRun = activeCallbacks
                        cbToClear = null
                    } else {
                        cbToRun = null
                        cbToClear = activeCallbacks
                        activeCallbacks = null
                    }
                }
                cbToClear?.clear()
                if (cbToRun == null) return@Runnable
                try {
                    action(cbToRun)
                } finally {
                    finishCallbacks(cbToRun)
                }
            }
            return synchronized(lock) {
                if (released || !isAliveUnsafe()) {
                    false
                } else {
                    pendingUiRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingUiRunnable = runnable
                    val ok = mainHandler.post(runnable)
                    if (!ok) pendingUiRunnable = null
                    ok
                }
            }
        }

        fun isAliveBeforeShow(): Boolean = synchronized(lock) {
            !released && isParentAndActivityAliveUnsafe()
        }

        fun isAlive(): Boolean = synchronized(lock) {
            !released && isAliveUnsafe()
        }

        private fun isParentAndActivityAliveUnsafe(): Boolean {
            if (parentJob != null && !parentJob.isActive) return false
            val act = activityRef.get() ?: return false
            return isActivityAlive(act)
        }

        private fun isAliveUnsafe(): Boolean {
            val dlg = dialogRef.get() ?: return false
            if (!dlg.isShowing) return false
            return isParentAndActivityAliveUnsafe()
        }

        fun dismissAndRelease() {
            val hasDialog = synchronized(lock) { dialogRef.get() != null }
            if (!hasDialog) {
                release(clearDialogRef = true)
                return
            }
            release(clearDialogRef = false)
            val ref = dialogRef
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ref.get()?.let { dismissDialogSafely(it) }
                ref.clear()
            } else {
                mainHandler.post {
                    ref.get()?.let { dismissDialogSafely(it) }
                    ref.clear()
                }
            }
        }

        fun release(clearDialogRef: Boolean = true) {
            val cbToClear: SyncUiCallbacks?
            val runnableToRemove: Runnable?
            val app: Application?
            synchronized(lock) {
                if (released) {
                    if (clearDialogRef) dialogRef.clear()
                    return
                }
                released = true
                cbToClear = activeCallbacks
                activeCallbacks = null
                runnableToRemove = pendingUiRunnable
                pendingUiRunnable = null
                app = applicationRef?.get()
            }
            unregisterController(this)
            cbToClear?.clear()
            runnableToRemove?.let { mainHandler.removeCallbacks(it) }
            job.cancel()
            app?.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
            if (clearDialogRef) {
                dialogRef.clear()
            }
            activityRef.clear()
            applicationRef?.clear()
        }
    }

    private fun runManualMetadataSync(
        context: Context,
        controller: DialogLifecycleController,
        fetchMetadata: (suspend () -> MetadataSyncResult?)?,
        setLoading: (Boolean) -> Unit,
        onComplete: (savedGenres: Boolean, savedPlatforms: Boolean, result: MetadataSyncResult?) -> Unit,
    ) {
        val loader = fetchMetadata ?: return
        if (!controller.isAlive()) return
        if (SoloLatinoSectionStore.isFetchingMetadata) {
            showToast(context, "Ya hay una actualización en curso.", Toast.LENGTH_SHORT)
            return
        }
        if (SoloLatinoSectionStore.getRemainingManualMetadataUpdates() <= 0) {
            setLoading(false)
            showToast(
                context,
                "Límite diario alcanzado (${SoloLatinoSectionStore.MAX_MANUAL_METADATA_UPDATES_PER_DAY}/${SoloLatinoSectionStore.MAX_MANUAL_METADATA_UPDATES_PER_DAY}). Intenta mañana.",
                Toast.LENGTH_SHORT
            )
            return
        }
        val syncToken = SoloLatinoSectionStore.beginMetadataSync()
        if (syncToken == null) {
            showToast(context, "Ya hay una actualización en curso.", Toast.LENGTH_SHORT)
            return
        }

        val callbacks = SyncUiCallbacks(setLoading = setLoading, onComplete = onComplete)
        if (!controller.attachCallbacks(callbacks)) {
            SoloLatinoSectionStore.endMetadataSync(syncToken)
            return
        }

        setLoading(true)

        val launched = controller.scope.launch {
            var fetched: MetadataSyncResult? = null
            var savedGenres = false
            var savedPlatforms = false
            var shouldPostUi = false
            try {
                fetched = try {
                    loader()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "METADATA refresh err", e)
                    null
                }
                ensureActive()
                if (fetched != null && fetched.genres.isNotEmpty()) {
                    savedGenres = SoloLatinoSectionStore.saveGenres(
                        fetched.genres,
                        markInitialSynced = true
                    )
                }
                if (fetched != null && fetched.platforms.isNotEmpty()) {
                    savedPlatforms = SoloLatinoSectionStore.savePlatforms(
                        fetched.platforms,
                        markInitialSynced = true
                    )
                }
                if (savedGenres || savedPlatforms) {
                    SoloLatinoSectionStore.consumeManualMetadataUpdate()
                }
                shouldPostUi = true
            } finally {
                SoloLatinoSectionStore.endMetadataSync(syncToken)
                if (!shouldPostUi) {
                    controller.finishCallbacks(callbacks)
                }
            }
            ensureActive()
            val posted = controller.postIfAlive { cb ->
                cb.setLoading?.invoke(false)
                cb.onComplete?.invoke(savedGenres, savedPlatforms, fetched)
            }
            if (!posted) {
                controller.finishCallbacks(callbacks)
            }
        }
        launched.invokeOnCompletion { cause ->
            SoloLatinoSectionStore.endMetadataSync(syncToken)
            if (cause != null) {
                controller.finishCallbacks(callbacks)
            }
        }
    }

    private fun configureRefreshButton(
        btn: Button,
        hasLoader: Boolean,
        loading: Boolean,
    ) {
        if (loading) {
            btn.text = "Actualizando..."
            btn.isEnabled = false
            btn.alpha = 0.6f
            return
        }
        val remaining = SoloLatinoSectionStore.getRemainingManualMetadataUpdates()
        val canRun = hasLoader && remaining > 0
        btn.text = if (!hasLoader) {
            "Actualizar desde la web (no disponible)"
        } else {
            "Actualizar géneros y plataformas ($remaining/${SoloLatinoSectionStore.MAX_MANUAL_METADATA_UPDATES_PER_DAY} hoy)"
        }
        btn.isEnabled = canRun
        btn.alpha = if (canRun) 1f else 0.5f
    }

    private fun showFiltersDialog(
        context: Context,
        parentJob: Job?,
        fetchMetadata: (suspend () -> MetadataSyncResult?)?,
        onSaved: () -> Unit,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (resolveLiveActivity(context) == null) {
            Log.w(TAG, "Se omitió diálogo de filtros: contexto sin Activity viva")
            return
        }

        val current = SoloLatinoSectionStore.getFilters()
        val textPrimary = resolveColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveColor(context, android.R.attr.textColorSecondary, Color.LTGRAY)

        val scrollView = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 16)
            setPadding(pad, dp(context, 12), pad, dp(context, 8))
        }
        scrollView.addView(root)

        val enabledCheck = CheckBox(context).apply {
            text = "Activar filtros globales en la portada"
            isChecked = current.enabled
            setTextColor(textPrimary)
        }

        var currentGenres = SoloLatinoSectionStore.getGenres().toMutableList()
        if (current.genero.isNotBlank() && currentGenres.none { it.value == current.genero }) {
            currentGenres.add(GenreOption(current.genero, "${current.genero} (actual)"))
        }

        fun makeGenreAdapter(items: List<GenreOption>): ArrayAdapter<String> =
            ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                items.map { it.label }
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }

        val generoSpinner = Spinner(context).apply {
            adapter = makeGenreAdapter(currentGenres)
            val idx = currentGenres.indexOfFirst { it.value == current.genero }.coerceAtLeast(0)
            setSelection(idx)
        }

        val genresMetaTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }

        fun updateGenresMetaText() {
            val realCount = currentGenres.count { it.value.isNotBlank() }
            val stamp = SoloLatinoSectionStore.getGenresUpdatedAt()
            genresMetaTv.text = if (stamp.isNotBlank()) {
                "$realCount géneros · Actualizado: $stamp"
            } else {
                "$realCount géneros · Lista base (se sincroniza sola al abrir Inicio)"
            }
        }

        val refreshBtn = Button(context).apply {
            isAllCaps = false
            setTextColor(textPrimary)
        }

        val yearInput = EditText(context).apply {
            hint = "0 = todos los años (ej: 2025)"
            setText(current.year.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }

        val notaLabels = (0..9).map { if (it == 0) "0 (Todas)" else "$it+" }
        val notaSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                notaLabels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(current.nota.coerceIn(0, 9))
        }

        val sortKeys = SoloLatinoSectionStore.sortOptions.map { it.first }
        val sortLabels = SoloLatinoSectionStore.sortOptions.map { it.second }
        val sortSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_item,
                sortLabels
            ).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val idx = sortKeys.indexOf(current.sort).coerceAtLeast(0)
            setSelection(idx)
        }

        val previewTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(textPrimary)
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 8).toFloat()
                setColor(Color.argb(26, 128, 128, 128))
            }
            val pad = dp(context, 10)
            setPadding(pad, pad, pad, pad)
        }

        val noteTv = TextView(context).apply {
            text = "Siempre se envían todos los parámetros juntos (genero=, a%C3%B1o=, nota= y sort= al final). " +
                "Se aplican en Películas, Series, Animes y Doramas; en /red/... y /genero/... la web ignora genero=. " +
                "El botón de actualizar refresca géneros y plataformas en una sola consulta."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 8), 0, 0)
        }

        fun buildDraft(): SoloLatinoFilters {
            val selectedGenre = currentGenres
                .getOrElse(generoSpinner.selectedItemPosition) { GenreOption("", "Género: Todos") }
                .value
            val yearVal = yearInput.text.toString().trim().toIntOrNull()?.takeIf { it > 0 } ?: 0
            val notaVal = notaSpinner.selectedItemPosition.coerceIn(0, 9)
            val sortVal = sortKeys.getOrElse(sortSpinner.selectedItemPosition) { "popular" }
            return SoloLatinoFilters(
                enabled = enabledCheck.isChecked,
                genero = selectedGenre,
                year = yearVal,
                nota = notaVal,
                sort = sortVal,
            )
        }

        fun updatePreview() {
            val draft = buildDraft()
            val sample = SoloLatinoSectionStore.applyFilters(
                "peliculas",
                draft.copy(enabled = true),
                urlEncode = false
            )
            previewTv.text = if (draft.enabled) {
                "Vista previa (se enviará así):\n$sample"
            } else {
                "Filtros desactivados.\nVista previa si los activas:\n$sample"
            }
        }

        var lastGenero = current.genero
        var lastYear = current.year
        var lastNota = current.nota.coerceIn(0, 9)
        var lastSort = current.sort
        var suppressAutoEnable = false

        fun syncPreviewAndAutoEnable() {
            if (suppressAutoEnable) return
            val draft = buildDraft()
            val changed = draft.genero != lastGenero ||
                draft.year != lastYear ||
                draft.nota != lastNota ||
                draft.sort != lastSort
            if (changed) {
                lastGenero = draft.genero
                lastYear = draft.year
                lastNota = draft.nota
                lastSort = draft.sort
                if (!enabledCheck.isChecked) {
                    enabledCheck.isChecked = true
                    return
                }
            }
            updatePreview()
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = syncPreviewAndAutoEnable()
        }

        val itemListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                syncPreviewAndAutoEnable()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        
        var syncController: DialogLifecycleController? = null

        refreshBtn.setOnClickListener {
            val controller = syncController ?: return@setOnClickListener
            if (!controller.isAlive()) return@setOnClickListener
            runManualMetadataSync(
                context = context,
                fetchMetadata = fetchMetadata,
                controller = controller,
                setLoading = { loading ->
                    configureRefreshButton(refreshBtn, fetchMetadata != null, loading)
                },
                onComplete = { savedGenres, savedPlatforms, fetched ->
                    if (savedGenres && fetched != null) {
                        val previousSlug = currentGenres
                            .getOrElse(generoSpinner.selectedItemPosition) { GenreOption("", "") }
                            .value
                        currentGenres = SoloLatinoSectionStore.getGenres().toMutableList()
                        generoSpinner.adapter = makeGenreAdapter(currentGenres)
                        val newIdx = currentGenres.indexOfFirst { it.value == previousSlug }
                        val targetIdx = newIdx.coerceAtLeast(0)
                        lastGenero = currentGenres.getOrElse(targetIdx) { GenreOption("", "") }.value
                        generoSpinner.setSelection(targetIdx, false)
                        updateGenresMetaText()
                        updatePreview()
                        val realCount = currentGenres.count { it.value.isNotBlank() }
                        val platExtra = if (savedPlatforms) {
                            " y ${SoloLatinoSectionStore.getPlatforms().size} plataformas"
                        } else {
                            ""
                        }
                        val resetExtra = if (previousSlug.isNotBlank() && newIdx < 0) {
                            " El género anterior ya no aparece y volvió a Todos."
                        } else {
                            ""
                        }
                        showToast(
                            context,
                            "Actualizado: $realCount géneros$platExtra.$resetExtra",
                            Toast.LENGTH_LONG
                        )
                    } else if (savedPlatforms) {
                        showToast(
                            context,
                            "No se detectaron géneros nuevos, pero se actualizaron las plataformas.",
                            Toast.LENGTH_LONG
                        )
                    } else {
                        showToast(
                            context,
                            "No se pudo actualizar desde la web (se mantienen las listas actuales y no se consumió tu cuota).",
                            Toast.LENGTH_LONG
                        )
                    }
                }
            )
        }

        enabledCheck.setOnCheckedChangeListener { _, _ -> updatePreview() }
        generoSpinner.onItemSelectedListener = itemListener
        yearInput.addTextChangedListener(watcher)
        notaSpinner.onItemSelectedListener = itemListener
        sortSpinner.onItemSelectedListener = itemListener

        root.addView(enabledCheck)
        root.addView(fieldLabel(context, "Género", textSecondary))
        root.addView(generoSpinner)
        root.addView(genresMetaTv)
        root.addView(refreshBtn)
        root.addView(fieldLabel(context, "Año (0 = todos)", textSecondary))
        root.addView(yearInput)
        root.addView(fieldLabel(context, "Nota mínima (0-9)", textSecondary))
        root.addView(notaSpinner)
        root.addView(fieldLabel(context, "Orden (sort)", textSecondary))
        root.addView(sortSpinner)
        root.addView(spacer(context, 10))
        root.addView(previewTv)
        root.addView(noteTv)

        updateGenresMetaText()
        configureRefreshButton(refreshBtn, fetchMetadata != null, SoloLatinoSectionStore.isFetchingMetadata)
        updatePreview()

        val createdDialog = AlertDialog.Builder(context)
            .setTitle("Filtros de SoloLatino")
            .setView(scrollView)
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Restablecer", null)
            .setPositiveButton("Guardar", null)
            .create()

        val controller = showManagedDialog(context, parentJob, createdDialog) ?: return
        syncController = controller

        createdDialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (!controller.isAlive()) return@setOnClickListener
            suppressAutoEnable = true
            try {
                lastGenero = ""
                lastYear = 0
                lastNota = 0
                lastSort = "popular"
                generoSpinner.setSelection(0, false)
                notaSpinner.setSelection(0, false)
                sortSpinner.setSelection(0, false)
                yearInput.setText("0")
                enabledCheck.isChecked = false
            } finally {
                suppressAutoEnable = false
            }
            updatePreview()
            showToast(
                context,
                "Filtros restablecidos. Pulsa Guardar para aplicar.",
                Toast.LENGTH_SHORT
            )
        }

        createdDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (!controller.isAlive()) return@setOnClickListener
            SoloLatinoSectionStore.saveFilters(buildDraft())
            onSaved()
            showToast(
                context,
                "Filtros guardados. Desliza para recargar Inicio (o cambia de proveedor y vuelve).",
                Toast.LENGTH_LONG
            )
            dismissDialogSafely(createdDialog)
        }
    }

    private fun showSectionsDialog(
        context: Context,
        parentJob: Job?,
        fetchMetadata: (suspend () -> MetadataSyncResult?)?,
        onSaved: () -> Unit,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (resolveLiveActivity(context) == null) {
            Log.w(TAG, "Se omitió diálogo de apartados: contexto sin Activity viva")
            return
        }

        val draft = SoloLatinoSectionStore.getSections().toMutableList()

        val textPrimary = resolveColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveColor(context, android.R.attr.textColorSecondary, Color.LTGRAY)
        val focusColor = resolveFocusColor(context, textPrimary)
        val useHorizontalRow = context.resources.configuration.screenWidthDp >= 480

        val scrollView = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 16)
            setPadding(pad, dp(context, 12), pad, dp(context, 8))
        }
        scrollView.addView(root)

        val hint = TextView(context).apply {
            text = "Marca para mostrar, ▲/▼ para ordenar y ✎ para editar o eliminar."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(0, 0, 0, dp(context, 10))
        }
        root.addView(hint)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        var sectionsController: DialogLifecycleController? = null
        var pendingFocus: Pair<Int, RowAction>? = null
        lateinit var renderRows: () -> Unit

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(context, 4))
        }

        val addBtn = Button(context).apply {
            text = "+ Agregar"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 4)
            }
            setOnClickListener {
                if (sectionsController?.isAlive() != true) return@setOnClickListener
                showItemEditor(context, parentJob, existing = null, textSecondary = textSecondary) { newItem ->
                    if (sectionsController?.isAlive() != true) return@showItemEditor
                    draft.add(newItem)
                    pendingFocus = draft.lastIndex to RowAction.INFO
                    renderRows()
                }
            }
        }

        val platformsBtn = Button(context).apply {
            text = "+ Plataformas"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(context, 4)
            }
            setOnClickListener {
                if (sectionsController?.isAlive() != true) return@setOnClickListener
                val existingUrls = draft
                    .map { SoloLatinoSectionStore.normalizeUrl(it.url).lowercase() }
                    .toSet()
                showPlatformsPickerDialog(
                    context = context,
                    parentJob = parentJob,
                    existingUrls = existingUrls,
                    fetchMetadata = fetchMetadata,
                ) { selected ->
                    if (sectionsController?.isAlive() != true) return@showPlatformsPickerDialog
                    val firstNewIndex = draft.size
                    selected.forEach { p ->
                        draft.add(SectionItem(p.name, p.url, enabled = true))
                    }
                    if (selected.isNotEmpty()) {
                        pendingFocus = firstNewIndex to RowAction.INFO
                    }
                    renderRows()
                    showToast(
                        context,
                        "${selected.size} plataforma(s) agregada(s). Pulsa Guardar para aplicar.",
                        Toast.LENGTH_LONG
                    )
                }
            }
        }

        val resetBtn = Button(context).apply {
            text = "Restablecer predeterminados"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(context, 10)
            }
            setOnClickListener {
                if (sectionsController?.isAlive() != true) return@setOnClickListener
                val confirmDialog = AlertDialog.Builder(context)
                    .setTitle("Restablecer apartados")
                    .setMessage("Se cargará la lista predeterminada. Pulsa Guardar al volver para aplicar el cambio.")
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Restablecer") { _, _ ->
                        if (sectionsController?.isAlive() != true) return@setPositiveButton
                        draft.clear()
                        draft.addAll(SoloLatinoSectionStore.defaultSections)
                        pendingFocus = if (draft.isNotEmpty()) 0 to RowAction.INFO else null
                        renderRows()
                        showToast(
                            context,
                            "Predeterminados cargados. Pulsa Guardar para aplicar.",
                            Toast.LENGTH_SHORT
                        )
                    }
                    .create()
                showManagedDialog(context, parentJob, confirmDialog)
            }
        }

        topBar.addView(addBtn)
        topBar.addView(platformsBtn)
        root.addView(topBar)
        root.addView(resetBtn)
        root.addView(listContainer)

        renderRows = {
            val focusRequest = pendingFocus
            pendingFocus = null
            var viewToFocus: View? = null

            fun openEditor(rowIndex: Int, originAction: RowAction) {
                if (sectionsController?.isAlive() != true || rowIndex !in draft.indices) return
                showItemEditor(
                    context,
                    parentJob,
                    existing = draft[rowIndex],
                    textSecondary = textSecondary,
                    onDelete = {
                        if (sectionsController?.isAlive() != true || rowIndex !in draft.indices) return@showItemEditor
                        draft.removeAt(rowIndex)
                        if (draft.isNotEmpty()) {
                            pendingFocus = rowIndex.coerceAtMost(draft.lastIndex) to RowAction.INFO
                        } else {
                            addBtn.post {
                                if (sectionsController?.isAlive() == true && addBtn.isFocusable) {
                                    addBtn.requestFocus()
                                }
                            }
                        }
                        renderRows()
                    }
                ) { updated ->
                    if (sectionsController?.isAlive() != true || rowIndex !in draft.indices) return@showItemEditor
                    draft[rowIndex] = updated
                    pendingFocus = rowIndex to originAction
                    renderRows()
                }
            }

            listContainer.removeAllViews()
            val minTouch = dp(context, 48)

            draft.forEachIndexed { index, item ->
                val row = LinearLayout(context).apply {
                    orientation = if (useHorizontalRow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    if (useHorizontalRow) gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(context, 8).toFloat()
                        setColor(Color.argb(26, 128, 128, 128))
                    }
                    val padH = dp(context, 6)
                    val padV = dp(context, 6)
                    setPadding(padH, padV, padH, padV)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(context, 6)
                    }
                }

                val check = CheckBox(context).apply {
                    isChecked = item.enabled
                    contentDescription = "Mostrar apartado ${item.name}"
                    minWidth = minTouch
                    minHeight = minTouch
                    minimumWidth = minTouch
                    minimumHeight = minTouch
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = false
                    isClickable = true
                    background = makeFocusableItemBackground(
                        context = context,
                        focusColor = focusColor,
                        cornerDp = 8,
                        fillAlpha = 0,
                    )
                    setOnCheckedChangeListener { _, isChecked ->
                        if (sectionsController?.isAlive() == true && index in draft.indices) {
                            draft[index] = draft[index].copy(enabled = isChecked)
                        }
                    }
                }

                val infoBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = minTouch
                    val padH = dp(context, 8)
                    val padV = dp(context, 6)
                    setPadding(padH, padV, padH, padV)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(context, 4)
                        if (useHorizontalRow) marginEnd = dp(context, 4)
                    }
                    isFocusable = true
                    isFocusableInTouchMode = false
                    isClickable = true
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    contentDescription = "Editar apartado ${item.name}, ruta ${item.url}"
                    background = makeFocusableItemBackground(
                        context = context,
                        focusColor = focusColor,
                        cornerDp = 6,
                        fillAlpha = 0,
                    )
                    accessibilityDelegate = buttonAccessibilityDelegate(clickLabel = "Editar o eliminar")
                    setOnClickListener {
                        openEditor(index, RowAction.INFO)
                    }
                }

                val titleTv = TextView(context).apply {
                    text = item.name
                    setTypeface(null, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                val urlTv = TextView(context).apply {
                    text = item.url
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(textSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                infoBox.addView(titleTv)
                infoBox.addView(urlTv)

                val upBtn = compactButton(
                    context = context,
                    label = "▲",
                    contentDescription = "Subir apartado ${item.name}",
                    textColor = textPrimary,
                    focusColor = focusColor,
                    enabled = index > 0,
                    marginStartDp = if (useHorizontalRow) 4 else 0,
                ) {
                    if (sectionsController?.isAlive() != true || index !in 1..draft.lastIndex) return@compactButton
                    val temp = draft[index - 1]
                    draft[index - 1] = draft[index]
                    draft[index] = temp
                    pendingFocus = (index - 1) to RowAction.UP
                    renderRows()
                }

                val downBtn = compactButton(
                    context = context,
                    label = "▼",
                    contentDescription = "Bajar apartado ${item.name}",
                    textColor = textPrimary,
                    focusColor = focusColor,
                    enabled = index < draft.lastIndex,
                ) {
                    if (sectionsController?.isAlive() != true || index !in 0 until draft.lastIndex) return@compactButton
                    val temp = draft[index + 1]
                    draft[index + 1] = draft[index]
                    draft[index] = temp
                    pendingFocus = (index + 1) to RowAction.DOWN
                    renderRows()
                }

                val editBtn = compactButton(
                    context = context,
                    label = "✎",
                    contentDescription = "Editar apartado ${item.name}",
                    textColor = textPrimary,
                    focusColor = focusColor,
                    enabled = true,
                ) {
                    openEditor(index, RowAction.EDIT)
                }

                if (useHorizontalRow) {
                    row.addView(check)
                    row.addView(infoBox)
                    row.addView(upBtn)
                    row.addView(downBtn)
                    row.addView(editBtn)
                } else {
                    val topLine = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    topLine.addView(check)
                    topLine.addView(infoBox)

                    val actionsLine = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        setPadding(0, dp(context, 4), 0, 0)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    actionsLine.addView(upBtn)
                    actionsLine.addView(downBtn)
                    actionsLine.addView(editBtn)

                    row.addView(topLine)
                    row.addView(actionsLine)
                }

                if (focusRequest != null && focusRequest.first == index) {
                    viewToFocus = when (focusRequest.second) {
                        RowAction.CHECK -> check
                        RowAction.INFO -> infoBox
                        RowAction.UP -> if (upBtn.isEnabled) upBtn else if (downBtn.isEnabled) downBtn else editBtn
                        RowAction.DOWN -> if (downBtn.isEnabled) downBtn else if (upBtn.isEnabled) upBtn else editBtn
                        RowAction.EDIT -> editBtn
                    }
                }

                listContainer.addView(row)
            }

            viewToFocus?.let { target ->
                listContainer.post {
                    if (sectionsController?.isAlive() == true && target.isFocusable && target.isShown) {
                        target.requestFocus()
                    }
                }
            }
        }

        renderRows()

        val dialog = AlertDialog.Builder(context)
            .setTitle("Apartados de SoloLatino")
            .setView(scrollView)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar", null)
            .create()

        val controller = showManagedDialog(context, parentJob, dialog) ?: return
        sectionsController = controller

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (!controller.isAlive()) return@setOnClickListener
            if (draft.none { it.enabled }) {
                showToast(
                    context,
                    "Deja al menos un apartado visible.",
                    Toast.LENGTH_SHORT
                )
                return@setOnClickListener
            }
            SoloLatinoSectionStore.saveSections(draft)
            onSaved()
            showToast(
                context,
                "Guardado. Cambia de proveedor y vuelve a SoloLatino (o reinicia la app) para ver el nuevo orden.",
                Toast.LENGTH_LONG
            )
            dismissDialogSafely(dialog)
        }
    }

    private fun showPlatformsPickerDialog(
        context: Context,
        parentJob: Job?,
        existingUrls: Set<String>,
        fetchMetadata: (suspend () -> MetadataSyncResult?)?,
        onAddPlatforms: (List<PlatformOption>) -> Unit,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (resolveLiveActivity(context) == null) {
            Log.w(TAG, "Se omitió selector de plataformas: contexto sin Activity viva")
            return
        }

        val textPrimary = resolveColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveColor(context, android.R.attr.textColorSecondary, Color.LTGRAY)
        val focusColor = resolveFocusColor(context, textPrimary)
        var syncController: DialogLifecycleController? = null

        var platforms = SoloLatinoSectionStore.getPlatforms()
        val selectedUrls = mutableSetOf<String>()

        val scrollView = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 16)
            setPadding(pad, dp(context, 12), pad, dp(context, 8))
        }
        scrollView.addView(root)

        val hintTv = TextView(context).apply {
            text = "Marca las plataformas que quieras agregar como apartados. Luego podrás ordenarlas u ocultarlas."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(0, 0, 0, dp(context, 6))
        }

        val metaTv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
            setPadding(0, 0, 0, dp(context, 4))
        }

        fun updateMetaText() {
            val stamp = SoloLatinoSectionStore.getPlatformsUpdatedAt()
            metaTv.text = if (stamp.isNotBlank()) {
                "${platforms.size} plataformas · Actualizado: $stamp"
            } else {
                "${platforms.size} plataformas · Lista base (se sincroniza sola al abrir Inicio)"
            }
        }

        val refreshBtn = Button(context).apply {
            isAllCaps = false
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(context, 10)
            }
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        lateinit var renderPlatformRows: () -> Unit

        renderPlatformRows = {
            listContainer.removeAllViews()
            val minTouch = dp(context, 48)
            platforms.forEach { item ->
                val key = item.url.lowercase()
                val alreadyAdded = key in existingUrls

                val check = CheckBox(context).apply {
                    isChecked = alreadyAdded || key in selectedUrls
                    isEnabled = !alreadyAdded
                    isFocusable = false
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    if (!alreadyAdded) {
                        setOnCheckedChangeListener { _, isChecked ->
                            if (isChecked) selectedUrls.add(key) else selectedUrls.remove(key)
                        }
                    }
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = minTouch
                    val padH = dp(context, 8)
                    val padV = dp(context, 6)
                    setPadding(padH, padV, padH, padV)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(context, 6)
                    }
                    alpha = if (alreadyAdded) 0.55f else 1f
                    isFocusable = !alreadyAdded
                    isFocusableInTouchMode = false
                    isClickable = !alreadyAdded
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    contentDescription = if (alreadyAdded) {
                        "${item.name}, ruta ${item.url}. Ya agregada"
                    } else {
                        "Plataforma ${item.name}, ruta ${item.url}"
                    }
                    background = if (alreadyAdded) {
                        GradientDrawable().apply {
                            cornerRadius = dp(context, 8).toFloat()
                            setColor(Color.argb(26, 128, 128, 128))
                        }
                    } else {
                        makeFocusableItemBackground(
                            context = context,
                            focusColor = focusColor,
                            cornerDp = 8,
                            fillAlpha = 26,
                        )
                    }
                    if (!alreadyAdded) {
                        accessibilityDelegate = checkableRowAccessibilityDelegate(
                            isCheckedProvider = { check.isChecked },
                            clickLabel = "Seleccionar o deseleccionar",
                        )
                        setOnClickListener {
                            if (syncController?.isAlive() != true) return@setOnClickListener
                            check.isChecked = !check.isChecked
                        }
                    }
                }

                val infoBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(context, 6)
                        marginEnd = dp(context, 4)
                    }
                }

                val titleTv = TextView(context).apply {
                    text = item.name
                    setTypeface(null, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                val subTv = TextView(context).apply {
                    text = if (alreadyAdded) "${item.url} · Ya agregada" else item.url
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(textSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                infoBox.addView(titleTv)
                infoBox.addView(subTv)
                row.addView(check)
                row.addView(infoBox)
                listContainer.addView(row)
            }
        }
        
        refreshBtn.setOnClickListener {
            val controller = syncController ?: return@setOnClickListener
            if (!controller.isAlive()) return@setOnClickListener
            runManualMetadataSync(
                context = context,
                fetchMetadata = fetchMetadata,
                controller = controller,
                setLoading = { loading ->
                    configureRefreshButton(refreshBtn, fetchMetadata != null, loading)
                },
                onComplete = { savedGenres, savedPlatforms, _ ->
                    if (savedPlatforms) {
                        platforms = SoloLatinoSectionStore.getPlatforms()
                        selectedUrls.retainAll(platforms.map { it.url.lowercase() }.toSet())
                        updateMetaText()
                        renderPlatformRows()
                        val genreExtra = if (savedGenres) {
                            " y ${SoloLatinoSectionStore.getGenres().count { it.value.isNotBlank() }} géneros"
                        } else {
                            ""
                        }
                        showToast(
                            context,
                            "Actualizado: ${platforms.size} plataformas$genreExtra.",
                            Toast.LENGTH_LONG
                        )
                    } else if (savedGenres) {
                        showToast(
                            context,
                            "No se detectaron plataformas nuevas, pero se actualizaron los géneros.",
                            Toast.LENGTH_LONG
                        )
                    } else {
                        showToast(
                            context,
                            "No se pudo actualizar desde la web (se mantienen las listas actuales y no se consumió tu cuota).",
                            Toast.LENGTH_LONG
                        )
                    }
                }
            )
        }

        root.addView(hintTv)
        root.addView(metaTv)
        root.addView(refreshBtn)
        root.addView(listContainer)

        updateMetaText()
        configureRefreshButton(refreshBtn, fetchMetadata != null, SoloLatinoSectionStore.isFetchingMetadata)
        renderPlatformRows()

        val createdDialog = AlertDialog.Builder(context)
            .setTitle("Plataformas disponibles")
            .setView(scrollView)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Agregar", null)
            .create()

        val controller = showManagedDialog(context, parentJob, createdDialog) ?: return
        syncController = controller

        createdDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (!controller.isAlive()) return@setOnClickListener
            val toAdd = platforms.filter {
                val key = it.url.lowercase()
                key in selectedUrls && key !in existingUrls
            }
            if (toAdd.isEmpty()) {
                showToast(
                    context,
                    "Selecciona al menos una plataforma nueva.",
                    Toast.LENGTH_SHORT
                )
                return@setOnClickListener
            }
            onAddPlatforms(toAdd)
            dismissDialogSafely(createdDialog)
        }
    }

    private fun showItemEditor(
        context: Context,
        parentJob: Job?,
        existing: SectionItem?,
        textSecondary: Int,
        onDelete: (() -> Unit)? = null,
        onSave: (SectionItem) -> Unit,
    ) {
        if (parentJob != null && !parentJob.isActive) return
        if (resolveLiveActivity(context) == null) {
            Log.w(TAG, "Se omitió editor de apartado: contexto sin Activity viva")
            return
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 16)
            setPadding(pad, dp(context, 10), pad, dp(context, 4))
        }

        val nameInput = EditText(context).apply {
            hint = "Nombre (ej: Documentales)"
            setText(existing?.name.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = true
        }

        val urlInput = EditText(context).apply {
            hint = "URL o ruta (ej: sololatino.net/documentales)"
            setText(existing?.url.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }

        val helper = TextView(context).apply {
            text = "Puedes pegar la URL completa (incluidos filtros como ?genero=&año=0&nota=0&sort=popular). " +
                "Si solo lleva orden=popularidad o sort=popular, se omite para evitar error 404."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 6), 0, 0)
        }

        container.addView(nameInput)
        container.addView(urlInput)
        container.addView(helper)

        val builder = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Nuevo apartado" else "Editar apartado")
            .setView(container)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton(if (existing == null) "Agregar" else "Aplicar", null)

        var editorController: DialogLifecycleController? = null

        if (existing != null && onDelete != null) {
            builder.setNeutralButton("Eliminar") { _, _ ->
                if (editorController?.isAlive() == true) {
                    onDelete()
                }
            }
        }

        val editorDialog = builder.create()
        val controller = showManagedDialog(context, parentJob, editorDialog) ?: return
        editorController = controller

        editorDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (!controller.isAlive()) return@setOnClickListener
            val cleanName = nameInput.text.toString().trim()
            val cleanUrl = SoloLatinoSectionStore.normalizeUrl(urlInput.text.toString())
            if (cleanName.isBlank()) {
                showToast(context, "Escribe un nombre.", Toast.LENGTH_SHORT)
                return@setOnClickListener
            }
            if (cleanUrl.isBlank()) {
                showToast(context, "Escribe una URL o ruta válida.", Toast.LENGTH_SHORT)
                return@setOnClickListener
            }
            onSave(SectionItem(cleanName, cleanUrl, enabled = existing?.enabled ?: true))
            dismissDialogSafely(editorDialog)
        }
    }

    private fun fieldLabel(context: Context, text: String, color: Int): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(color)
        setPadding(0, dp(context, 10), 0, dp(context, 2))
    }

    private fun spacer(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(context, heightDp)
        )
    }

    private fun compactButton(
        context: Context,
        label: String,
        contentDescription: String,
        textColor: Int,
        focusColor: Int,
        enabled: Boolean,
        marginStartDp: Int = 4,
        onClick: () -> Unit,
    ): Button = Button(context).apply {
        text = label
        this.contentDescription = contentDescription
        isAllCaps = false
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(textColor)
        includeFontPadding = false
        setPadding(0, 0, 0, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            stateListAnimator = null
        }
        background = makeFocusableItemBackground(
            context = context,
            focusColor = focusColor,
            cornerDp = 8,
            fillAlpha = 20,
        )
        alpha = if (enabled) 1f else 0.28f
        isEnabled = enabled
        isFocusable = enabled
        isFocusableInTouchMode = false
        isClickable = enabled
        val size = dp(context, 48)
        minWidth = size
        minHeight = size
        minimumWidth = size
        minimumHeight = size
        layoutParams = LinearLayout.LayoutParams(size, size).apply {
            marginStart = dp(context, marginStartDp)
        }
        if (enabled) setOnClickListener { onClick() }
    }

    private fun buttonAccessibilityDelegate(clickLabel: String? = null): View.AccessibilityDelegate =
        object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
                info.isClickable = host.isClickable
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && clickLabel != null && host.isClickable) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                            clickLabel
                        )
                    )
                }
            }
        }

    private fun checkableRowAccessibilityDelegate(
        isCheckedProvider: () -> Boolean,
        clickLabel: String,
    ): View.AccessibilityDelegate =
        object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = CheckBox::class.java.name
                info.isCheckable = true
                info.isChecked = isCheckedProvider()
                info.isClickable = host.isClickable
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && host.isClickable) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK,
                            clickLabel
                        )
                    )
                }
            }
        }

    private fun resolveFocusColor(context: Context, textPrimary: Int): Int {
        val isDarkTheme = colorLuminance(textPrimary) > 0.5
        val fallback = if (isDarkTheme) {
            Color.parseColor("#64B5F6")
        } else {
            Color.parseColor("#1565C0")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val accent = resolveColor(context, android.R.attr.colorAccent, Color.TRANSPARENT)
            if (Color.alpha(accent) > 0) {
                val lum = colorLuminance(accent)
                if ((isDarkTheme && lum >= 0.2) || (!isDarkTheme && lum <= 0.75)) {
                    return withAlpha(accent, 255)
                }
            }
        }
        return fallback
    }

    private fun colorLuminance(color: Int): Double {
        val r = Color.red(color) / 255.0
        val g = Color.green(color) / 255.0
        val b = Color.blue(color) / 255.0
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun makeFocusableItemBackground(
        context: Context,
        focusColor: Int,
        cornerDp: Int = 8,
        fillAlpha: Int = 20,
    ): StateListDrawable {
        val radius = dp(context, cornerDp).toFloat()
        val strokePx = dp(context, 2)

        fun shape(fillColor: Int, borderColor: Int? = null, borderWidth: Int = 0): GradientDrawable =
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(fillColor)
                if (borderColor != null && borderWidth > 0) {
                    setStroke(borderWidth, borderColor)
                }
            }

        return StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                shape(Color.TRANSPARENT)
            )
            addState(
                intArrayOf(android.R.attr.state_pressed),
                shape(withAlpha(focusColor, 115), focusColor, strokePx)
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                shape(withAlpha(focusColor, 72), focusColor, strokePx)
            )
            addState(
                intArrayOf(android.R.attr.state_selected),
                shape(withAlpha(focusColor, 72), focusColor, strokePx)
            )
            addState(
                intArrayOf(),
                shape(
                    if (fillAlpha > 0) Color.argb(fillAlpha, 128, 128, 128) else Color.TRANSPARENT
                )
            )
        }
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    @Suppress("DEPRECATION")
    private fun resolveColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        context.getColor(tv.resourceId)
                    } else {
                        context.resources.getColor(tv.resourceId)
                    }
                }.getOrDefault(fallback)
            } else {
                tv.data
            }
        } else {
            fallback
        }
    }
}