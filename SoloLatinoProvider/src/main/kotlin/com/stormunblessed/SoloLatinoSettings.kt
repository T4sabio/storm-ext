package com.stormunblessed

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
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
import org.json.JSONArray
import org.json.JSONObject

data class SectionItem(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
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

    @Volatile
    private var prefs: SharedPreferences? = null

    val sortOptions: List<Pair<String, String>> = listOf(
        "popular" to "popular (Más popular)",
        "updated" to "updated (Más reciente)",
        "rating" to "rating (Mejor nota)",
        "az" to "az (Alfabético A-Z)",
    )

    private val validSortKeys: Set<String> = sortOptions.map { it.first }.toSet()

    val defaultFilters: SoloLatinoFilters = SoloLatinoFilters()

    val defaultSections: List<SectionItem> = listOf(
        SectionItem("Películas", "peliculas", enabled = true),
        SectionItem("Series", "series", enabled = true),
        SectionItem("Animes", "animes", enabled = true),
        SectionItem("Doramas", "doramas", enabled = true),
        SectionItem("Netflix", "red/netflix", enabled = false),
        SectionItem("Prime Video", "red/amazon-prime-video", enabled = false),
        SectionItem("HBO Max", "red/hbo-max", enabled = false),
        SectionItem("Acción", "genero/accion", enabled = false),
    )

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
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
        prefs?.edit()?.putString(KEY_SECTIONS, arr.toString())?.apply()
    }

    fun getFilters(): SoloLatinoFilters {
        val raw = prefs?.getString(KEY_FILTERS, null).orEmpty()
        if (raw.isBlank()) return defaultFilters

        return runCatching {
            val obj = JSONObject(raw)
            SoloLatinoFilters(
                enabled = obj.optBoolean("enabled", false),
                genero = obj.optString("genero", "").trim(),
                year = obj.optInt("year", 0).takeIf { it > 0 } ?: 0,
                nota = obj.optInt("nota", 0).coerceIn(0, 9),
                sort = validSort(obj.optString("sort", "popular")),
            )
        }.getOrDefault(defaultFilters)
    }

    fun saveFilters(filters: SoloLatinoFilters) {
        val clean = SoloLatinoFilters(
            enabled = filters.enabled,
            genero = filters.genero.trim(),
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
        prefs?.edit()?.putString(KEY_FILTERS, obj.toString())?.apply()
    }

    fun filtersSummary(filters: SoloLatinoFilters): String {
        if (!filters.enabled) return "Desactivados (cada apartado usa su URL tal cual)"
        val gen = filters.genero.trim().ifBlank { "Todos (genero=)" }
        val yr = if (filters.year > 0) filters.year.toString() else "0 (Todos)"
        val rating = if (filters.nota > 0) "${filters.nota}+" else "0 (Todas)"
        return "Activos · Género: $gen · Año: $yr · Nota: $rating · Sort: ${validSort(filters.sort)}"
    }

    fun getEnabledMainPage(): List<MainPageData> {
        val enabled = getSections()
            .filter { it.enabled && it.name.isNotBlank() && it.url.isNotBlank() }
            .ifEmpty { defaultSections.filter { it.enabled } }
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
     * Si el apartado ya tiene genero=... (ej. Cartoons -> animacion), lo conserva.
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
    fun show(context: Context) {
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

        val sectionsBtn = Button(context).apply {
            text = "Apartados (ordenar, ocultar y URLs)"
            isAllCaps = false
            setTextColor(textPrimary)
            setOnClickListener {
                showSectionsDialog(context) { refreshSummaries() }
            }
        }

        val filtersBtn = Button(context).apply {
            text = "Filtros (género, año, nota y sort)"
            isAllCaps = false
            setTextColor(textPrimary)
            setOnClickListener {
                showFiltersDialog(context) { refreshSummaries() }
            }
        }

        root.addView(sectionsBtn)
        root.addView(sectionsSummaryTv)
        root.addView(filtersBtn)
        root.addView(filtersSummaryTv)

        refreshSummaries()

        AlertDialog.Builder(context)
            .setTitle("Ajustes de SoloLatino")
            .setView(root)
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showFiltersDialog(context: Context, onSaved: () -> Unit) {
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

        val generoInput = EditText(context).apply {
            hint = "Vacío = todos (emite genero=)"
            setText(current.genero)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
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
                "Si un apartado ya tiene genero=... (ej. Cartoons), se conserva ese género."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
            setPadding(0, dp(context, 8), 0, 0)
        }

        fun buildDraft(): SoloLatinoFilters {
            val yearVal = yearInput.text.toString().trim().toIntOrNull()?.takeIf { it > 0 } ?: 0
            val notaVal = notaSpinner.selectedItemPosition.coerceIn(0, 9)
            val sortVal = sortKeys.getOrElse(sortSpinner.selectedItemPosition) { "popular" }
            return SoloLatinoFilters(
                enabled = enabledCheck.isChecked,
                genero = generoInput.text.toString().trim(),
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

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updatePreview()
        }

        val itemListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updatePreview()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        enabledCheck.setOnCheckedChangeListener { _, _ -> updatePreview() }
        generoInput.addTextChangedListener(watcher)
        yearInput.addTextChangedListener(watcher)
        notaSpinner.onItemSelectedListener = itemListener
        sortSpinner.onItemSelectedListener = itemListener

        root.addView(enabledCheck)
        root.addView(fieldLabel(context, "Género (slug, ej: accion)", textSecondary))
        root.addView(generoInput)
        root.addView(fieldLabel(context, "Año (0 = todos)", textSecondary))
        root.addView(yearInput)
        root.addView(fieldLabel(context, "Nota mínima (0-9)", textSecondary))
        root.addView(notaSpinner)
        root.addView(fieldLabel(context, "Orden (sort)", textSecondary))
        root.addView(sortSpinner)
        root.addView(spacer(context, 10))
        root.addView(previewTv)
        root.addView(noteTv)

        updatePreview()

        val dialog = AlertDialog.Builder(context)
            .setTitle("Filtros de SoloLatino")
            .setView(scrollView)
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Restablecer", null)
            .setPositiveButton("Guardar", null)
            .create()

        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            enabledCheck.isChecked = false
            generoInput.setText("")
            yearInput.setText("0")
            notaSpinner.setSelection(0)
            sortSpinner.setSelection(0)
            updatePreview()
            Toast.makeText(
                context,
                "Filtros restablecidos. Pulsa Guardar para aplicar.",
                Toast.LENGTH_SHORT
            ).show()
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            SoloLatinoSectionStore.saveFilters(buildDraft())
            onSaved()
            Toast.makeText(
                context,
                "Filtros guardados. Recarga la portada para ver cambios.",
                Toast.LENGTH_LONG
            ).show()
            dialog.dismiss()
        }
    }

    private fun showSectionsDialog(context: Context, onSaved: () -> Unit) {
        val draft = SoloLatinoSectionStore.getSections().toMutableList()

        val textPrimary = resolveColor(context, android.R.attr.textColorPrimary, Color.WHITE)
        val textSecondary = resolveColor(context, android.R.attr.textColorSecondary, Color.LTGRAY)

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

        lateinit var renderRows: () -> Unit

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(context, 10))
        }

        val addBtn = Button(context).apply {
            text = "+ Agregar"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 6)
            }
            setOnClickListener {
                showItemEditor(context, existing = null, textSecondary = textSecondary) { newItem ->
                    draft.add(newItem)
                    renderRows()
                }
            }
        }

        val resetBtn = Button(context).apply {
            text = "Restablecer"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(context, 6)
            }
            setOnClickListener {
                AlertDialog.Builder(context)
                    .setTitle("Restablecer apartados")
                    .setMessage("Se cargará la lista predeterminada. Pulsa Guardar al volver para aplicar el cambio.")
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton("Restablecer") { _, _ ->
                        draft.clear()
                        draft.addAll(SoloLatinoSectionStore.defaultSections)
                        renderRows()
                        Toast.makeText(
                            context,
                            "Predeterminados cargados. Pulsa Guardar para aplicar.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .show()
            }
        }

        topBar.addView(addBtn)
        topBar.addView(resetBtn)
        root.addView(topBar)
        root.addView(listContainer)

        renderRows = {
            listContainer.removeAllViews()
            draft.forEachIndexed { index, item ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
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
                    setOnCheckedChangeListener { _, isChecked ->
                        if (index in draft.indices) {
                            draft[index] = draft[index].copy(enabled = isChecked)
                        }
                    }
                }

                val infoBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(context, 4)
                        marginEnd = dp(context, 4)
                    }
                    setOnClickListener {
                        showItemEditor(
                            context,
                            existing = draft[index],
                            textSecondary = textSecondary,
                            onDelete = {
                                draft.removeAt(index)
                                renderRows()
                            }
                        ) { updated ->
                            draft[index] = updated
                            renderRows()
                        }
                    }
                }

                val titleTv = TextView(context).apply {
                    text = item.name
                    setTypeface(null, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val urlTv = TextView(context).apply {
                    text = item.url
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(textSecondary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                infoBox.addView(titleTv)
                infoBox.addView(urlTv)

                val upBtn = compactButton(context, "▲", textPrimary, enabled = index > 0) {
                    val temp = draft[index - 1]
                    draft[index - 1] = draft[index]
                    draft[index] = temp
                    renderRows()
                }

                val downBtn = compactButton(context, "▼", textPrimary, enabled = index < draft.lastIndex) {
                    val temp = draft[index + 1]
                    draft[index + 1] = draft[index]
                    draft[index] = temp
                    renderRows()
                }

                val editBtn = compactButton(context, "✎", textPrimary, enabled = true) {
                    showItemEditor(
                        context,
                        existing = draft[index],
                        textSecondary = textSecondary,
                        onDelete = {
                            draft.removeAt(index)
                            renderRows()
                        }
                    ) { updated ->
                        draft[index] = updated
                        renderRows()
                    }
                }

                row.addView(check)
                row.addView(infoBox)
                row.addView(upBtn)
                row.addView(downBtn)
                row.addView(editBtn)
                listContainer.addView(row)
            }
        }

        renderRows()

        val dialog = AlertDialog.Builder(context)
            .setTitle("Apartados de SoloLatino")
            .setView(scrollView)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar", null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (draft.none { it.enabled }) {
                Toast.makeText(
                    context,
                    "Deja al menos un apartado visible.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            SoloLatinoSectionStore.saveSections(draft)
            onSaved()
            Toast.makeText(
                context,
                "Guardado. Recarga la portada o reinicia CloudStream para ver cambios.",
                Toast.LENGTH_LONG
            ).show()
            dialog.dismiss()
        }
    }

    private fun showItemEditor(
        context: Context,
        existing: SectionItem?,
        textSecondary: Int,
        onDelete: (() -> Unit)? = null,
        onSave: (SectionItem) -> Unit,
    ) {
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

        if (existing != null && onDelete != null) {
            builder.setNeutralButton("Eliminar") { _, _ -> onDelete() }
        }

        val editorDialog = builder.create()
        editorDialog.show()
        editorDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val cleanName = nameInput.text.toString().trim()
            val cleanUrl = SoloLatinoSectionStore.normalizeUrl(urlInput.text.toString())
            if (cleanName.isBlank()) {
                Toast.makeText(context, "Escribe un nombre.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (cleanUrl.isBlank()) {
                Toast.makeText(context, "Escribe una URL o ruta válida.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onSave(SectionItem(cleanName, cleanUrl, enabled = existing?.enabled ?: true))
            editorDialog.dismiss()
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
        color: Int,
        enabled: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(color)
        alpha = if (enabled) 1f else 0.25f
        isEnabled = enabled
        val size = dp(context, 34)
        layoutParams = LinearLayout.LayoutParams(size, size).apply {
            marginStart = dp(context, 2)
        }
        if (enabled) setOnClickListener { onClick() }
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