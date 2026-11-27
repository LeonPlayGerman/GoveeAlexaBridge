package de.leon.goveebridge

import android.Manifest
import android.app.*
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.*
import android.view.Gravity
import android.widget.*
import java.net.*
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("govee_prefs", Context.MODE_PRIVATE)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(80, 60, 80, 60)
        }

        val title = TextView(this).apply {
            text = "Govee H617E → Alexa Bridge"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 30)
        }

        val macInput = EditText(this).apply {
            hint = "MAC-Adresse (z.B. A4:C1:38:XX:XX:XX)"
            setText(prefs.getString("mac", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setPadding(30, 25, 30, 25)
        }

        val statusText = TextView(this).apply {
            text = "Status: Bereit"
            textSize = 16f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 25, 0, 25)
        }

        val saveBtn = Button(this).apply {
            text = "Speichern & Bridge starten"
            setOnClickListener {
                val mac = macInput.text.toString().trim().uppercase()
                if (mac.length != 17) {
                    statusText.text = "Fehler: Ungültige MAC-Adresse!"
                    return@setOnClickListener
                }
                prefs.edit().putString("mac", mac).apply()
                requestPermissionsIfNeeded()
                startForegroundService(Intent(this@MainActivity, GoveeBridgeService::class.java))
                statusText.text = "Bridge läuft im Hintergrund! Sag jetzt: 'Alexa, suche nach neuen Geräten'"
            }
        }

        val testBtn = Button(this).apply {
            text = "Test: Ein / Aus schalten"
            setOnClickListener {
                sendBroadcast(Intent("DE.LEON.GOVEE.TOGGLE"))
            }
        }

        layout.addView(title)
        layout.addView(macInput)
        layout.addView(statusText)
        layout.addView(saveBtn)
        layout.addView(testBtn)
        setContentView(layout)

        requestPermissionsIfNeeded()
    }

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 101)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val mac = context.getSharedPreferences("govee_prefs", Context.MODE_PRIVATE).getString("mac", "")
            if (!mac.isNullOrEmpty()) {
                context.startForegroundService(Intent(context, GoveeBridgeService::class.java))
            }
        }
    }
}

class GoveeBridgeService : Service() {
    private val serviceUuid = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d1910")
    private val charUuid = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b11")
    private val deviceName = "Schlafzimmer RGB Strip"

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false
    private var currentState = false

    private val testReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            sendPower(!currentState)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel("govee", "Govee Bridge", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notif = Notification.Builder(this, "govee")
            .setContentTitle("Govee Alexa Bridge aktiv")
            .setContentText(deviceName)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(1, notif)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Govee::WakeLock").apply { acquire() }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wm.createMulticastLock("GoveeMulticast").apply { acquire() }

        registerReceiver(testReceiver, IntentFilter("DE.LEON.GOVEE.TOGGLE"), RECEIVER_EXPORTED)
        running = true
        connectBle()
        startSsdp()
        startHttp()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (writeChar == null) connectBle()
        return START_STICKY
    }

    private fun connectBle() {
        val mac = getSharedPreferences("govee_prefs", Context.MODE_PRIVATE).getString("mac", "") ?: return
        if (mac.isEmpty()) return
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            val device = adapter.getRemoteDevice(mac)
            gatt?.close()
            gatt = device.connectGatt(this, true, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
                }
                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    writeChar = g.getService(serviceUuid)?.getCharacteristic(charUuid)
                }
            })
        } catch (_: Exception) {}
    }

    private fun sendPower(on: Boolean) {
        val char = writeChar ?: run { connectBle(); return }
        val pkt = ByteArray(20)
        pkt[0] = 0x33
        pkt[1] = 0x01
        pkt[2] = if (on) 0x01 else 0x00
        var cs: Byte = 0
        for (i in 0 until 19) cs = (cs.toInt() xor pkt[i].toInt()).toByte()
        pkt[19] = cs
        try {
            char.value = pkt
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            gatt?.writeCharacteristic(char)
            currentState = on
        } catch (_: Exception) { connectBle() }
    }

    private fun startSsdp() {
        thread {
            try {
                val socket = MulticastSocket(1900).apply { reuseAddress = true }
                socket.joinGroup(InetAddress.getByName("239.255.255.250"))
                val buf = ByteArray(1024)
                while (running) {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    val msg = String(p.data, 0, p.length)
                    if (msg.contains("M-SEARCH") && (msg.contains("upnp:rootdevice") || msg.contains("belkin"))) {
                        val ip = getIp()
                        val resp = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=86400\r\nEXT:\r\nLOCATION: http://$ip:8080/setup.xml\r\nOPT: \"http://schemas.upnp.org/upnp/1/0/\"; ns=01\r\nST: urn:Belkin:device:**\r\nUSN: uuid:Socket-1_0-221517K0101769::urn:Belkin:device:**\r\n\r\n"
                        val b = resp.toByteArray()
                        socket.send(DatagramPacket(b, b.size, p.address, p.port))
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun startHttp() {
        thread {
            try {
                val server = ServerSocket(8080)
                while (running) {
                    val c = server.accept()
                    thread {
                        try {
                            val input = c.getInputStream().bufferedReader()
                            val req = input.readLine() ?: ""
                            var body = ""
                            while (input.ready()) body += input.read().toChar()
                            val out = c.getOutputStream()
                            if (req.contains("GET /setup.xml")) {
                                val xml = "<?xml version=\"1.0\"?><root><device><deviceType>urn:Belkin:device:controllee:1</deviceType><friendlyName>$deviceName</friendlyName><manufacturer>Belkin International Inc.</manufacturer><modelName>Socket</modelName><UDN>uuid:Socket-1_0-221517K0101769</UDN></device></root>"
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${xml.length}\r\n\r\n$xml".toByteArray())
                            } else if (req.contains("POST /upnp/control/basicevent1")) {
                                if (body.contains("<BinaryState>1</BinaryState>")) sendPower(true)
                                else if (body.contains("<BinaryState>0</BinaryState>")) sendPower(false)
                                val st = if (currentState) "1" else "0"
                                val soap = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:SetBinaryStateResponse xmlns:u=\"urn:Belkin:service:basicevent:1\"><BinaryState>$st</BinaryState></u:SetBinaryStateResponse></s:Body></s:Envelope>"
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${soap.length}\r\n\r\n$soap".toByteArray())
                            }
                            out.flush()
                        } catch (_: Exception) {} finally { c.close() }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun getIp(): String {
        NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
            ni.inetAddresses.toList().forEach { addr ->
                if (!addr.isLoopbackAddress && addr is Inet4Address) return addr.hostAddress ?: ""
            }
        }
        return "127.0.0.1"
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        running = false
        unregisterReceiver(testReceiver)
        wakeLock?.release()
        multicastLock?.release()
        super.onDestroy()
    }
}
