package com.example.industrialhmi

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.PendingIntent
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.content.pm.ActivityInfo
import android.os.Build
import android.widget.Toast
import android.widget.EditText
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Button
import android.widget.LinearLayout
import android.text.InputType
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import android.graphics.*
import android.view.View
import android.view.WindowManager

import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager

import kotlin.math.*

class MainActivity : Activity() {

    private lateinit var usbManager: UsbManager
    private lateinit var hmi: Hmi

    private var serialPort: UsbSerialPort? = null
    private var usbConnection: UsbDeviceConnection? = null
    private var ioManager: SerialInputOutputManager? = null
    private var usbPermissionRequestPending = false
    private var usbReconnectTask: Runnable? = null

    private val permissionAction =
        "com.example.industrialhmi.USB_PERMISSION"

    private val rxBuffer = ArrayList<Int>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var zeroSequence = 0
    private var zeroAttempt = 0
    @Volatile private var zeroRequestPending = false
    private var zeroTimeoutTask: Runnable? = null

    // UART log storage is retained for internal diagnostics.
    private val uartLogLines = ArrayList<String>()
    private val uartLogLock = Any()
    private val MAX_UART_LOG_LINES = 500

    private companion object {
        const val FRAME_TYPE_DATA = 0x01
        const val FRAME_TYPE_COMMAND = 0x02
        const val FRAME_TYPE_ACK = 0x03
        const val COMMAND_ZERO_NEEDLES = 0x01
        const val ACK_OK = 0x01
        const val ZERO_TIMEOUT_MS = 1000L
        const val MAX_ZERO_ATTEMPTS = 3
        const val PREFS_NAME = "industrial_hmi_settings"
        const val PREF_PASSWORD_HASH = "password_hash"
        const val PREF_PASSWORD_SALT = "password_salt"
    }

    private val usbReceiver = object : BroadcastReceiver() {

        override fun onReceive(context: Context?, intent: Intent?) {

            if (intent?.action == permissionAction) {
                usbPermissionRequestPending = false
                val granted = intent.getBooleanExtra(
                    UsbManager.EXTRA_PERMISSION_GRANTED,
                    false
                )

                if (granted) {
                    connectUsb()
                } else {
                    if (::hmi.isInitialized) hmi.setUsbConnected(false)
                    showMessage("USB permission denied")
                }
            }

            if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                closeUsb()
                scheduleUsbReconnect(350L)
            }

            if (intent?.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                usbReconnectTask?.let { mainHandler.removeCallbacks(it) }
                usbReconnectTask = null
                usbPermissionRequestPending = false
                closeUsb()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation =
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )

        window.decorView.systemUiVisibility =
            (View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)

        usbManager =
            getSystemService(Context.USB_SERVICE) as UsbManager

        hmi = Hmi(this)
        hmi.setSettingsClickListener { showPasswordDialog() }

        // UART Monitor button has been removed.
        setContentView(hmi)
        ensureDefaultPassword()

        val filter = IntentFilter().apply {
            addAction(permissionAction)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(
                usbReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        connectUsb()
    }

    override fun onDestroy() {
        usbReconnectTask?.let { mainHandler.removeCallbacks(it) }
        usbReconnectTask = null
        closeUsb()

        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }

        super.onDestroy()
    }

    private fun showMessage(message: String) {
        runOnUiThread {
            Toast.makeText(
                this,
                message,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ---------------- UART LOG ----------------

    private fun uartHex(data: ByteArray): String =
        data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private fun logUartEvent(message: String) {
        val timestamp = java.text.SimpleDateFormat(
            "HH:mm:ss.SSS",
            java.util.Locale.US
        ).format(java.util.Date())

        val line = "[$timestamp] $message"

        synchronized(uartLogLock) {
            uartLogLines.add(line)
            while (uartLogLines.size > MAX_UART_LOG_LINES) {
                uartLogLines.removeAt(0)
            }
        }
    }

    private fun logUart(
        direction: String,
        data: ByteArray,
        description: String? = null
    ) {
        val timestamp = java.text.SimpleDateFormat(
            "HH:mm:ss.SSS",
            java.util.Locale.US
        ).format(java.util.Date())

        val suffix =
            if (description.isNullOrBlank()) "" else "  |  $description"

        val line = "[$timestamp] [$direction] ${uartHex(data)}$suffix"

        synchronized(uartLogLock) {
            uartLogLines.add(line)
            while (uartLogLines.size > MAX_UART_LOG_LINES) {
                uartLogLines.removeAt(0)
            }
        }

        // TX/RX are displayed directly on the HMI screen.
        if (::hmi.isInitialized) {
            hmi.setUartTraffic(direction, data)
        }
    }

    // ---------------- تنظیمات / PASSWORD ----------------

    private fun ensureDefaultPassword() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(PREF_PASSWORD_HASH) || !prefs.contains(PREF_PASSWORD_SALT)) {
            savePassword("1234")
        }
    }

    private fun passwordHash(password: String, salt: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        val hash = digest.digest(password.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(hash, Base64.NO_WRAP)
    }

    private fun savePassword(password: String) {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(PREF_PASSWORD_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(PREF_PASSWORD_HASH, passwordHash(password, salt))
            .apply()
    }

    private fun isPasswordCorrect(password: String): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saltText = prefs.getString(PREF_PASSWORD_SALT, null) ?: return false
        val storedHash = prefs.getString(PREF_PASSWORD_HASH, null) ?: return false
        val salt = Base64.decode(saltText, Base64.NO_WRAP)
        val candidate = passwordHash(password, salt)
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            storedHash.toByteArray(Charsets.UTF_8)
        )
    }

    private fun showPasswordDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "رمز عبور"
        }

        AlertDialog.Builder(this)
            .setTitle("رمز ورود تنظیمات")
            .setMessage("برای ورود به تنظیمات رمز را وارد کنید")
            .setView(input)
            .setNegativeButton("لغو", null)
            .setPositiveButton("ورود") { _, _ ->
                if (isPasswordCorrect(input.text.toString())) {
                    showSettingsMenu()
                } else {
                    showMessage("رمز عبور اشتباه است")
                }
            }
            .show()
    }

