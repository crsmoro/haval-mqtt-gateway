package com.crsmoro.havalmqttgateway

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.view.Gravity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.*

class PropertySettingsActivity : Activity() {
    private lateinit var store: PropertyPublicationSettingsStore
    private lateinit var draft: MutableMap<String, Long>
    private lateinit var query: EditText
    private lateinit var rows: LinearLayout
    private lateinit var status: TextView
    private var rendering = false

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PropertyPublicationSettingsStore(this)
        draft = (store.load() ?: PropertyPublicationSettingsStore.allowedKeys.associateWith { 0L }).toMutableMap()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(12)) }
        root.addView(Button(this).apply { text = "← Voltar"; minHeight = dp(56); setOnClickListener { finish() } })
        root.addView(TextView(this).apply { text = "Propriedades MQTT"; textSize = 22f; setPadding(0, dp(8), 0, dp(4)) })
        root.addView(TextView(this).apply { text = "Alterações ficam neste rascunho até tocar em Salvar propriedades. Desativar todas desativa telemetria, descoberta e GPS."; textSize = 15f; setPadding(0, dp(4), 0, dp(8)) })
        query = EditText(this).apply { hint = "Buscar propriedades"; setSingleLine(true); minHeight = dp(56) }
        root.addView(query)
        root.addView(Button(this).apply { text = "Desativar todas"; minHeight = dp(56); setOnClickListener { PropertyPublicationSettingsCodec.disableAll(draft); render(); status.text = "Rascunho: todas desativadas — salve para aplicar" } })
        status = TextView(this).apply { text = "Rascunho ainda não salvo"; textSize = 14f; setPadding(dp(4), dp(6), dp(4), dp(6)) }
        root.addView(status)
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(rows); layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        root.addView(scroll)
        query.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = render()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        root.addView(Button(this).apply { text = "Salvar propriedades"; minHeight = dp(60); setOnClickListener { store.save(draft); status.text = "Propriedades salvas"; Toast.makeText(this@PropertySettingsActivity, "Preferências das propriedades salvas", Toast.LENGTH_SHORT).show() } })
        setContentView(root)
        render()
    }

    private fun render() {
        if (!::rows.isInitialized) return
        rendering = true
        rows.removeAllViews()
        val filter = query.text.toString().trim()
        val entries = VehicleKeyCatalog.entries.filter { it.source == VehicleKeyCatalog.Source.OEM_PROPERTY && it.key.contains(filter, true) }
            .map { it.key to it.key.substringBeforeLast('.', "Outros") } + listOf(GpsLocationContract.KEY to "GPS").filter { it.first.contains(filter, true) }
        entries.groupBy { it.second }.toSortedMap().forEach { (category, items) ->
            rows.addView(TextView(this).apply { text = category; textSize = 18f; setPadding(dp(6), dp(12), dp(6), dp(4)); setTextColor(Color.WHITE); setTypeface(null, android.graphics.Typeface.BOLD) })
            items.sortedBy { it.first }.forEach { (key, _) ->
                val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                val card = LinearLayout(this).apply {
                    orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = GradientDrawable().apply { setColor(if (items.indexOfFirst { it.first == key } % 2 == 0) 0xFF263746.toInt() else 0xFF324553.toInt()); setStroke(dp(1), 0xFF607D8B.toInt()); cornerRadius = dp(10).toFloat() }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(2), dp(3), dp(2), dp(5)) }
                    isFocusable = true
                }
                card.addView(TextView(this).apply { text = friendlyName(key); textSize = 17f; setTextColor(Color.WHITE); setPadding(0, 0, 0, dp(2)) })
                card.addView(TextView(this).apply { text = key; textSize = 12f; setTextColor(0xFFCFD8DC.toInt()); setPadding(0, 0, 0, dp(4)) })
                val labels = listOf("Desativada", "Ao mudar") + PropertyPublicationSettingsCodec.INTERVAL_OPTIONS_MS.map { "A cada ${it / 1000}s" }
                val values = listOf(null, 0L) + PropertyPublicationSettingsCodec.INTERVAL_OPTIONS_MS
                val spinner = Spinner(this).apply {
                    contentDescription = "Publicação de $key"
                    minimumHeight = dp(56)
                    setBackgroundColor(0xFF455A64.toInt())
                    adapter = ArrayAdapter(this@PropertySettingsActivity, android.R.layout.simple_spinner_dropdown_item, labels)
                    setSelection(values.indexOf(draft[key]).coerceAtLeast(0))
                    onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) { if (!rendering) { if (values[position] == null) draft.remove(key) else draft[key] = values[position]!!; status.text = "Rascunho alterado — salve para aplicar" } }
                    }
                }
                card.addView(spinner, if (landscape) LinearLayout.LayoutParams(dp(220), dp(56)) else LinearLayout.LayoutParams(-1, dp(56)))
                rows.addView(card)
            }
        }
        rows.post { rendering = false }
    }

    private fun friendlyName(key: String) = key.substringAfterLast('.').replace('_', ' ').replaceFirstChar { it.uppercase() }
}
