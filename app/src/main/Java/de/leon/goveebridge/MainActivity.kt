package de.leon.goveebridge

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Intent

class MainActivity : Activity() {

    private val goveeServiceUuid = java.util.UUID.fromString("00010203-0405-0607-0809-0a0b0c0d1910")
    private val goveeCharUuid = java.util.UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b11")
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: android.bluetooth.BluetoothGattCharacteristic? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("govee_prefs", Context.MODE_PRIVATE)
        val savedMac = prefs.getString("mac", "D4:3A:00:46:4E:22")

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(60, 60, 60, 60)
        }

        val title = TextView(this).apply {
            text = "Govee Alexa Bridge - Einrichtung"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        }

        val macInput = EditText(this).apply {
            setText(savedMac)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setPadding(30, 30, 30, 30)
            textSize = 18f
        }

        val statusText = TextView(this).apply {
            text = "Status: Bereit. Gib die MAC-Adresse ein."
            textSize = 16f
            setTextColor(Color.YELLOW)
            setPadding(0, 40, 0, 40)
        }

        val saveButton = Button(this).apply {
            text = "Speichern & Verbinden"
            textSize = 18f
            setOnClickListener {
                val mac = macInput.text.toString().trim().uppercase()
                if (mac.length != 17) {
                    statusText.text = "Fehler: MAC muss 17 Zeichen haben!"
                    statusText.setTextColor(Color.RED)
                    return@setOnClickListener
                }
                prefs.edit().putString("mac", mac).apply()
                statusText.text = "Versuche Verbindung mit $mac ..."
                statusText.setTextColor(Color.YELLOW)
                connectToGovee(mac, statusText)
            }
        }

        val toggleButton = Button(this).apply {
            text = "Test: Licht Schalten"
            textSize = 18f
            setPadding(0, 20, 0, 0)
            setOnClickListener {
                sendToggleCommand(statusText)
            }
        }

        layout.addView(title)
        layout.addView(macInput)
        layout.addView(statusText)
        layout.addView(saveButton)
        layout.addView(toggleButton)

        setContentView(layout)
        startService(Intent(this, GoveeBridgeService::class.java))
    }

    private fun connectToGovee(mac: String, statusText: TextView) {
        try {
            val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = bluetoothManager.adapter
            val device = adapter.getRemoteDevice(mac)
            
            bluetoothGatt?.disconnect()
            bluetoothGatt = device.connectGatt(this, true, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                        gatt.discoverServices()
                        runOnUiThread {
                            statusText.text = "Verbunden! Teste jetzt das Schalten."
                            statusText.setTextColor(Color.GREEN)
                        }
                    } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                        runOnUiThread {
                            statusText.text = "Getrennt. Verbinde neu..."
                            statusText.setTextColor(Color.YELLOW)
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        writeCharacteristic = gatt.getService(goveeServiceUuid)?.getCharacteristic(goveeCharUuid)
                    }
                }
            })
        } catch (e: Exception) {
            runOnUiThread {
                statusText.text = "Fehler: ${e.message}"
                statusText.setTextColor(Color.RED)
            }
        }
    }

    private fun sendToggleCommand(statusText: TextView) {
        val char = writeCharacteristic
        if (char == null) {
            statusText.text = "Fehler: Noch nicht mit Govee verbunden!"
            statusText.setTextColor(Color.RED)
            return
        }

        val packet = ByteArray(20)
        packet[0] = 0x33
        packet[1] = 0x01
        packet[2] = 0x02 // Toggle Befehl

        var checksum: Byte = 0
        for (i in 0 until 19) {
            checksum = (checksum.toInt() xor packet[i].toInt()).toByte()
        }
        packet[19] = checksum

        char.value = packet
        char.writeType = android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        bluetoothGatt?.writeCharacteristic(char)
        statusText.text = "Schaltbefehl gesendet!"
    }
}
