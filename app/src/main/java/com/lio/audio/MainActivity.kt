package com.audio.lio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.firebase.messaging.FirebaseMessaging

class MainActivity : Activity() {
    private val pageBackground = Color.rgb(12, 16, 24)
    private val panelBackground = Color.rgb(25, 32, 44)
    private val primaryText = Color.rgb(245, 247, 250)
    private val secondaryText = Color.rgb(164, 176, 194)

    private lateinit var statusText: TextView
    private lateinit var roomCodeText: TextView
    private lateinit var roomCodeInput: EditText
    private lateinit var createButton: Button
    private lateinit var joinButton: Button
    private lateinit var pairingCodeInput: EditText
    private lateinit var pairingStatusText: TextView

    private var pendingAction: (() -> Unit)? = null

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioCallService.BROADCAST_EVENT) return
            statusText.text = intent.getStringExtra(AudioCallService.EXTRA_STATUS).orEmpty()
            val code = intent.getStringExtra(AudioCallService.EXTRA_CODE).orEmpty()
            if (code.isNotBlank()) roomCodeText.text = code
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = pageBackground
        window.navigationBarColor = pageBackground

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(26), dp(22), dp(24))
            setBackgroundColor(pageBackground)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }

        root.addView(label("LIO-AUDIO", 28f, primaryText, true))
        root.addView(label("Kết nối âm thanh riêng tư qua Internet", 14f, secondaryText, false).withTop(6))

        root.addView(label("GHÉP ĐÔI HAI ĐIỆN THOẠI", 12f, secondaryText, true).withTop(22))
        pairingCodeInput = EditText(this).apply {
            hint = "Mã ghép đôi 96 ký tự"
            textSize = 12f
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            setSingleLine(true)
            setSelectAllOnFocus(true)
            setBackgroundColor(panelBackground)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        root.addView(pairingCodeInput.withTop(8))

        val pairingButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val createOrCopyPairingButton = Button(this).apply {
            text = "Tạo / sao chép mã"
            setOnClickListener {
                val code = DevicePairingClient.currentPairingCode(this@MainActivity)
                    ?: runCatching { DevicePairingClient.createPairingCode(this@MainActivity) }.getOrNull()
                if (code == null) {
                    pairingStatusText.text = "Không tạo được mã bảo mật trên thiết bị này."
                } else {
                    pairingCodeInput.setText(code)
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("LIO-AUDIO pairing code", code))
                    pairingStatusText.text = "Đã sao chép mã. Nhập mã này trên điện thoại thứ hai."
                    registerCurrentDevice()
                }
            }
        }
        pairingButtons.addView(
            createOrCopyPairingButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val savePairingButton = Button(this).apply {
            text = "Lưu mã"
            setOnClickListener {
                val imported = DevicePairingClient.importPairingCode(
                    this@MainActivity,
                    pairingCodeInput.text.toString(),
                )
                if (!imported) {
                    pairingStatusText.text = "Mã ghép đôi không hợp lệ. Hãy dán đầy đủ mã từ điện thoại thứ nhất."
                } else {
                    pairingStatusText.text = "Đã lưu mã an toàn. Đang đăng ký điện thoại này…"
                    registerCurrentDevice()
                }
            }
        }
        pairingButtons.addView(
            savePairingButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(pairingButtons.withTop(4))

        val pairingManagementButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val managePairingButton = Button(this).apply {
            text = "Thiết bị đã ghép"
            setOnClickListener { showPairedDevices() }
        }
        pairingManagementButtons.addView(
            managePairingButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val rotatePairingButton = Button(this).apply {
            text = "Đổi mã ghép đôi"
            setOnClickListener { confirmPairingCodeRotation() }
        }
        pairingManagementButtons.addView(
            rotatePairingButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(pairingManagementButtons.withTop(4))

        pairingStatusText = label(
            "Tạo mã trên điện thoại thứ nhất, sau đó nhập mã đó trên điện thoại thứ hai. Mỗi mã chỉ ghép tối đa 2 thiết bị.",
            12f,
            secondaryText,
            false,
        ).withTop(4)
        root.addView(pairingStatusText)

        val statusPanel = panel().apply {
            addView(label("TRẠNG THÁI", 11f, secondaryText, true))
            statusText = label("Chưa kết nối", 18f, primaryText, true)
            addView(statusText.withTop(8))
            addView(label(
                "Âm thanh được truyền trực tiếp P2P khi mạng cho phép. Máy chủ chỉ chuyển tín hiệu bắt tay.",
                12f,
                secondaryText,
                false
            ).withTop(8))
        }.withTop(24)
        root.addView(statusPanel)

        root.addView(label("THIẾT BỊ CHỦ", 12f, secondaryText, true).withTop(24))
        createButton = Button(this).apply {
            text = "Tạo mã kết nối"
            setOnClickListener { runWithMicrophonePermission { startAudioService(AudioCallService.ACTION_CREATE) } }
        }.withTop(8)
        root.addView(createButton)

        root.addView(label("Mã ghép nối", 12f, secondaryText, true).withTop(16))
        roomCodeText = label("Mã sẽ xuất hiện tại đây", 13f, primaryText, false)
        roomCodeText.setTextIsSelectable(true)
        root.addView(roomCodeText.withTop(6))

        val copyButton = Button(this).apply {
            text = "Sao chép mã"
            setOnClickListener {
                val code = roomCodeText.text.toString()
                if (code.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("LIO-AUDIO room code", code))
                    statusText.text = "Đã sao chép mã ghép nối."
                }
            }
        }.withTop(6)
        root.addView(copyButton)

        root.addView(label("THIẾT BỊ THAM GIA", 12f, secondaryText, true).withTop(24))
        roomCodeInput = EditText(this).apply {
            hint = "Dán mã ghép nối 64 ký tự"
            textSize = 13f
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            setSingleLine(true)
            setSelectAllOnFocus(true)
            setBackgroundColor(panelBackground)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }.withTop(8) as EditText
        root.addView(roomCodeInput)

        joinButton = Button(this).apply {
            text = "Kết nối vào mã"
            setOnClickListener {
                val code = roomCodeInput.text.toString().trim().lowercase()
                if (!code.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
                    statusText.text = "Mã ghép nối chưa đúng. Hãy dán đầy đủ 64 ký tự."
                } else {
                    runWithMicrophonePermission {
                        startAudioService(AudioCallService.ACTION_JOIN, code)
                    }
                }
            }
        }.withTop(8)
        root.addView(joinButton)

        val stopButton = Button(this).apply {
            text = "Ngắt kết nối"
            setOnClickListener {
                startService(Intent(this@MainActivity, AudioCallService::class.java).setAction(AudioCallService.ACTION_STOP))
            }
        }.withTop(20)
        root.addView(stopButton)

        val callControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val muteButton = Button(this).apply {
            text = "Tắt / bật micro"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, AudioCallService::class.java)
                        .setAction(AudioCallService.ACTION_TOGGLE_MIC)
                )
            }
        }
        callControls.addView(
            muteButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val speakerButton = Button(this).apply {
            text = "Loa / tai nghe"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, AudioCallService::class.java)
                        .setAction(AudioCallService.ACTION_TOGGLE_SPEAKER)
                )
            }
        }
        callControls.addView(
            speakerButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        root.addView(callControls.withTop(8))

        val retryIceButton = Button(this).apply {
            text = "Thử khôi phục kết nối"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, AudioCallService::class.java)
                        .setAction(AudioCallService.ACTION_RESTART_ICE)
                )
            }
        }.withTop(4)
        root.addView(retryIceButton)

        root.addView(label(
            "Hiện tại ứng dụng truyền âm thanh micro qua WebRTC P2P. Lời mời FCM cần cấu hình bí mật máy chủ; TURN dự phòng chưa được thiết lập nên một số mạng NAT hoặc tường lửa có thể không kết nối được.",
            12f,
            secondaryText,
            false
        ).withTop(18))

        setContentView(scroll)
        restoreState()
        captureFcmToken()
        requestNotificationPermission()
        handleIncomingCallIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingCallIntent(intent)
    }

    private fun handleIncomingCallIntent(intent: Intent?) {
        val code = intent?.getStringExtra(SignalingConfig.EXTRA_PENDING_ROOM_CODE).orEmpty()
        if (code.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
            roomCodeInput.setText(code)
            statusText.text = "Có lời mời kết nối âm thanh. Kiểm tra mã rồi nhấn Kết nối vào mã."
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(AudioCallService.BROADCAST_EVENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(eventReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(eventReceiver, filter)
        }
    }

    override fun onStop() {
        runCatching { unregisterReceiver(eventReceiver) }
        super.onStop()
    }

    private fun captureFcmToken() {
        registerCurrentDevice()
    }

    private fun registerCurrentDevice() {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                getSharedPreferences("lio_audio_state", MODE_PRIVATE)
                    .edit()
                    .putString("fcm_token", token)
                    .apply()
                DevicePairingClient.registerDevice(this, token) { message ->
                    runOnUiThread {
                        if (::pairingStatusText.isInitialized) pairingStatusText.text = message
                    }
                }
            }
            .addOnFailureListener {
                pairingStatusText.text = "Chưa lấy được token thông báo. Hãy kiểm tra kết nối Firebase."
            }
    }

    private fun showPairedDevices() {
        pairingStatusText.text = "Đang tải danh sách thiết bị đã ghép đôi…"
        DevicePairingClient.listDevices(this) { devices, error ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (devices == null) {
                    pairingStatusText.text = error ?: "Không tải được danh sách thiết bị."
                    return@runOnUiThread
                }
                if (devices.isEmpty()) {
                    pairingStatusText.text = "Chưa có thiết bị nào được đăng ký."
                    AlertDialog.Builder(this)
                        .setTitle("Thiết bị đã ghép")
                        .setMessage("Chưa có điện thoại nào được đăng ký với mã ghép đôi hiện tại.")
                        .setPositiveButton("Đóng", null)
                        .show()
                    return@runOnUiThread
                }

                val currentDeviceId = DevicePairingClient.currentDeviceId(this)
                val labels = devices.map { device ->
                    device.label + if (device.deviceId == currentDeviceId) " (điện thoại này)" else ""
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Thiết bị đã ghép (${devices.size}/2)")
                    .setItems(labels) { _, index ->
                        val selected = devices[index]
                        val isCurrentDevice = selected.deviceId == currentDeviceId
                        AlertDialog.Builder(this)
                            .setTitle("Thu hồi thiết bị?")
                            .setMessage(
                                if (isCurrentDevice)
                                    "Điện thoại này sẽ bị xóa khỏi nhóm ghép đôi và mã lưu trên máy sẽ bị xóa."
                                else
                                    "Điện thoại ${selected.label} sẽ không thể tiếp tục nhận lời mời từ nhóm này."
                            )
                            .setNegativeButton("Hủy", null)
                            .setPositiveButton("Thu hồi") { _, _ ->
                                pairingStatusText.text = "Đang thu hồi thiết bị…"
                                DevicePairingClient.removeDevice(this, selected.deviceId) { success, message ->
                                    runOnUiThread {
                                        if (success && isCurrentDevice) {
                                            DevicePairingClient.clearLocalPairing(this)
                                            pairingCodeInput.setText("")
                                            pairingStatusText.text = "Đã rời nhóm ghép đôi trên điện thoại này."
                                        } else {
                                            pairingStatusText.text = message
                                        }
                                    }
                                }
                            }
                            .show()
                    }
                    .setPositiveButton("Đóng", null)
                    .show()
            }
        }
    }

    private fun confirmPairingCodeRotation() {
        AlertDialog.Builder(this)
            .setTitle("Đổi mã ghép đôi?")
            .setMessage(
                "Mã hiện tại sẽ bị thu hồi trên máy chủ. Điện thoại còn lại phải nhập mã mới để tiếp tục nhận lời mời."
            )
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Đổi mã") { _, _ ->
                pairingStatusText.text = "Đang thu hồi mã cũ…"
                FirebaseMessaging.getInstance().token
                    .addOnSuccessListener { token ->
                        DevicePairingClient.rotatePairingCode(this, token) { newCode, message ->
                            runOnUiThread {
                                if (newCode != null) {
                                    pairingCodeInput.setText(newCode)
                                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(
                                        ClipData.newPlainText("LIO-AUDIO pairing code", newCode)
                                    )
                                    pairingStatusText.text = message + " Mã mới đã được sao chép."
                                } else {
                                    pairingStatusText.text = message
                                }
                            }
                        }
                    }
                    .addOnFailureListener {
                        pairingStatusText.text = "Không lấy được token FCM; mã cũ vẫn được giữ."
                    }
            }
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7002)
        }
    }

    private fun restoreState() {
        val prefs = getSharedPreferences("lio_audio_state", MODE_PRIVATE)
        statusText.text = prefs.getString("status", "Chưa kết nối")
        val code = prefs.getString("room_code", "").orEmpty()
        if (code.isNotBlank()) roomCodeText.text = code
    }

    private fun runWithMicrophonePermission(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7001)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7001) {
            val action = pendingAction
            pendingAction = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                action?.invoke()
            } else {
                statusText.text = "Cần cấp quyền micro để truyền âm thanh."
            }
        } else if (requestCode == 7002 &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            statusText.text = "Thông báo đang bị tắt. Bạn có thể bật quyền này trong Cài đặt Android."
        }
    }

    private fun startAudioService(action: String, code: String? = null) {
        val intent = Intent(this, AudioCallService::class.java).setAction(action)
        if (code != null) intent.putExtra(AudioCallService.EXTRA_ROOM_CODE, code)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            statusText.text = "Đang khởi động dịch vụ âm thanh…"
        } catch (error: Exception) {
            statusText.text = "Không thể khởi động: ${error.message}"
        }
    }

    private fun panel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        setBackgroundColor(panelBackground)
    }

    private fun label(textValue: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = textValue
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.START
        }

    private fun <T : View> T.withTop(marginDp: Int): T {
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        params.topMargin = dp(marginDp)
        layoutParams = params
        return this
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
