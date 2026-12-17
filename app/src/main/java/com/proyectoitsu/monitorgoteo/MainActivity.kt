package com.proyectoitsu.monitorgoteo

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.UUID

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private const val CANAL_ALERTA_ID = "alerta_sin_flujo_iv"

private fun crearCanalAlerta(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val uriSonido = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val canal = NotificationChannel(
            CANAL_ALERTA_ID,
            "Alertas de Flujo Intravenoso",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifica con sonido cuando se detecta ausencia de flujo IV"
            setSound(uriSonido, audioAttributes)
            enableVibration(true)
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(canal)
    }
}

private fun dispararNotificacionYSonido(context: Context, mensaje: String, cama: String, paciente: String) {
    try {
        val uriSonido = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val ringtone = RingtoneManager.getRingtone(context.applicationContext, uriSonido)
        ringtone?.play()
    } catch (_: Exception) { }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
        != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }

    val notificacion = NotificationCompat.Builder(context, CANAL_ALERTA_ID)
        .setSmallIcon(android.R.drawable.ic_dialog_alert)
        .setContentTitle("Alerta: Sin flujo en $cama")
        .setContentText("$paciente — $mensaje")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .build()

    NotificationManagerCompat.from(context).notify(2026, notificacion)
}

private fun extraerBitsLdr(linea: String): Int? {
    val etiquetaMatch = Regex("(?:A0|LDR)\\s*[:=]?\\s*(\\d+)", RegexOption.IGNORE_CASE).find(linea)
    if (etiquetaMatch != null) {
        return etiquetaMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 1023)
    }
    if (linea.trim().matches(Regex("\\d+"))) {
        return linea.trim().toIntOrNull()?.coerceIn(0, 1023)
    }
    return null
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        crearCanalAlerta(this)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF0F4C81),
                    secondary = Color(0xFF00897B),
                    background = Color(0xFFF3F6FA),
                    surface = Color.White
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MonitorGoteoScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("MissingPermission")
@Composable
fun MonitorGoteoScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val bluetoothManager = remember {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    }
    val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    var socketActivo by remember { mutableStateOf<BluetoothSocket?>(null) }
    var conectado by remember { mutableStateOf(false) }
    var nombreDispositivo by remember { mutableStateOf("Sin vincular") }
    var mostrarDialogoBT by remember { mutableStateOf(false) }
    var dispositivosEmparejados by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }

    var paciente by remember { mutableStateOf("Carlos Méndez (Prueba)") }
    var cama by remember { mutableStateOf("Cama 04") }
    var unidad by remember { mutableStateOf("Medicina Interna") }
    var medicamento by remember { mutableStateOf("Solución Fisiológica 0.9% (500 mL)") }
    var editandoFicha by remember { mutableStateOf(false) }

    var enAlarma by remember { mutableStateOf(false) }
    var alertaYaNotificada by remember { mutableStateOf(false) }
    var textoEstado by remember { mutableStateOf("ESPERANDO CONEXIÓN BLUETOOTH") }
    var contadorGotas by remember { mutableIntStateOf(0) }
    var bitsLdrActual by remember { mutableStateOf<Int?>(null) }

    val voltajeLdrTexto = bitsLdrActual?.let { bits ->
        val voltios = bits * (5.0 / 1023.0)
        String.format(Locale.US, "%.2f V (ref. 5.0V)", voltios)
    } ?: "--.-- V (ref. 5.0V)"

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (perms[Manifest.permission.BLUETOOTH_CONNECT] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) &&
                (perms[Manifest.permission.BLUETOOTH_SCAN] == true ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
        } else {
            perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

        if (btOk) {
            dispositivosEmparejados = bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
            mostrarDialogoBT = true
        } else {
            Toast.makeText(context, "Se requieren permisos Bluetooth para conectar", Toast.LENGTH_LONG).show()
        }
    }

    fun abrirSelectorBluetooth() {
        if (bluetoothAdapter == null) {
            Toast.makeText(context, "Este dispositivo no soporta Bluetooth", Toast.LENGTH_SHORT).show()
            return
        }
        val permisosNecesarios = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        val todosConcedidos = permisosNecesarios.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (todosConcedidos) {
            dispositivosEmparejados = bluetoothAdapter.bondedDevices?.toList() ?: emptyList()
            mostrarDialogoBT = true
        } else {
            permissionLauncher.launch(permisosNecesarios)
        }
    }

    fun desconectar() {
        try {
            socketActivo?.close()
        } catch (_: Exception) { }
        socketActivo = null
        conectado = false
        enAlarma = false
        alertaYaNotificada = false
        nombreDispositivo = "Sin vincular"
        textoEstado = "DESCONECTADO"
    }

    fun conectarDispositivo(device: BluetoothDevice) {
        mostrarDialogoBT = false
        textoEstado = "CONECTANDO A ${device.name ?: "HC-05"}..."

        scope.launch(Dispatchers.IO) {
            try {
                socketActivo?.close()
                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                bluetoothAdapter?.cancelDiscovery()
                socket.connect()

                withContext(Dispatchers.Main) {
                    socketActivo = socket
                    conectado = true
                    enAlarma = false
                    alertaYaNotificada = false
                    nombreDispositivo = device.name ?: device.address
                    textoEstado = "FLUJO NORMAL / MONITOREANDO"
                }

                val reader = BufferedReader(InputStreamReader(socket.inputStream))
                while (isActive && socket.isConnected) {
                    val linea = reader.readLine()?.trim() ?: break
                    if (linea.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            val bitsDetectados = extraerBitsLdr(linea)
                            if (bitsDetectados != null) {
                                bitsLdrActual = bitsDetectados
                            }

                            val mayus = linea.uppercase(Locale.getDefault())
                            val esSinFlujo = mayus.contains("ALARMA") ||
                                mayus.contains("SIN FLUJO") ||
                                mayus.contains("NO FLUJO") ||
                                mayus.contains("NO HAY FLUJO") ||
                                mayus.contains("DETENIDO")

                            when {
                                esSinFlujo -> {
                                    enAlarma = true
                                    textoEstado = "ALARMA: SIN FLUJO / FIN DE SUERO"
                                    if (!alertaYaNotificada) {
                                        alertaYaNotificada = true
                                        dispararNotificacionYSonido(context, linea, cama, paciente)
                                    }
                                }
                                mayus.contains("NORMAL") -> {
                                    enAlarma = false
                                    alertaYaNotificada = false
                                    textoEstado = "FLUJO NORMAL / MONITOREANDO"
                                }
                                mayus.startsWith("GOTA") -> {
                                    contadorGotas += 1
                                    if (!enAlarma) {
                                        alertaYaNotificada = false
                                        textoEstado = "GOTEO ACTIVO DETECTADO"
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    desconectar()
                    Toast.makeText(context, "Error de enlace BT: verifica el HC-05", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val colorTarjetaEstado by animateColorAsState(
        targetValue = when {
            !conectado -> Color(0xFF475569)
            enAlarma -> Color(0xFFDC2626)
            else -> Color(0xFF059669)
        },
        label = "colorEstado"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Monitor de Infusión IV",
                            fontWeight = FontWeight.Bold,
                            fontSize = 19.sp
                        )
                        Text(
                            if (conectado) "Enlazado: $nombreDispositivo (9600 bps)" else "Módulo HC-05 desconectado",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.85f)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White
                ),
                actions = {
                    IconButton(onClick = { if (conectado) desconectar() else abrirSelectorBluetooth() }) {
                        Icon(
                            imageVector = if (conectado) Icons.Rounded.BluetoothConnected else Icons.Rounded.BluetoothSearching,
                            contentDescription = "Bluetooth",
                            tint = Color.White
                        )
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = colorTarjetaEstado),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when {
                                !conectado -> Icons.Rounded.SensorsOff
                                enAlarma -> Icons.Rounded.WarningAmber
                                else -> Icons.Rounded.CheckCircle
                            },
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = if (enAlarma) "ALERTA CLÍNICA — SIN FLUJO" else "ESTADO DEL SISTEMA",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = textoEstado,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Card(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.WaterDrop, contentDescription = null, tint = Color(0xFF0284C7))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Gotas Contadas", fontSize = 12.sp, color = Color.Gray)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Bottom
                        ) {
                            Text(
                                text = "$contadorGotas",
                                fontSize = 28.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF0F172A)
                            )
                            TextButton(
                                onClick = { contadorGotas = 0 },
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("Reiniciar", fontSize = 12.sp)
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.LightMode, contentDescription = null, tint = Color(0xFFD97706))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Sensor LDR (A0)", fontSize = 12.sp, color = Color.Gray)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = bitsLdrActual?.let { "$it bits" } ?: "--",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF0F172A)
                        )
                        Text(
                            text = voltajeLdrTexto,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF0F4C81)
                        )
                        Text("ADC 10 bits: 0 - 1023", fontSize = 11.sp, color = Color.Gray)
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.LocalHospital, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                "Ficha de Asignación Clínica",
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                color = Color(0xFF0F172A)
                            )
                        }
                        FilledTonalButton(
                            onClick = { editandoFicha = !editandoFicha },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(
                                if (editandoFicha) Icons.Rounded.Check else Icons.Rounded.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (editandoFicha) "Guardar" else "Editar", fontSize = 12.sp)
                        }
                    }

                    HorizontalDivider(color = Color(0xFFE2E8F0))

                    if (editandoFicha) {
                        OutlinedTextField(
                            value = paciente,
                            onValueChange = { paciente = it },
                            label = { Text("Nombre del Paciente") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = unidad,
                                onValueChange = { unidad = it },
                                label = { Text("Unidad / Servicio") },
                                modifier = Modifier.weight(1.4f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = cama,
                                onValueChange = { cama = it },
                                label = { Text("Cama") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                        }
                        OutlinedTextField(
                            value = medicamento,
                            onValueChange = { medicamento = it },
                            label = { Text("Medicamento / Solución IV") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        FilaDatoClinico(Icons.Rounded.Person, "Paciente", paciente)
                        FilaDatoClinico(Icons.Rounded.Apartment, "Unidad / Cama", "$unidad  •  $cama")
                        FilaDatoClinico(Icons.Rounded.Medication, "Medicamento", medicamento)
                    }
                }
            }

            Button(
                onClick = { if (conectado) desconectar() else abrirSelectorBluetooth() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (conectado) Color(0xFF334155) else MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(
                    if (conectado) Icons.Rounded.LinkOff else Icons.Rounded.Bluetooth,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (conectado) "Desconectar Módulo Bluetooth" else "Conectar Módulo HC-05 (Bluetooth)",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }

    if (mostrarDialogoBT) {
        AlertDialog(
            onDismissRequest = { mostrarDialogoBT = false },
            title = { Text("Seleccionar Módulo HC-05", fontWeight = FontWeight.Bold) },
            text = {
                if (dispositivosEmparejados.isEmpty()) {
                    Text("No hay dispositivos emparejados. Primero vincula tu HC-05 (PIN 1234) en los ajustes Bluetooth de Android.")
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(dispositivosEmparejados) { device ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { conectarDispositivo(device) },
                                colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F5F9))
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Rounded.Bluetooth, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column {
                                        Text(device.name ?: "Dispositivo sin nombre", fontWeight = FontWeight.Bold)
                                        Text(device.address, fontSize = 12.sp, color = Color.Gray)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { mostrarDialogoBT = false }) {
                    Text("Cerrar")
                }
            }
        )
    }
}

@Composable
fun FilaDatoClinico(icono: androidx.compose.ui.graphics.vector.ImageVector, titulo: String, valor: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icono, contentDescription = null, tint = Color(0xFF00897B), modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Column {
            Text(titulo, fontSize = 11.sp, color = Color.Gray)
            Text(valor, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF1E293B))
        }
    }
}
