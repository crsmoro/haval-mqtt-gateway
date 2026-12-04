package com.crsmoro.havalmqttgateway

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.net.URI
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private lateinit var store: GatewayConfigStore
    private lateinit var brokerUri: EditText
    private lateinit var username: EditText
    private lateinit var password: EditText
    private lateinit var topicPrefix: EditText
    private lateinit var autoStart: CheckBox
    private lateinit var publishHomeAssistant: CheckBox
    private lateinit var propertyStore: PropertyPublicationSettingsStore
    private lateinit var propertySearch: EditText
    private lateinit var propertyRows: LinearLayout
    private var propertySettings = mutableMapOf<String, Long>()

    private lateinit var clearPassword: CheckBox
    private lateinit var statusView: TextView
    private var statusReceiverRegistered = false
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQUEST_CODE) {
            runOnUiThread {
                statusView.text = if (grantResult == PackageManager.PERMISSION_GRANTED)
                    "Shizuku autorizado; aguardando fonte veicular" else "Permissão Shizuku negada"
            }
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != GatewayService.ACTION_STATUS) return
            statusView.text = intent.getStringExtra(GatewayService.EXTRA_STATUS) ?: "Estado indisponível"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = GatewayConfigStore(this)
        propertyStore = PropertyPublicationSettingsStore(this)
        propertySettings = (propertyStore.load() ?: PropertyPublicationSettingsStore.allowedKeys.associateWith { 0L }).toMutableMap()
        val config = store.load()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
        })
        content.addView(TextView(this).apply {
            text = "Gateway somente de saída: lê propriedades veiculares da central usando Shizuku e publica no broker. Inicie o Shizuku e autorize este aplicativo."
            textSize = 15f
            setPadding(0, dp(8), 0, dp(12))
        })

        brokerUri = addField(content, "Broker URI (wss://host:8883/mqtt, ssl://host:8883 ou tcp://host:1883)", config.brokerUri)

        username = addField(content, "Usuário MQTT (opcional)", config.username)
        password = addField(content, "Senha MQTT (armazenada no Android Keystore)", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        clearPassword = CheckBox(this).apply {
            text = "Apagar a senha salva"
            isChecked = false
        }
        content.addView(clearPassword)
        topicPrefix = addField(content, "Prefixo de tópicos", config.topicPrefix)
        content.addView(TextView(this).apply {
            text = "Tópico exemplo: ${config.topicPrefix}/haval/<VIN>/car.basic.vehicle_speed"
            textSize = 12f
            setPadding(0, dp(3), 0, dp(10))
        })
        content.addView(TextView(this).apply {
            text = "O VIN válido é incluído no tópico; o gateway aguarda sua identificação antes de publicar."
            textSize = 12f
            setPadding(0, dp(3), 0, dp(8))
        })
        autoStart = CheckBox(this).apply {
            text = "Iniciar automaticamente após reiniciar a central"
            isChecked = config.autoStart
        }
        content.addView(autoStart)
        publishHomeAssistant = CheckBox(this).apply {
            text = "Publicar no Home Assistant"
            isChecked = config.publishHomeAssistant
        }
        content.addView(publishHomeAssistant)
        content.addView(TextView(this).apply {
            text = "Propriedades MQTT (leitura): escolha quais propriedades publicar. GPS continua sujeito à autorização de localização. O VIN permanece apenas no tópico."
            textSize = 14f
            setPadding(0, dp(16), 0, dp(6))
        })
        propertySearch = EditText(this).apply {
            hint = "Buscar propriedades"
            setSingleLine(true)
        }
        content.addView(propertySearch)
        propertyRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(propertyRows)
        propertySearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderPropertyRows()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        renderPropertyRows()
        content.addView(Button(this).apply {
            text = "Salvar propriedades"
            setOnClickListener {
                propertyStore.save(propertySettings)
                Toast.makeText(this@MainActivity, "Preferências das propriedades salvas", Toast.LENGTH_SHORT).show()
            }
        })
        content.addView(TextView(this).apply {
            text = "Privacidade: telemetria inclui VIN, dados de ocupantes e, se você autorizar GPS, localização precisa do veículo. Use TLS e restrinja o acesso ao broker. A localização é publicada em ${config.topicPrefix}/haval/<VIN>/car.gps.location; os atributos do Home Assistant, em ${config.topicPrefix}/haval/<VIN>/car.gps.location/attributes. Não use estes dados para decisões de segurança veicular."
            textSize = 12f
            setPadding(0, dp(8), 0, dp(6))
        })
        content.addView(TextView(this).apply {
            text = "Sem rede, guarda o último valor por chave em memória. Ao reconectar ao MQTT, republica os últimos valores observados, que podem estar desatualizados; não é histórico durável."
            textSize = 12f
            setPadding(0, 0, 0, dp(12))
        })

        statusView = TextView(this).apply {
            text = GatewayStatusStore.load(
                this@MainActivity,
                if (config.enabled) "Gateway habilitado; aguardando serviço" else "Gateway parado"
            )
            textSize = 16f
            setPadding(0, dp(10), 0, dp(10))
        }
        content.addView(statusView)

        content.addView(Button(this).apply {
            text = "Autorizar acesso veicular via Shizuku"
            setOnClickListener { requestVehiclePermission() }
        })
        content.addView(Button(this).apply {
            text = "Autorizar localização GPS para MQTT"
            setOnClickListener {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), GPS_PERMISSION_REQUEST_CODE)
            }
        })
        content.addView(Button(this).apply {
            text = "Salvar e iniciar gateway"
            setOnClickListener { saveAndStart() }
        })
        content.addView(Button(this).apply {
            text = "Parar gateway"
            setOnClickListener { stopGateway() }
        })
        setContentView(ScrollView(this).apply { addView(content) })
    }

    override fun onResume() {
        super.onResume()
        Shizuku.addRequestPermissionResultListener(permissionListener)
        if (!statusReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                statusReceiver,
                IntentFilter(GatewayService.ACTION_STATUS),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            statusReceiverRegistered = true
        }
        statusView.text = GatewayStatusStore.load(this, statusView.text.toString())
    }

    override fun onPause() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(statusReceiver) }
            statusReceiverRegistered = false
        }
        super.onPause()
    }

    private fun requestVehiclePermission() {
        try {
            when {
                !Shizuku.pingBinder() -> showError("Inicie o Shizuku antes de autorizar o gateway.")
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ->
                    showError("Este gateway já está autorizado no Shizuku.")
                Shizuku.shouldShowRequestPermissionRationale() ->
                    showError("Permissão negada anteriormente. Autorize o gateway nas configurações do Shizuku.")
                else -> Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
            }
        } catch (_: RuntimeException) {
            showError("Não foi possível solicitar autorização ao Shizuku.")
        }
    }

    private fun saveAndStart() {
        val uri = brokerUri.text.toString().trim()
        if (!MqttTransportPolicy.validBrokerUri(uri)) {
            showError("URI inválida. Use wss://host:8883/mqtt, ssl://host:8883 ou tcp://host:1883, sem credenciais na URI.")
            return
        }
        val next = GatewayConfig(
            enabled = true,
            autoStart = autoStart.isChecked,
            brokerUri = uri,
            username = username.text.toString().trim(),
            topicPrefix = topicPrefix.text.toString().trim(),
            publishHomeAssistant = publishHomeAssistant.isChecked
        )
        if (MqttTopicBuilder.build(next.topicPrefix, "car.basic.vehicle_speed") == null) {
            showError("Prefixo de tópico inválido. Não use +, #, espaços ou segmentos vazios.")
            return
        }
        val passwordValue = password.text.toString()
        val hasConfiguredPassword = !clearPassword.isChecked &&
            (passwordValue.isNotEmpty() || store.password() != null)
        if (MqttTransportPolicy.credentialsRequireTls(uri, next.username, hasConfiguredPassword)) {
            showError("Credenciais MQTT exigem TLS. Use wss:// ou ssl://, ou remova as credenciais para usar tcp://.")
            return
        }
        val secretUpdate = when {
            clearPassword.isChecked -> ""
            passwordValue.isNotEmpty() -> passwordValue
            else -> null // Blank means keep the currently stored credential.
        }
        if (!store.save(next, secretUpdate)) {
            showError("Não foi possível proteger a senha no Android Keystore; o gateway não foi iniciado.")
            return
        }
        password.setText("")
        clearPassword.isChecked = false
        ContextCompat.startForegroundService(
            this,
            Intent(this, GatewayService::class.java).setAction(GatewayService.ACTION_START)
        )
        statusView.text = if (uri.startsWith("tcp://")) {
            "Iniciando sem TLS — use apenas em rede confiável"
        } else {
            "Iniciando conexão TLS"
        }
    }

    private fun stopGateway() {
        startService(Intent(this, GatewayService::class.java).setAction(GatewayService.ACTION_STOP))
        statusView.text = "Parando gateway"
    }

    private fun renderPropertyRows() {
        if (!::propertyRows.isInitialized) return
        propertyRows.removeAllViews()
        val query = if (::propertySearch.isInitialized) propertySearch.text.toString().trim().lowercase() else ""
        val entries = VehicleKeyCatalog.entries.filter { it.source == VehicleKeyCatalog.Source.OEM_PROPERTY }
            .map { it.key to (it.key.substringBeforeLast('.', "Outros")) } + (GpsLocationContract.KEY to "GPS")
        for ((group, rows) in entries.filter { it.first.contains(query, ignoreCase = true) }
            .groupBy { it.second }.toSortedMap()) {
            propertyRows.addView(TextView(this).apply { text = group; textSize = 15f; setPadding(0, dp(8), 0, dp(2)) })
            rows.sortedBy { it.first }.forEach { (key, _) ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                row.addView(TextView(this).apply {
                    text = key
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                val labels = listOf("Desativada", "Ao mudar") + PropertyPublicationSettingsCodec.INTERVAL_OPTIONS_MS.map { "A cada ${it / 1000}s" }
                val values = listOf(null, 0L) + PropertyPublicationSettingsCodec.INTERVAL_OPTIONS_MS
                val spinner = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
                    val selected = values.indexOf(propertySettings[key]).let { if (it < 0) 0 else it }
                    setSelection(selected)
                    onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                            if (values[position] == null) propertySettings.remove(key) else propertySettings[key] = values[position]!!
                        }
                    }
                }
                row.addView(spinner)
                propertyRows.addView(row)
            }
        }
    }

    private fun addField(parent: LinearLayout, label: String, value: String): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setPadding(0, dp(8), 0, dp(3))
        })
        return EditText(this).apply {
            setText(value)
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            parent.addView(this)
        }
    }

    private fun showError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        statusView.text = message
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val SHIZUKU_REQUEST_CODE = 1201
        private const val GPS_PERMISSION_REQUEST_CODE = 1202
    }
}