    private fun showSettingsMenu() {
        val options = arrayOf("صفر کردن عقربه‌ها", "تغییر رمز عبور")

        AlertDialog.Builder(this)
            .setTitle("تنظیمات")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> confirmZeroNeedles()
                    1 -> showChangePasswordDialog()
                }
            }
            .setNegativeButton("بستن", null)
            .show()
    }

    private fun showChangePasswordDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 8, 24, 0)
        }

        val newPassword = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "رمز جدید"
        }

        val confirmPassword = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "تکرار رمز جدید"
        }

        container.addView(newPassword)
        container.addView(confirmPassword)

        AlertDialog.Builder(this)
            .setTitle("تغییر رمز عبور")
            .setView(container)
            .setNegativeButton("لغو", null)
            .setPositiveButton("ذخیره", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val first = newPassword.text.toString()
                        val second = confirmPassword.text.toString()

                        if (first.length < 4) {
                            newPassword.error = "رمز باید حداقل ۴ رقم باشد"
                        } else if (first != second) {
                            confirmPassword.error = "رمزها یکسان نیستند"
                        } else {
                            savePassword(first)
                            dialog.dismiss()
                            showMessage("رمز عبور تغییر کرد")
                        }
                    }
                }
                dialog.show()
            }
    }

    private fun confirmZeroNeedles() {
        AlertDialog.Builder(this)
            .setTitle("صفر کردن عقربه‌ها")
            .setMessage("فرمان صفر کردن عقربه‌ها به میکروکنترلر ارسال شود؟")
            .setNegativeButton("لغو", null)
            .setPositiveButton("شروع") { _, _ -> startZeroCalibration() }
            .show()
    }

    private fun startZeroCalibration() {
        if (serialPort == null) {
            showMessage("ارتباط FT232 برقرار نیست")
            return
        }

        if (zeroRequestPending) return

        zeroSequence = (zeroSequence + 1) and 0xFF
        zeroAttempt = 0
        zeroRequestPending = true
        sendZeroCommandAttempt()
    }

    private fun sendZeroCommandAttempt() {
        val port = serialPort

        if (port == null) {
            finishZeroCalibration(false, "ارتباط USB قطع است")
            return
        }

        zeroAttempt++

        try {
            // Command frame: AA 55, version, type, sequence, payload length,
            // command ID, six reserved bytes, CRC-16/CCITT-FALSE.
            val frame = IntArray(15)
            frame[0] = 0xAA
            frame[1] = 0x55
            frame[2] = 0x01
            frame[3] = FRAME_TYPE_COMMAND
            frame[4] = zeroSequence
            frame[5] = 0x07
            frame[6] = COMMAND_ZERO_NEEDLES

            val crc = crc16(frame, 2, 11)
            frame[13] = (crc shr 8) and 0xFF
            frame[14] = crc and 0xFF

            val txBytes = ByteArray(frame.size) { frame[it].toByte() }

            port.write(txBytes, 1000)

            // Display the transmitted bytes on the main screen.
            hmi.setUartTraffic("TX", txBytes)

            logUart("TX", txBytes, "ZERO COMMAND seq=$zeroSequence")

        } catch (e: Exception) {
            finishZeroCalibration(false, "USB write error: ${e.message}")
            return
        }

        zeroTimeoutTask?.let { mainHandler.removeCallbacks(it) }

        zeroTimeoutTask = Runnable {
            if (!zeroRequestPending) return@Runnable

            if (zeroAttempt < MAX_ZERO_ATTEMPTS) {
                sendZeroCommandAttempt()
            } else {
                finishZeroCalibration(false, "پس از ۳ تلاش پاسخی از میکرو دریافت نشد")
            }
        }

        mainHandler.postDelayed(zeroTimeoutTask!!, ZERO_TIMEOUT_MS)
        showMessage("Zero command sent (${zeroAttempt}/$MAX_ZERO_ATTEMPTS)")
    }

    private fun handleZeroAck(sequence: Int, status: Int) {
        if (!zeroRequestPending || sequence != zeroSequence) return

        if (status == ACK_OK) {
            finishZeroCalibration(true, "عقربه‌ها صفر شدند")
        } else {
            finishZeroCalibration(false, "میکروکنترلر فرمان صفر را رد کرد")
        }
    }

    private fun finishZeroCalibration(success: Boolean, message: String) {
        zeroRequestPending = false
        zeroTimeoutTask?.let { mainHandler.removeCallbacks(it) }
        zeroTimeoutTask = null

        if (success) hmi.setNeedlesZero()

        showMessage(message)
    }

    // Retry USB discovery after detach/attach or a serial I/O failure.
    private fun scheduleUsbReconnect(delayMs: Long) {
        usbReconnectTask?.let { mainHandler.removeCallbacks(it) }

        val task = Runnable {
            usbReconnectTask = null
            if (!isFinishing && !isDestroyed) {
                connectUsb()
            }
        }

        usbReconnectTask = task
        mainHandler.postDelayed(task, delayMs)
    }

    // پيدا کردن FT232 و درخواست مجوز USB
    private fun connectUsb() {

        if (serialPort != null || usbPermissionRequestPending) return

        val drivers =
            UsbSerialProber.getDefaultProber()
                .findAllDrivers(usbManager)

        if (drivers.isEmpty()) {
            if (::hmi.isInitialized) hmi.setUsbConnected(false)
            return
        }

        val driver = drivers[0]
        val device = driver.device

        if (!usbManager.hasPermission(device)) {

            val intent = Intent(permissionAction).apply {
                setPackage(packageName)
            }

            val flags =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    PendingIntent.FLAG_MUTABLE
                else
                    0

            val permissionIntent = PendingIntent.getBroadcast(
                this,
                0,
                intent,
                flags
            )

            usbPermissionRequestPending = true
            usbManager.requestPermission(
                device,
                permissionIntent
            )

            return
        }

        openSerialPort(driver)
    }

    // باز کردن پورت سريال
    private fun openSerialPort(
        driver: com.hoho.android.usbserial.driver.UsbSerialDriver
    ) {

        try {

            val connection =
                usbManager.openDevice(driver.device)

            if (connection == null) {
                closeUsb()
                showMessage("اتصال USB برقرار نشد")
                scheduleUsbReconnect(1000L)
                return
            }

            val port = driver.ports[0]

            port.open(connection)

            port.setParameters(
                115200,
                8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE
            )

            usbConnection = connection
            serialPort = port
            hmi.setUsbConnected(true)
            logUartEvent("USB CONNECTED - FT232 / 115200 8N1")

            ioManager = SerialInputOutputManager(
                port,
                object : SerialInputOutputManager.Listener {

                    override fun onNewData(data: ByteArray) {
                        parseIncoming(data)
                    }

                    override fun onRunError(e: Exception) {
                        mainHandler.post {
                            closeUsb()
                            showMessage("ارتباط USB قطع شد")
                            scheduleUsbReconnect(1000L)
                        }
                    }
                }
            )

            ioManager?.start()

            showMessage("مبدل FT232 متصل شد")

        } catch (e: Exception) {
            closeUsb()
            showMessage("USB error: ${e.message}")
            scheduleUsbReconnect(1000L)
        }
    }
