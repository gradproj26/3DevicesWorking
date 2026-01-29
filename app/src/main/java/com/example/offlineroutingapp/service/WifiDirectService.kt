package com.example.offlineroutingapp.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.offlineroutingapp.MainActivity
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class WifiDirectService : Service() {

    private val binder = LocalBinder()
    private var serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    var serverSocket: ServerSocket? = null
    var clientSocket: Socket? = null
    var isConnected = false
    var currentChatId: String? = null

    /**
     * القديم (للتوافق)
     */
    var onMessageReceived: ((String, Boolean, String?) -> Unit)? = null

    /**
     * الجديد: text, isImage, imageData, fromId, isRouted
     * NOTE: لازم نناديه بـ positional args فقط (بدون named args)
     */
    var onMessageReceivedWithFrom: ((String, Boolean, String?, String?, Boolean) -> Unit)? = null

    var onConnectionStatusChanged: ((Boolean) -> Unit)? = null
    var onDeliveryStatusChanged: ((String, Boolean) -> Unit)? = null
    var onSeenStatusChanged: ((String, Boolean) -> Unit)? = null
    var onProfileReceived: ((String, String, String) -> Unit)? = null

    var isChatActivityVisible = false
    var visibleChatId: String? = null

    // =========================
    // Relay / Routing additions
    // =========================
    private val myNodeId: String by lazy { getOrCreateNodeId() }
    fun getNodeId(): String = myNodeId

    // peerId -> Socket
    private val peerSockets = ConcurrentHashMap<String, Socket>()

    // routed msgId -> true
    private val seenRoutedMessages = ConcurrentHashMap<String, Boolean>()

    /**
     * ✅ Fix (1): منع تكرار العرض/التخزين
     * لو الـ UI مسجل callback القديم والجديد مع بعض، هتظهر مرتين.
     * هنا بنخلي الـ delivery للـ UI يحصل مرة واحدة:
     * - لو الجديد موجود -> نستخدمه
     * - غير كده -> نستخدم القديم
     */
    private fun deliverToAppOnce(
        text: String,
        isImage: Boolean,
        imageData: String?,
        fromId: String?,
        isRouted: Boolean
    ) {
        if (onMessageReceivedWithFrom != null) {
            onMessageReceivedWithFrom?.invoke(text, isImage, imageData, fromId, isRouted)
        } else {
            // fallback للقديم (بدون fromId/isRouted)
            onMessageReceived?.invoke(text, isImage, imageData)
        }
    }

    /**
     * ✅ Fix (2): Store & Forward بدون ما تظهر عند الوسيط (B)
     * نخزن الرسائل اللي مش ليا في pending، ونعمل flush لما peer جديد يتصل.
     * (الرسائل مش هتظهر عند B لأننا مش هننادي deliverToAppOnce إلا لو dst==myNodeId)
     */
    private data class PendingRoutedText(
        val msgId: String,
        val srcId: String,
        val dstId: String,
        val ttl: Int,
        val text: String
    )

    // dstId -> list of pending packets
    private val pendingByDst = ConcurrentHashMap<String, MutableList<PendingRoutedText>>()

    private var relayServerSocket: ServerSocket? = null

    companion object {
        const val CHANNEL_ID = "WifiDirectServiceChannel"
        const val MESSAGE_CHANNEL_ID = "MessageNotificationChannel"
        const val NOTIFICATION_ID = 1

        const val SERVER_PORT = 8888
        const val RELAY_PORT = 8889

        private const val TAG = "WifiDirectService"
    }

    inner class LocalBinder : Binder() {
        fun getService(): WifiDirectService = this@WifiDirectService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForeground(NOTIFICATION_ID, createNotification("WiFi Direct Service Running"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "WiFi Direct Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Keeps WiFi Direct connection alive" }

            val messageChannel = NotificationChannel(
                MESSAGE_CHANNEL_ID,
                "Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "New message notifications"
                enableVibration(true)
            }

            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(messageChannel)
        }
    }

    private fun createNotification(contentText: String): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Offline Chat")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun showMessageNotification(messageText: String, chatId: String?) {
        if (isChatActivityVisible && visibleChatId == chatId) {
            android.util.Log.d(TAG, "Chat is visible, skipping notification")
            return
        }

        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("OPEN_CHAT_ID", chatId)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, MESSAGE_CHANNEL_ID)
            .setContentTitle("New Message")
            .setContentText(messageText)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(System.currentTimeMillis().toInt(), notification)
    }

    fun updateNotification(text: String) {
        val notification = createNotification(text)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
    }

    // =========================
    // Direct server/client
    // =========================

    fun startServer() {
        serviceScope.launch {
            try {
                serverSocket = ServerSocket(SERVER_PORT)
                android.util.Log.d(TAG, "Server started on port $SERVER_PORT")
                updateNotification("Waiting for connection...")

                val socket = serverSocket?.accept()
                clientSocket = socket
                isConnected = true

                android.util.Log.d(TAG, "Client connected!")

                withContext(Dispatchers.Main) {
                    onConnectionStatusChanged?.invoke(true)
                    updateNotification("Connected - Chat active")
                }

                listenForMessages(socket!!)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Server error: ${e.message}")
                withContext(Dispatchers.Main) { updateNotification("Connection failed") }
            }
        }
    }

    fun connectToServer(hostAddress: String) {
        serviceScope.launch {
            try {
                android.util.Log.d(TAG, "Attempting to connect to $hostAddress:$SERVER_PORT")
                val socket = Socket(hostAddress, SERVER_PORT)
                clientSocket = socket
                isConnected = true

                android.util.Log.d(TAG, "Connected to server!")

                withContext(Dispatchers.Main) {
                    onConnectionStatusChanged?.invoke(true)
                    updateNotification("Connected - Chat active")
                }

                listenForMessages(socket)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Client connection error: ${e.message}")
                withContext(Dispatchers.Main) {
                    updateNotification("Connection failed: ${e.message}")
                }
            }
        }
    }

    private fun listenForMessages(socket: Socket) {
        serviceScope.launch {
            try {
                val dataInputStream = DataInputStream(socket.getInputStream())
                while (isConnected && !socket.isClosed) {
                    try {
                        val messageType = dataInputStream.readUTF()
                        android.util.Log.d(TAG, "Received message type: $messageType")

                        when (messageType) {
                            "TEXT" -> {
                                val textMessage = dataInputStream.readUTF()
                                android.util.Log.d(TAG, "Received text: $textMessage")

                                showMessageNotification(textMessage, currentChatId)

                                withContext(Dispatchers.Main) {
                                    deliverToAppOnce(
                                        textMessage,
                                        false,
                                        null,
                                        currentChatId, // fromId (direct)
                                        false          // isRouted
                                    )
                                }

                                sendDeliveryReceipt("msg_${System.currentTimeMillis()}")
                            }

                            "IMAGE" -> {
                                val imageSize = dataInputStream.readInt()
                                val imageBytes = ByteArray(imageSize)
                                dataInputStream.readFully(imageBytes)

                                val base64Image = android.util.Base64.encodeToString(
                                    imageBytes,
                                    android.util.Base64.NO_WRAP
                                )

                                showMessageNotification("📷 Image", currentChatId)

                                withContext(Dispatchers.Main) {
                                    deliverToAppOnce(
                                        "",
                                        true,
                                        base64Image,
                                        currentChatId, // fromId (direct)
                                        false          // isRouted
                                    )
                                }

                                sendDeliveryReceipt("img_${System.currentTimeMillis()}")
                            }

                            "DELIVERY_RECEIPT" -> {
                                val messageId = dataInputStream.readUTF()
                                android.util.Log.d(TAG, "Message delivered: $messageId")
                                withContext(Dispatchers.Main) {
                                    onDeliveryStatusChanged?.invoke(messageId, true)
                                }
                            }

                            "SEEN_RECEIPT" -> {
                                val messageId = dataInputStream.readUTF()
                                android.util.Log.d(TAG, "Message seen: $messageId")
                                withContext(Dispatchers.Main) {
                                    onSeenStatusChanged?.invoke(messageId, true)
                                }
                            }

                            "PROFILE_INFO" -> {
                                val userId = dataInputStream.readUTF()
                                val displayName = dataInputStream.readUTF()
                                val photoBase64 = dataInputStream.readUTF()

                                android.util.Log.d(TAG, "Received profile (direct): $userId, $displayName")

                                withContext(Dispatchers.Main) {
                                    onProfileReceived?.invoke(userId, displayName, photoBase64)
                                }
                            }

                            else -> {
                                android.util.Log.w(TAG, "Unknown message type on direct channel: $messageType")
                            }
                        }
                    } catch (e: Exception) {
                        if (isConnected) android.util.Log.e(TAG, "Error reading message: ${e.message}")
                        break
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error in message listener: ${e.message}")
            } finally {
                isConnected = false
                withContext(Dispatchers.Main) {
                    onConnectionStatusChanged?.invoke(false)
                    updateNotification("Disconnected")
                }
            }
        }
    }

    fun sendMessage(text: String) {
        serviceScope.launch {
            try {
                if (clientSocket != null && isConnected) {
                    android.util.Log.d(TAG, "Sending text message: $text")
                    val out = DataOutputStream(clientSocket!!.getOutputStream())
                    out.writeUTF("TEXT")
                    out.writeUTF(text)
                    out.flush()
                    android.util.Log.d(TAG, "Message sent successfully")
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending message: ${e.message}")
                isConnected = false
                withContext(Dispatchers.Main) { onConnectionStatusChanged?.invoke(false) }
            }
        }
    }

    fun sendImage(imageBytes: ByteArray) {
        serviceScope.launch {
            try {
                if (clientSocket != null && isConnected) {
                    android.util.Log.d(TAG, "Sending image, size: ${imageBytes.size}")
                    val out = DataOutputStream(clientSocket!!.getOutputStream())
                    out.writeUTF("IMAGE")
                    out.writeInt(imageBytes.size)
                    out.write(imageBytes)
                    out.flush()
                    android.util.Log.d(TAG, "Image sent successfully")
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending image: ${e.message}")
                isConnected = false
                withContext(Dispatchers.Main) { onConnectionStatusChanged?.invoke(false) }
            }
        }
    }

    fun sendDeliveryReceipt(messageId: String) {
        serviceScope.launch {
            try {
                if (clientSocket != null && isConnected) {
                    val out = DataOutputStream(clientSocket!!.getOutputStream())
                    out.writeUTF("DELIVERY_RECEIPT")
                    out.writeUTF(messageId)
                    out.flush()
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending delivery receipt: ${e.message}")
            }
        }
    }

    fun sendSeenReceipt(messageId: String) {
        serviceScope.launch {
            try {
                if (clientSocket != null && isConnected) {
                    val out = DataOutputStream(clientSocket!!.getOutputStream())
                    out.writeUTF("SEEN_RECEIPT")
                    out.writeUTF(messageId)
                    out.flush()
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending seen receipt: ${e.message}")
            }
        }
    }

    /**
     * sendProfileInfo هيبعت على:
     * - direct socket (8888) لو موجود
     * - وكل relay peers (8889) لو متصلين
     */
    fun sendProfileInfo(userId: String, displayName: String, photoBase64: String?) {
        serviceScope.launch {
            val photo = photoBase64 ?: ""

            // 1) direct
            try {
                if (clientSocket != null && isConnected) {
                    val out = DataOutputStream(clientSocket!!.getOutputStream())
                    out.writeUTF("PROFILE_INFO")
                    out.writeUTF(userId)
                    out.writeUTF(displayName)
                    out.writeUTF(photo)
                    out.flush()
                    android.util.Log.d(TAG, "Profile info sent (direct)")
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending profile info (direct): ${e.message}")
            }

            // 2) relay broadcast
            try {
                broadcastProfileInfoToRelay(userId, displayName, photo)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Error sending profile info (relay): ${e.message}")
            }
        }
    }

    private fun broadcastProfileInfoToRelay(userId: String, displayName: String, photoBase64: String) {
        for ((peerId, sock) in peerSockets) {
            try {
                val out = DataOutputStream(sock.getOutputStream())
                out.writeUTF("PROFILE_INFO")
                out.writeUTF(userId)
                out.writeUTF(displayName)
                out.writeUTF(photoBase64)
                out.flush()
                android.util.Log.d(TAG, "Profile info sent (relay) to peer=$peerId")
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Profile relay send failed to $peerId: ${e.message}")
            }
        }
    }

    private fun forwardProfileInfoToOtherPeers(
        fromPeerId: String,
        userId: String,
        displayName: String,
        photoBase64: String
    ) {
        for ((peerId, sock) in peerSockets) {
            if (peerId == fromPeerId) continue
            try {
                val out = DataOutputStream(sock.getOutputStream())
                out.writeUTF("PROFILE_INFO")
                out.writeUTF(userId)
                out.writeUTF(displayName)
                out.writeUTF(photoBase64)
                out.flush()
                android.util.Log.d(TAG, "Forwarded PROFILE_INFO to peer=$peerId")
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Forward PROFILE_INFO failed to $peerId: ${e.message}")
            }
        }
    }

    // ==========================================================
    // Relay / Routing
    // ==========================================================

    private fun getOrCreateNodeId(): String {
        val prefs = getSharedPreferences("routing_prefs", Context.MODE_PRIVATE)
        val existing = prefs.getString("node_id", null)
        if (!existing.isNullOrBlank()) return existing

        val newId = UUID.randomUUID().toString()
        prefs.edit().putString("node_id", newId).apply()
        return newId
    }

    fun startRelayServer() {
        serviceScope.launch {
            try {
                relayServerSocket = ServerSocket(RELAY_PORT)
                android.util.Log.d(TAG, "Relay server started on port $RELAY_PORT")

                withContext(Dispatchers.Main) { updateNotification("Relay: waiting for peers...") }

                while (true) {
                    val socket = relayServerSocket?.accept() ?: break
                    android.util.Log.d(TAG, "Relay: peer connected from ${socket.inetAddress.hostAddress}")
                    handleNewPeerSocket(socket)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Relay server error: ${e.message}")
                withContext(Dispatchers.Main) { updateNotification("Relay server failed") }
            }
        }
    }

    fun connectToRelayPeer(hostAddress: String) {
        serviceScope.launch {
            try {
                android.util.Log.d(TAG, "Relay: connecting to $hostAddress:$RELAY_PORT")
                val socket = Socket(hostAddress, RELAY_PORT)

                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                // Send HELLO
                output.writeUTF("HELLO")
                output.writeUTF(myNodeId)
                output.flush()

                // Receive HELLO back
                val type = input.readUTF()
                if (type != "HELLO") {
                    android.util.Log.e(TAG, "Relay: expected HELLO back, got $type")
                    socket.close()
                    return@launch
                }
                val peerId = input.readUTF()

                peerSockets[peerId] = socket
                isConnected = true

                withContext(Dispatchers.Main) {
                    onConnectionStatusChanged?.invoke(true)
                    updateNotification("Relay: connected peers=${peerSockets.size}")
                }

                // ✅ Flush pending (Store & Forward)
                flushPendingToNewPeer(socket)

                listenForMessagesFromPeer(peerId, socket)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Relay: connect error: ${e.message}")
                withContext(Dispatchers.Main) {
                    updateNotification("Relay connect failed: ${e.message}")
                }
            }
        }
    }

    private fun handleNewPeerSocket(socket: Socket) {
        serviceScope.launch {
            try {
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())

                val firstType = input.readUTF()
                if (firstType != "HELLO") {
                    android.util.Log.e(TAG, "Relay: expected HELLO, got $firstType")
                    socket.close()
                    return@launch
                }
                val peerId = input.readUTF()

                peerSockets[peerId] = socket
                isConnected = true

                // Reply HELLO
                output.writeUTF("HELLO")
                output.writeUTF(myNodeId)
                output.flush()

                withContext(Dispatchers.Main) {
                    onConnectionStatusChanged?.invoke(true)
                    updateNotification("Relay: connected peers=${peerSockets.size}")
                }

                // ✅ Flush pending (Store & Forward)
                flushPendingToNewPeer(socket)

                listenForMessagesFromPeer(peerId, socket)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Relay: handleNewPeerSocket error: ${e.message}")
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    /**
     * Store & Forward: لما peer جديد يتصل، ابعتله pending messages
     * (الـ dedup msgId عند المستقبل هيمنع التكرار)
     */
    private fun flushPendingToNewPeer(socket: Socket) {
        try {
            val allPending = pendingByDst.values.flatten()
            if (allPending.isEmpty()) return

            for (p in allPending) {
                // resend with same msgId/src/dst and ttl (or min ttl)
                sendRoutedTextToSocket(socket, p.msgId, p.srcId, p.dstId, p.ttl, p.text)
            }
            android.util.Log.d(TAG, "Relay: flushed pending=${allPending.size} to new peer")
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Relay: flushPendingToNewPeer error: ${e.message}")
        }
    }

    private fun listenForMessagesFromPeer(fromPeerId: String, socket: Socket) {
        serviceScope.launch {
            try {
                val dataInputStream = DataInputStream(socket.getInputStream())

                while (!socket.isClosed) {
                    val messageType = dataInputStream.readUTF()
                    android.util.Log.d(TAG, "Relay: from=$fromPeerId type=$messageType")

                    when (messageType) {
                        "HELLO" -> {
                            // consume nodeId
                            dataInputStream.readUTF()
                        }

                        "ROUTED_TEXT" -> {
                            val msgId = dataInputStream.readUTF()
                            val srcId = dataInputStream.readUTF()
                            val dstId = dataInputStream.readUTF()
                            val ttl = dataInputStream.readInt()
                            val text = dataInputStream.readUTF()

                            handleRoutedText(fromPeerId, msgId, srcId, dstId, ttl, text)
                        }

                        "PROFILE_INFO" -> {
                            val userId = dataInputStream.readUTF()
                            val displayName = dataInputStream.readUTF()
                            val photoBase64 = dataInputStream.readUTF()

                            android.util.Log.d(TAG, "Received profile (relay): $userId, $displayName")

                            withContext(Dispatchers.Main) {
                                onProfileReceived?.invoke(userId, displayName, photoBase64)
                            }

                            // forward لباقي الأجهزة
                            forwardProfileInfoToOtherPeers(
                                fromPeerId = fromPeerId,
                                userId = userId,
                                displayName = displayName,
                                photoBase64 = photoBase64
                            )
                        }

                        // compatibility only (مش أساسي للـ routed)
                        "TEXT" -> {
                            val textMessage = dataInputStream.readUTF()
                            showMessageNotification(textMessage, currentChatId)
                            withContext(Dispatchers.Main) {
                                deliverToAppOnce(textMessage, false, null, fromPeerId, false)
                            }
                        }

                        else -> {
                            android.util.Log.w(TAG, "Relay: unknown type=$messageType from=$fromPeerId")
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Relay: listener error from=$fromPeerId ${e.message}")
            } finally {
                peerSockets.remove(fromPeerId)
                try { socket.close() } catch (_: Exception) {}

                withContext(Dispatchers.Main) {
                    updateNotification("Relay: connected peers=${peerSockets.size}")
                    if (peerSockets.isEmpty()) onConnectionStatusChanged?.invoke(false)
                }
            }
        }
    }

    private suspend fun handleRoutedText(
        fromPeerId: String,
        msgId: String,
        srcId: String,
        dstId: String,
        ttl: Int,
        text: String
    ) {
        // Dedup
        if (seenRoutedMessages.putIfAbsent(msgId, true) != null) {
            android.util.Log.d(TAG, "Relay: drop duplicate msgId=$msgId")
            return
        }

        // ✅ لو الرسالة ليا: اعرضها مرة واحدة + notification على شات srcId
        if (dstId == myNodeId) {
            showMessageNotification(text, srcId)

            withContext(Dispatchers.Main) {
                deliverToAppOnce(
                    text,
                    false,
                    null,
                    srcId, // fromId الحقيقي
                    true   // isRouted
                )
            }
            return
        }

        // ✅ لو مش ليا: Store فقط (من غير UI) + forward لو ttl يسمح
        val newTtl = ttl - 1
        if (newTtl <= 0) {
            android.util.Log.d(TAG, "Relay: drop ttl=0 msgId=$msgId")
            return
        }

        // Store (عشان سيناريو A->B->C لو C لسه مش متصل)
        pendingByDst.compute(dstId) { _, list ->
            val l = list ?: mutableListOf()
            l.add(PendingRoutedText(msgId, srcId, dstId, newTtl, text))
            l
        }

        // Forward (Flood) to all peers except sender
        for ((peerId, peerSocket) in peerSockets) {
            if (peerId == fromPeerId) continue
            sendRoutedTextToSocket(peerSocket, msgId, srcId, dstId, newTtl, text)
        }
    }

    fun sendRoutedText(dstNodeId: String, text: String, ttl: Int = 8) {
        serviceScope.launch {
            val msgId = "r_${myNodeId}_${System.currentTimeMillis()}"
            seenRoutedMessages[msgId] = true

            // كمان نحطها pending عندي (لو الشبكة متقطعة وبعدين يظهر مسار)
            pendingByDst.compute(dstNodeId) { _, list ->
                val l = list ?: mutableListOf()
                l.add(PendingRoutedText(msgId, myNodeId, dstNodeId, ttl, text))
                l
            }

            for ((_, sock) in peerSockets) {
                sendRoutedTextToSocket(sock, msgId, myNodeId, dstNodeId, ttl, text)
            }
        }
    }

    private fun sendRoutedTextToSocket(
        socket: Socket,
        msgId: String,
        srcId: String,
        dstId: String,
        ttl: Int,
        text: String
    ) {
        try {
            val out = DataOutputStream(socket.getOutputStream())
            out.writeUTF("ROUTED_TEXT")
            out.writeUTF(msgId)
            out.writeUTF(srcId)
            out.writeUTF(dstId)
            out.writeInt(ttl)
            out.writeUTF(text)
            out.flush()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Relay: sendRoutedTextToSocket error: ${e.message}")
        }
    }

    fun closeConnections() {
        isConnected = false
        try {
            clientSocket?.close()
            serverSocket?.close()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error closing connections: ${e.message}")
        }
        clientSocket = null
        serverSocket = null

        try {
            relayServerSocket?.close()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error closing relay server: ${e.message}")
        }
        relayServerSocket = null

        for ((_, sock) in peerSockets) {
            try { sock.close() } catch (_: Exception) {}
        }
        peerSockets.clear()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeConnections()
        serviceScope.cancel()
    }
}
