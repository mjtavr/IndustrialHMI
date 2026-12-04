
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

    // UART monitor: keeps a rolling log even while its window is closed.
    private val uartLogLines = ArrayList<String>()
    private val uartLogLock = Any()
    private var uartLogTextView: TextView? = null
    private var uartLogScrollView: ScrollView? = null
    private var uartMonitorDialog: AlertDialog? = null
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

                logUartEvent(
                    if (granted) "USB PERMISSION GRANTED"
                    else "USB PERMISSION DENIED"
                )
                if (granted) {
                    connectUsb()
                } else {
                    if (::hmi.isInitialized) hmi.setUsbConnected(false)
                    showMessage("USB permission denied")
                }
            }

            if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                logUartEvent(
                    "USB DEVICE ATTACHED" +
                        (device?.let { " VID=${it.vendorId} PID=${it.productId} ID=${it.deviceId}" } ?: "")
                )
                // A previous port object may still exist after an unnoticed disconnect.
                closeUsb()
                scheduleUsbReconnect(350L)
            }

            if (intent?.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                logUartEvent(
                    "USB DEVICE DETACHED" +
                        (device?.let { " VID=${it.vendorId} PID=${it.productId} ID=${it.deviceId}" } ?: "")
                )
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
        hmi.setUartMonitorClickListener { showUartMonitor() }
        setContentView(hmi)
        ensureDefaultPassword()
        logUartEvent("APP STARTED")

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
        logUartEvent("APP RESUMED - USB discovery requested")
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

    // ---------------- UART MONITOR ----------------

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
        refreshUartMonitor()
    }

    private fun logUart(direction: String, data: ByteArray, description: String? = null) {
        val timestamp = java.text.SimpleDateFormat(
            "HH:mm:ss.SSS",
            java.util.Locale.US
        ).format(java.util.Date())
        val suffix = if (description.isNullOrBlank()) "" else "  |  $description"
        val line = "[$timestamp] [$direction] ${uartHex(data)}$suffix"
        synchronized(uartLogLock) {
            uartLogLines.add(line)
            while (uartLogLines.size > MAX_UART_LOG_LINES) {
                uartLogLines.removeAt(0)
            }
        }
        refreshUartMonitor()
    }

    private fun refreshUartMonitor() {
        if (uartLogTextView == null) return
        val snapshot = synchronized(uartLogLock) {
            uartLogLines.joinToString("\n")
        }
        runOnUiThread {
            val currentView = uartLogTextView ?: return@runOnUiThread
            currentView.text = if (snapshot.isEmpty()) {
                "هنوز داده‌ای ثبت نشده است."
            } else {
                snapshot
            }
            uartLogScrollView?.post {
                uartLogScrollView?.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun showUartMonitor() {
        if (uartMonitorDialog?.isShowing == true) return
        logUartEvent("UART MONITOR OPENED")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 14, 18, 10)
            setBackgroundColor(Color.rgb(20, 30, 37))
        }

        val title = TextView(this).apply {
            text = "UART Monitor  |  115200  8N1"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4, 2, 4, 12)
        }
        root.addView(title)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(8, 15, 20))
            isFillViewport = true
        }
        val logView = TextView(this).apply {
            setTextColor(Color.rgb(190, 225, 220))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(10, 10, 10, 10)
            text = synchronized(uartLogLock) {
                if (uartLogLines.isEmpty()) "هنوز داده‌ای ثبت نشده است."
                else uartLogLines.joinToString("\n")
            }
        }
        scroll.addView(logView, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
        }
        val clearButton = Button(this).apply {
            text = "پاک کردن گزارش"
            setOnClickListener {
                synchronized(uartLogLock) { uartLogLines.clear() }
                refreshUartMonitor()
            }
        }
        val closeButton = Button(this).apply {
            text = "بستن"
            setOnClickListener { uartMonitorDialog?.dismiss() }
        }
        buttons.addView(clearButton)
        buttons.addView(closeButton)
        root.addView(buttons)

        uartLogTextView = logView
        uartLogScrollView = scroll

        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .create()
        uartMonitorDialog = dialog
        dialog.setOnDismissListener {
            logUartEvent("UART MONITOR CLOSED")
            uartMonitorDialog = null
            uartLogTextView = null
            uartLogScrollView = null
        }
        dialog.show()
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )
        refreshUartMonitor()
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
        logUartEvent("ZERO REQUEST STARTED")
        if (serialPort == null) {
            logUartEvent("ZERO REQUEST ABORTED - serial port is not open")
            showMessage("ارتباط FT232 برقرار نیست")
            return
        }
        if (zeroRequestPending) {
            logUartEvent("ZERO REQUEST IGNORED - another zero request is pending")
            return
        }
        zeroSequence = (zeroSequence + 1) and 0xFF
        zeroAttempt = 0
        zeroRequestPending = true
        logUartEvent("ZERO REQUEST ACCEPTED seq=$zeroSequence")
        sendZeroCommandAttempt()
    }

    private fun sendZeroCommandAttempt() {
        val port = serialPort
        if (port == null) {
            logUartEvent("ZERO TX ABORTED - serial port is null")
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
            logUart("TX ATTEMPT", txBytes, "ZERO COMMAND seq=$zeroSequence attempt=$zeroAttempt/$MAX_ZERO_ATTEMPTS")
            port.write(txBytes, 1000)
            logUartEvent("TX WRITE OK - ZERO COMMAND seq=$zeroSequence attempt=$zeroAttempt")
        } catch (e: Exception) {
            logUartEvent("TX WRITE ERROR - ZERO COMMAND seq=$zeroSequence attempt=$zeroAttempt : ${e.javaClass.simpleName}: ${e.message}")
            finishZeroCalibration(false, "USB write error: ${e.message}")
            return
        }

        zeroTimeoutTask?.let { mainHandler.removeCallbacks(it) }
        zeroTimeoutTask = Runnable {
            if (!zeroRequestPending) return@Runnable
            logUartEvent("ZERO ACK TIMEOUT - seq=$zeroSequence attempt=$zeroAttempt/$MAX_ZERO_ATTEMPTS")
            if (zeroAttempt < MAX_ZERO_ATTEMPTS) {
                logUartEvent("ZERO COMMAND RETRY")
                sendZeroCommandAttempt()
            } else {
                logUartEvent("ZERO COMMAND FAILED - no ACK after $MAX_ZERO_ATTEMPTS attempts")
                finishZeroCalibration(false, "پس از ۳ تلاش پاسخی از میکرو دریافت نشد")
            }
        }
        mainHandler.postDelayed(zeroTimeoutTask!!, ZERO_TIMEOUT_MS)
        showMessage("Zero command sent (${zeroAttempt}/$MAX_ZERO_ATTEMPTS)")
    }

    private fun handleZeroAck(sequence: Int, status: Int) {
        if (!zeroRequestPending || sequence != zeroSequence) {
            logUartEvent("UNMATCHED ACK seq=$sequence status=$status expected=$zeroSequence")
            return
        }
        if (status == ACK_OK) {
            finishZeroCalibration(true, "عقربه‌ها صفر شدند")
        } else {
            finishZeroCalibration(false, "میکروکنترلر فرمان صفر را رد کرد")
        }
    }

    private fun finishZeroCalibration(success: Boolean, message: String) {
        logUartEvent("ZERO RESULT - ${if (success) "SUCCESS" else "FAILED"} - $message")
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
        if (serialPort != null) return
        if (usbPermissionRequestPending) {
            logUartEvent("USB SCAN SKIPPED - permission request is pending")
            return
        }

        logUartEvent("USB SCAN STARTED")
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (e: Exception) {
            logUartEvent("USB SCAN ERROR - ${e.javaClass.simpleName}: ${e.message}")
            if (::hmi.isInitialized) hmi.setUsbConnected(false)
            return
        }

        if (drivers.isEmpty()) {
            logUartEvent("NO USB SERIAL DEVICE FOUND")
            if (::hmi.isInitialized) hmi.setUsbConnected(false)
            return
        }

        logUartEvent("USB SERIAL DEVICES FOUND: ${drivers.size}")
        val driver = drivers[0]
        val device = driver.device
        logUartEvent(
            "USB DEVICE SELECTED - ${driver.javaClass.simpleName} " +
                "VID=${device.vendorId} PID=${device.productId} ID=${device.deviceId}"
        )

        if (!usbManager.hasPermission(device)) {
            logUartEvent("USB PERMISSION REQUESTED")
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
            try {
                usbManager.requestPermission(device, permissionIntent)
                logUartEvent("USB PERMISSION REQUEST SENT TO ANDROID")
            } catch (e: Exception) {
                usbPermissionRequestPending = false
                logUartEvent("USB PERMISSION REQUEST ERROR - ${e.javaClass.simpleName}: ${e.message}")
                showMessage("USB permission error: ${e.message}")
            }
            return
        }

        openSerialPort(driver)
    }

    // باز کردن پورت سريال
    private fun openSerialPort(
        driver: com.hoho.android.usbserial.driver.UsbSerialDriver
    ) {
        logUartEvent("OPENING SERIAL PORT")

        try {
            val connection = usbManager.openDevice(driver.device)

            if (connection == null) {
                logUartEvent("USB OPEN FAILED - openDevice returned null")
                closeUsb()
                showMessage("اتصال USB برقرار نشد")
                scheduleUsbReconnect(1000L)
                return
            }

            val port = driver.ports[0]

            port.open(connection)
            logUartEvent("SERIAL PORT OPENED")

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
            logUartEvent("SERIAL CONFIGURATION OK - 115200 baud, 8 data bits, no parity, 1 stop bit")

            ioManager = SerialInputOutputManager(
                port,
                object : SerialInputOutputManager.Listener {

                    override fun onNewData(data: ByteArray) {
                        parseIncoming(data)
                    }

                    override fun onRunError(e: Exception) {
                        logUartEvent("SERIAL IO ERROR - ${e.javaClass.simpleName}: ${e.message}")
                        // Do not leave a stale serialPort reference behind.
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
            logUartEvent("SERIAL PORT OPEN/CONFIG ERROR - ${e.javaClass.simpleName}: ${e.message}")
            closeUsb()
            showMessage("USB error: ${e.message}")
            scheduleUsbReconnect(1000L)
        }
    }

    // بستن ارتباط
    private fun closeUsb() {
        if (serialPort != null) {
            logUartEvent("USB DISCONNECTED")
        }

        try {
            ioManager?.stop()
        } catch (_: Exception) {
        }

        ioManager = null

        try {
            serialPort?.close()
        } catch (_: Exception) {
        }

        serialPort = null

        try {
            usbConnection?.close()
        } catch (_: Exception) {
        }

        usbConnection = null
        usbPermissionRequestPending = false
        synchronized(rxBuffer) {
            rxBuffer.clear()
        }
        if (::hmi.isInitialized) hmi.setUsbConnected(false)
    }

    // دريافت اطلاعات؛ ممکن است هر بار فقط بخشي از فريم برسد
    private fun parseIncoming(data: ByteArray) {
        // Log the exact byte chunk delivered by the USB serial driver before parsing.
        logUart("RX", data)

        synchronized(rxBuffer) {

            for (b in data) {
                rxBuffer.add(b.toInt() and 0xFF)
            }

            while (rxBuffer.size >= 15) {

                // پيدا کردن سرآيند AA 55
                if (rxBuffer[0] != 0xAA ||
                    rxBuffer[1] != 0x55) {

                    rxBuffer.removeAt(0)
                    continue
                }

                // کنترل نسخه، نوع و طول
                if (rxBuffer[2] != 0x01 ||
                    (rxBuffer[3] != FRAME_TYPE_DATA && rxBuffer[3] != FRAME_TYPE_ACK) ||
                    rxBuffer[5] != 0x07) {
                    logUartEvent(
                        "RX INVALID FRAME HEADER/VERSION/TYPE/LENGTH - " +
                            rxBuffer.take(6).joinToString(" ") { "%02X".format(it) }
                    )
                    rxBuffer.removeAt(0)
                    continue
                }

                val frame = IntArray(15) {
                    rxBuffer[it]
                }

                val calculatedCrc =
                    crc16(frame, 2, 11)

                val receivedCrc =
                    (frame[13] shl 8) or frame[14]

                if (calculatedCrc != receivedCrc) {
                    logUartEvent(
                        "RX CRC ERROR: ${frame.joinToString(" ") { "%02X".format(it) }} " +
                                "calc=%04X recv=%04X".format(calculatedCrc, receivedCrc)
                    )
                    rxBuffer.removeAt(0)
                    continue
                }

                // پاسخ ACK فرمان صفر کردن عقربه ها
                if (frame[3] == FRAME_TYPE_ACK) {
                    logUartEvent(
                        "RX ACK seq=${frame[4]} status=${frame[6]} " +
                                if (frame[6] == ACK_OK) "(OK)" else "(ERROR)"
                    )
                    handleZeroAck(frame[4], frame[6])
                    repeat(15) { rxBuffer.removeAt(0) }
                    continue
                }

                // Horizontal angle supports both signed -180..+180 and
                // unsigned legacy 0..360 encoding in the same 16-bit field.
                val hWireRaw = (frame[6] shl 8) or frame[7]
                val hRaw = when {
                    hWireRaw <= 18000 -> hWireRaw
                    hWireRaw <= 36000 -> hWireRaw - 36000
                    else -> hWireRaw - 65536
                }
                val vRaw = signed16(frame[8], frame[9])

                val water = frame[10]
                val foam = frame[11]
                val status = frame[12]

                // اعتبارسنجي داده ها
                if (hRaw in -18000..18000 &&
                    vRaw in -9000..9000 &&
                    water in 0..100 &&
                    foam in 0..100) {

                    val heading = hRaw / 100f
                    val vertical = vRaw / 100f
                    logUartEvent(
                        "RX DATA seq=${frame[4]} H=${"%.2f".format(java.util.Locale.US, heading)}° " +
                                "V=${"%.2f".format(java.util.Locale.US, vertical)}° " +
                                "WATER=$water% FOAM=$foam% STATUS=$status"
                    )

                    runOnUiThread {
                        hmi.updateData(
                            heading,
                            vertical,
                            water,
                            foam
                        )
                    }
                }

                // حذف فريم دريافت شده
                repeat(15) {
                    rxBuffer.removeAt(0)
                }
            }

            // جلوگيري از رشد بي نهايت بافر در صورت داده نامعتبر
            if (rxBuffer.size > 256) {
                rxBuffer.clear()
            }
        }
    }

    private fun signed16(high: Int, low: Int): Int {
        return ((high shl 8) or low).toShort().toInt()
    }

    // CRC-16/CCITT-FALSE
    private fun crc16(
        data: IntArray,
        start: Int,
        length: Int
    ): Int {

        var crc = 0xFFFF

        for (i in start until start + length) {

            crc = crc xor (data[i] shl 8)

            repeat(8) {

                crc = if ((crc and 0x8000) != 0) {
                    (crc shl 1) xor 0x1021
                } else {
                    crc shl 1
                }

                crc = crc and 0xFFFF
            }
        }

        return crc
    }
}

// ======================================================
// HMI DISPLAY
// ======================================================

class Hmi(context: Context) : View(context) {

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    // Dark blue-gray industrial background
    private val bg = Color.rgb(43, 57, 68)
    private val pane = Color.rgb(31, 44, 53)
    private val edge = Color.rgb(91, 111, 122)
    private val white = Color.rgb(235, 242, 246)
    private val mute = Color.rgb(151, 169, 179)
    private val teal = Color.rgb(0, 220, 195)
    private val blue = Color.rgb(55, 165, 245)
    private val dark = Color.rgb(7, 13, 18)

    @Volatile private var usbConnected = false
    private var settingsClickListener: (() -> Unit)? = null
    private var uartMonitorClickListener: (() -> Unit)? = null

    fun setSettingsClickListener(listener: () -> Unit) {
        settingsClickListener = listener
    }

    fun setUartMonitorClickListener(listener: () -> Unit) {
        uartMonitorClickListener = listener
    }

    fun setNeedlesZero() {
        circularValue = 90f
        arcValue = 0f
        postInvalidate()
    }

    fun setUsbConnected(connected: Boolean) {
        usbConnected = connected
        postInvalidate()
    }

    @Volatile private var circularValue = 65f
    @Volatile private var arcValue = 25f
    @Volatile private var waterLevel = 72f
    @Volatile private var foamLevel = 38f

    fun updateData(
        heading: Float,
        vertical: Float,
        water: Int,
        foam: Int
    ) {
        circularValue = heading.coerceIn(-180f, 180f)
        arcValue = vertical.coerceIn(-30f, 90f)
        waterLevel = water.coerceIn(0, 100).toFloat()
        foamLevel = foam.coerceIn(0, 100).toFloat()

        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val sx = width / 800f
        val sy = height / 480f

        canvas.save()
        canvas.scale(sx, sy)

        p.style = Paint.Style.FILL
        p.color = bg
        canvas.drawRect(0f, 0f, 800f, 480f, p)

        // Paint the right gauge face first so the left circular gauge remains
        // visually in front wherever the two display areas approach each other.
        drawRightArcFace(canvas, 445f, 240f, 190f)
        circularGauge(canvas, 200f, 240f, 190f)
        rightArcGauge(canvas, 445f, 240f, 190f)

        drawLevelColumns(canvas)
        drawConnectionStatus(canvas)
        drawSettingsButton(canvas)

        canvas.restore()
    }

    private fun drawSettingsButton(c: Canvas) {
        val rect = RectF(350f, 426f, 480f, 466f)
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            intArrayOf(Color.rgb(73, 96, 108), Color.rgb(28, 43, 52)),
            null, Shader.TileMode.CLAMP
        )
        c.drawRoundRect(rect, 8f, 8f, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f
        p.color = Color.rgb(135, 158, 169)
        c.drawRoundRect(rect, 8f, 8f, p)
        p.style = Paint.Style.FILL
        p.color = white
        p.textSize = 16f
        p.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        c.drawText("تنظیمات", rect.centerX(), rect.centerY() + 5f, p)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.action == android.view.MotionEvent.ACTION_UP) {
            val x = event.x * 800f / width
            val y = event.y * 480f / height
            if (x in 350f..480f && y in 426f..466f) {
                settingsClickListener?.invoke()
                return true
            }
            if (x in 490f..630f && y in 426f..466f) {
                uartMonitorClickListener?.invoke()
                return true
            }
        }
        return true
    }

    private fun drawConnectionStatus(c: Canvas) {
        // Compact USB status placed immediately beside the Settings button.
        val left = 490f
        val top = 426f
        val right = 630f
        val bottom = 466f

        p.style = Paint.Style.FILL
        p.color = Color.rgb(28, 41, 49)
        c.drawRoundRect(left, top, right, bottom, 8f, 8f, p)

        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.3f
        p.color = Color.rgb(95, 117, 128)
        c.drawRoundRect(left, top, right, bottom, 8f, 8f, p)

        val ledColor = if (usbConnected)
            Color.rgb(45, 220, 115) else Color.rgb(235, 75, 65)

        p.style = Paint.Style.FILL
        p.color = Color.rgb(8, 14, 18)
        c.drawCircle(508f, 446f, 8f, p)
        p.color = ledColor
        c.drawCircle(508f, 446f, 5f, p)

        // The entire panel is a visible, tappable UART monitor button.
        p.color = white
        p.textSize = 14f
        p.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        c.drawText("مانیتور", 574f, 442f, p)

        p.color = if (usbConnected) Color.rgb(90, 235, 150) else Color.rgb(255, 145, 130)
        p.textSize = 10f
        p.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        c.drawText(if (usbConnected) "USB: متصل" else "USB: قطع", 574f, 457f, p)
    }

    private fun draw3DBezel(
        c: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        startAngle: Float,
        sweepAngle: Float
    ) {
        val oval = RectF(
            cx - r, cy - r,
            cx + r, cy + r
        )

        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND

        p.color = Color.rgb(5, 9, 12)
        p.strokeWidth = 16f
        c.drawArc(oval, startAngle, sweepAngle, false, p)

        p.color = Color.rgb(45, 57, 65)
        p.strokeWidth = 12f
        c.drawArc(oval, startAngle, sweepAngle, false, p)

        p.color = Color.rgb(125, 143, 151)
        p.strokeWidth = 4f
        c.drawArc(oval, startAngle, sweepAngle, false, p)

        p.color = Color.rgb(20, 29, 35)
        p.strokeWidth = 2f
        c.drawArc(oval, startAngle, sweepAngle, false, p)

        p.color = Color.rgb(85, 105, 114)
        p.strokeWidth = 1.2f
        c.drawArc(
            oval,
            startAngle + 2f,
            sweepAngle - 4f,
            false,
            p
        )

        p.style = Paint.Style.FILL
        p.strokeCap = Paint.Cap.BUTT
    }

    private fun drawTicks(
        c: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        startDegree: Int,
        endDegree: Int,
        step: Int
    ) {
        var degree = startDegree

        while (degree >= endDegree) {

            val a = Math.toRadians(-degree.toDouble())

            val outerR = r - 22f
            val major = degree % 30 == 0
            val innerR = if (major) r - 43f else r - 32f

            val x1 = cx + cos(a).toFloat() * outerR
            val y1 = cy + sin(a).toFloat() * outerR

            val x2 = cx + cos(a).toFloat() * innerR
            val y2 = cy + sin(a).toFloat() * innerR

            p.style = Paint.Style.STROKE
            p.color = if (major) white else mute
            p.strokeWidth = if (major) 2.7f else 1.4f

            c.drawLine(x1, y1, x2, y2, p)

            if (major) {

                val labelR = r - 62f

                val tx = cx + cos(a).toFloat() * labelR
                val ty = cy + sin(a).toFloat() * labelR

                p.style = Paint.Style.FILL
                p.color = white
                p.textSize = 15f
                p.typeface = Typeface.create(
                    "sans-serif",
                    Typeface.BOLD
                )
                p.textAlign = Paint.Align.CENTER

                val label =
                    if (degree > 0) "+$degree" else "$degree"

                c.drawText(label, tx, ty + 5f, p)
            }

            degree -= step
        }

        p.style = Paint.Style.FILL
    }

    // مقياس نشانگر سمت چپ: صفر در بالا، مقادير مثبت در راست و منفي در چپ.
    // از هر طرف در پايين، ۱۰ درجه بدون درجه‌بندي باقي مي‌ماند.
    private fun drawLeftArcTicks(c: Canvas, cx: Float, cy: Float, r: Float) {
        for (value in -170..170 step 10) {
            val angle = Math.toRadians((-90f + value).toDouble())
            val major = value % 30 == 0 || value == 0
            val outerR = r - 22f
            val innerR = if (major) r - 43f else r - 32f
            val x1 = cx + cos(angle).toFloat() * outerR
            val y1 = cy + sin(angle).toFloat() * outerR
            val x2 = cx + cos(angle).toFloat() * innerR
            val y2 = cy + sin(angle).toFloat() * innerR

            p.style = Paint.Style.STROKE
            p.color = if (major) white else mute
            p.strokeWidth = if (major) 2.7f else 1.4f
            c.drawLine(x1, y1, x2, y2, p)

            if (major) {
                val labelR = r - 62f
                val tx = cx + cos(angle).toFloat() * labelR
                val ty = cy + sin(angle).toFloat() * labelR
                p.style = Paint.Style.FILL
                p.color = white
                p.textSize = 15f
                p.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                p.textAlign = Paint.Align.CENTER
                val label = if (value > 0) "+$value" else value.toString()
                c.drawText(label, tx, ty + 5f, p)
            }
        }
        p.style = Paint.Style.FILL
    }

    private fun circularGauge(
        c: Canvas,
        cx: Float,
        cy: Float,
        r: Float
    ) {
        draw3DBezel(c, cx, cy, r, 0f, 360f)

        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx - 48f, cy - 58f, r + 15f,
            intArrayOf(
                Color.rgb(54, 70, 79),
                Color.rgb(24, 36, 44),
                Color.rgb(8, 15, 20)
            ),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r - 17f, p)
        p.shader = null

        drawLeftArcTicks(c, cx, cy, r)

        // Zero is at the top; positive values turn right and negative values left.
        val needleDegree = circularValue.coerceIn(-180f, 180f)
        val angle = Math.toRadians((-90f + needleDegree).toDouble())
        val needleLength = r - 70f

        val nx = cx + cos(angle).toFloat() * needleLength
        val ny = cy + sin(angle).toFloat() * needleLength

        p.style = Paint.Style.STROKE
        p.strokeWidth = 5f
        p.strokeCap = Paint.Cap.ROUND
        p.color = teal

        c.drawLine(cx, cy, nx, ny, p)

        p.style = Paint.Style.FILL
        p.color = white
        c.drawCircle(cx, cy, 10f, p)

        p.color = teal
        c.drawCircle(cx, cy, 5f, p)

        drawDigitalValue(
            c, cx, cy + 65f,
            circularValue, teal
        )
    }

    // Dark instrument face clipped to the 120-degree right-hand gauge sector.
    // This prevents the main background color from showing inside the arc.
    private fun drawRightArcFace(
        c: Canvas,
        cx: Float,
        cy: Float,
        r: Float
    ) {
        val faceRadius = r - 9f
        val oval = RectF(
            cx - faceRadius, cy - faceRadius,
            cx + faceRadius, cy + faceRadius
        )

        val face = Path().apply {
            moveTo(cx, cy)
            lineTo(cx, cy - faceRadius)
            arcTo(oval, -90f, 120f)
            close()
        }

        p.style = Paint.Style.FILL
        p.shader = RadialGradient(
            cx - 28f, cy - 35f, r,
            intArrayOf(
                Color.rgb(49, 64, 73),
                Color.rgb(24, 36, 44),
                Color.rgb(7, 14, 19)
            ),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawPath(face, p)
        p.shader = null

        // A restrained inner rim gives the sector a finished instrument-panel edge.
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.6f
        p.color = Color.rgb(74, 94, 105)
        c.drawArc(oval, -90f, 120f, false, p)
        p.style = Paint.Style.FILL
    }

    private fun drawRightArcTicks(c: Canvas, cx: Float, cy: Float, r: Float) {
        // Ten-degree clear gaps at both ends; visible scale runs from -50 to +50.
        for (value in -50..50 step 10) {
            val angle = Math.toRadians((-90f + value).toDouble())
            val outerR = r - 22f
            val innerR = r - 43f
            val x1 = cx + cos(angle).toFloat() * outerR
            val y1 = cy + sin(angle).toFloat() * outerR
            val x2 = cx + cos(angle).toFloat() * innerR
            val y2 = cy + sin(angle).toFloat() * innerR
            p.style = Paint.Style.STROKE
            p.color = white
            p.strokeWidth = 2.7f
            c.drawLine(x1, y1, x2, y2, p)

            val labelR = r - 62f
            val tx = cx + cos(angle).toFloat() * labelR
            val ty = cy + sin(angle).toFloat() * labelR
            p.style = Paint.Style.FILL
            p.color = white
            p.textSize = 15f
            p.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            p.textAlign = Paint.Align.CENTER
            val label = if (value > 0) "+$value" else value.toString()
            c.drawText(label, tx, ty + 5f, p)
        }
        p.style = Paint.Style.FILL
    }

    private fun rightArcGauge(
        c: Canvas,
        cx: Float,
        cy: Float,
        r: Float
    ) {
        draw3DBezel(c, cx, cy, r, -90f, 120f)

        drawTicks(c, cx, cy, r, 90, -30, 10)

        // رفتار قبلي نشانگر سمت راست بدون تغيير حفظ شده است.
        val needleDegree = arcValue.coerceIn(-30f, 90f)
        val angle = Math.toRadians(-needleDegree.toDouble())
        // Keep the pointer tip clearly inside the scale numbers.
        val needleLength = r - 92f

        val nx = cx + cos(angle).toFloat() * needleLength
        val ny = cy + sin(angle).toFloat() * needleLength

        p.style = Paint.Style.STROKE
        p.strokeWidth = 5f
        p.strokeCap = Paint.Cap.ROUND
        p.color = blue

        c.drawLine(cx, cy, nx, ny, p)

        p.style = Paint.Style.FILL
        p.color = white
        c.drawCircle(cx, cy, 10f, p)

        p.color = blue
        c.drawCircle(cx, cy, 5f, p)

        drawDigitalValue(
            c, cx, cy + 65f,
            arcValue, blue
        )
    }

    private fun drawDigitalValue(
        c: Canvas,
        cx: Float,
        cy: Float,
        value: Float,
        color: Int
    ) {
        p.style = Paint.Style.FILL
        p.color = dark

        c.drawRoundRect(
            cx - 42f, cy - 23f,
            cx + 42f, cy + 23f,
            7f, 7f, p
        )

        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f
        p.color = edge

        c.drawRoundRect(
            cx - 42f, cy - 23f,
            cx + 42f, cy + 23f,
            7f, 7f, p
        )

        p.style = Paint.Style.FILL
        p.color = color
        p.textSize = 24f
        p.typeface = Typeface.create(
            "sans-serif",
            Typeface.BOLD
        )
        p.textAlign = Paint.Align.CENTER

        c.drawText(value.toInt().toString(), cx, cy + 8f, p)
    }

    private fun drawLevelColumns(c: Canvas) {

        val top = 45f
        val bottom = 435f
        val barWidth = 48f

        val waterX = 665f
        val foamX = 765f

        drawLevelBar(
            c, waterX, top, bottom,
            barWidth, waterLevel, blue
        )

        drawLevelBar(
            c, foamX, top, bottom,
            barWidth, foamLevel, teal
        )

        val marks = listOf(
            1.00f to "FULL",
            0.75f to "3/4",
            0.50f to "1/2",
            0.25f to "1/4",
            0.00f to "EMPTY"
        )

        val centerX = (waterX + foamX) / 2f

        val gapLeft = waterX + barWidth / 2f + 2f
        val gapRight = foamX - barWidth / 2f - 2f

        for ((ratio, label) in marks) {

            val y = bottom - (bottom - top) * ratio

            val textHalfWidth = when (label) {
                "EMPTY" -> 20f
                "FULL" -> 16f
                else -> 13f
            }

            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.3f
            p.color = mute

            c.drawLine(
                gapLeft, y,
                centerX - textHalfWidth - 3f, y, p
            )

            c.drawLine(
                centerX + textHalfWidth + 3f, y,
                gapRight, y, p
            )

            p.style = Paint.Style.FILL
            p.color = pane

            c.drawRect(
                centerX - textHalfWidth - 2f,
                y - 10f,
                centerX + textHalfWidth + 2f,
                y + 10f,
                p
            )

            p.color = white
            p.textSize = 11f
            p.typeface = Typeface.create(
                "sans-serif",
                Typeface.BOLD
            )
            p.textAlign = Paint.Align.CENTER

            c.drawText(label, centerX, y + 4f, p)
        }

        p.style = Paint.Style.FILL
        p.color = blue
        p.textSize = 14f
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(
            "sans-serif",
            Typeface.BOLD
        )

        c.drawText("WATER", waterX, 24f, p)

        p.color = teal
        c.drawText("FOAM", foamX, 24f, p)

        p.color = white
        p.textSize = 15f

        c.drawText(
            "${waterLevel.toInt()}%",
            waterX, 463f, p
        )

        c.drawText(
            "${foamLevel.toInt()}%",
            foamX, 463f, p
        )
    }

    private fun drawLevelBar(
        c: Canvas,
        cx: Float,
        top: Float,
        bottom: Float,
        w: Float,
        level: Float,
        color: Int
    ) {
        val left = cx - w / 2f
        val right = cx + w / 2f

        p.style = Paint.Style.FILL
        p.color = dark

        c.drawRoundRect(
            left, top, right, bottom,
            6f, 6f, p
        )

        val fillTop =
            bottom - (bottom - top) * (level / 100f)

        p.color = color

        c.drawRoundRect(
            left + 3f,
            fillTop,
            right - 3f,
            bottom - 3f,
            4f, 4f, p
        )

        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f
        p.color = edge

        c.drawRoundRect(
            left, top, right, bottom,
            6f, 6f, p
        )

        p.style = Paint.Style.FILL
    }
}
