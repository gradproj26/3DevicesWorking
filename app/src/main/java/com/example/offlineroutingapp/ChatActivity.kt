package com.example.offlineroutingapp

import android.content.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.offlineroutingapp.data.AppDatabase
import com.example.offlineroutingapp.data.entities.MessageEntity
import com.example.offlineroutingapp.service.WifiDirectService
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File

class ChatActivity : AppCompatActivity() {

    private lateinit var messagesRecyclerView: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var sendBtn: Button
    private lateinit var imageBtn: ImageButton
    private lateinit var backBtn: ImageButton
    private lateinit var chatUserName: TextView
    private lateinit var chatUserProfile: ImageView

    private lateinit var messageAdapter: MessageAdapter
    private val messages = mutableListOf<Message>()

    private val database by lazy { AppDatabase.getDatabase(this) }
    private var chatId: String? = null
    private var wifiService: WifiDirectService? = null
    private var serviceBound = false

    // =========================
    // Relay / Routing additions
    // =========================
    private var useRoutedMode: Boolean = false
    private var targetNodeId: String? = null

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { sendImage(it) }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as WifiDirectService.LocalBinder
            wifiService = binder.getService()
            serviceBound = true

            wifiService?.isChatActivityVisible = true
            wifiService?.visibleChatId = chatId

            /**
             * ✅ (1) direct callback (قديم)
             */
            wifiService?.onMessageReceived = { text, isImage, imageData ->
                handleReceivedMessage(text, isImage, imageData, fromId = null, isRouted = false)
            }

            /**
             * ✅ (2) routed callback (جديد) - مهم عشان نخزن الرسالة في شات اللي بعتها (srcNodeId)
             */
            wifiService?.onMessageReceivedWithFrom =
                { text, isImage, imageData, fromId, isRouted ->
                    handleReceivedMessage(text, isImage, imageData, fromId = fromId, isRouted = isRouted)
                }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            wifiService?.isChatActivityVisible = false
            wifiService?.visibleChatId = null
            wifiService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        chatId = intent.getStringExtra("CHAT_ID")
        val userName = intent.getStringExtra("USER_NAME") ?: "Unknown"
        val userPhoto = intent.getStringExtra("USER_PHOTO")

        /**
         * IMPORTANT FIX:
         * MainActivity بيبعت:
         * - USE_ROUTED_MODE
         * - DST_NODE_ID
         */
        useRoutedMode = intent.getBooleanExtra("USE_ROUTED_MODE", false)
        targetNodeId = intent.getStringExtra("DST_NODE_ID") // ✅

        initializeViews()
        setupUI(userName, userPhoto)
        setupRecyclerView()
        loadMessages()
        setupListeners()
        bindToService()
    }

    private fun bindToService() {
        val serviceIntent = Intent(this, WifiDirectService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun initializeViews() {
        messagesRecyclerView = findViewById(R.id.messagesRecyclerView)
        messageInput = findViewById(R.id.messageInput)
        sendBtn = findViewById(R.id.sendBtn)
        imageBtn = findViewById(R.id.imageBtn)
        backBtn = findViewById(R.id.backBtn)
        chatUserName = findViewById(R.id.chatUserName)
        chatUserProfile = findViewById(R.id.chatUserProfile)
    }

    private fun setupUI(userName: String, userPhoto: String?) {
        chatUserName.text = userName

        if (!userPhoto.isNullOrEmpty() && File(userPhoto).exists()) {
            val bitmap = BitmapFactory.decodeFile(userPhoto)
            chatUserProfile.setImageBitmap(bitmap)
        } else {
            chatUserProfile.setImageResource(android.R.drawable.ic_menu_camera)
        }

        if (useRoutedMode) {
            Toast.makeText(
                this,
                "Routed chat (dst=${targetNodeId ?: "?"})",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setupRecyclerView() {
        messageAdapter = MessageAdapter(messages)
        messagesRecyclerView.adapter = messageAdapter
        messagesRecyclerView.layoutManager = LinearLayoutManager(this)
    }

    private fun loadMessages() {
        chatId?.let { id ->
            lifecycleScope.launch {
                database.messageDao().getMessagesByChatId(id).collect { messageEntities ->
                    messages.clear()
                    messages.addAll(
                        messageEntities.map { entity ->
                            Message(
                                text = entity.text,
                                isSentByMe = entity.isSentByMe,
                                timestamp = entity.timestamp,
                                isImage = entity.isImage,
                                imageData = entity.imageData,
                                isDelivered = entity.isDelivered,
                                isSeen = entity.isSeen
                            )
                        }
                    )
                    messageAdapter.notifyDataSetChanged()
                    if (messages.isNotEmpty()) {
                        messagesRecyclerView.scrollToPosition(messages.size - 1)
                    }
                }

                database.chatDao().markChatAsRead(id)
            }
        }
    }

    private fun setupListeners() {
        backBtn.setOnClickListener { finish() }

        sendBtn.setOnClickListener { sendMessage() }

        imageBtn.setOnClickListener { imagePickerLauncher.launch("image/*") }

        // optional toggle
        sendBtn.setOnLongClickListener {
            useRoutedMode = !useRoutedMode
            Toast.makeText(
                this,
                if (useRoutedMode) "Routed mode ON" else "Routed mode OFF",
                Toast.LENGTH_SHORT
            ).show()
            true
        }
    }

    private fun sendMessage() {
        val messageText = messageInput.text.toString().trim()
        if (messageText.isEmpty()) return

        if (wifiService?.isConnected != true) {
            Toast.makeText(
                this,
                "Not connected. Go to Discover tab to connect.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val routed = useRoutedMode && !targetNodeId.isNullOrBlank()

        if (routed) {
            wifiService?.sendRoutedText(targetNodeId!!, messageText)
        } else {
            wifiService?.sendMessage(messageText)
        }

        // Save outgoing message to DB in the current opened chat
        chatId?.let { id ->
            lifecycleScope.launch {
                val message = MessageEntity(
                    chatId = id,
                    text = messageText,
                    isSentByMe = true
                )
                database.messageDao().insertMessage(message)

                val chat = database.chatDao().getChatById(id)
                chat?.let {
                    val updatedChat = it.copy(
                        lastMessage = messageText,
                        lastMessageTime = System.currentTimeMillis()
                    )
                    database.chatDao().updateChat(updatedChat)
                }
            }
        }

        messageInput.text.clear()
    }

    private fun sendImage(uri: Uri) {
        if (wifiService?.isConnected == true) {
            lifecycleScope.launch {
                try {
                    val inputStream = contentResolver.openInputStream(uri)
                    val bitmap = BitmapFactory.decodeStream(inputStream)
                    inputStream?.close()

                    val compressedBitmap = compressImage(bitmap)
                    val byteArrayOutputStream = ByteArrayOutputStream()
                    compressedBitmap.compress(Bitmap.CompressFormat.JPEG, 70, byteArrayOutputStream)
                    val imageBytes = byteArrayOutputStream.toByteArray()

                    // routed image not implemented yet
                    wifiService?.sendImage(imageBytes)

                    chatId?.let { id ->
                        val base64Image = android.util.Base64.encodeToString(
                            imageBytes,
                            android.util.Base64.NO_WRAP
                        )
                        val message = MessageEntity(
                            chatId = id,
                            text = "",
                            isSentByMe = true,
                            isImage = true,
                            imageData = base64Image
                        )
                        database.messageDao().insertMessage(message)

                        val chat = database.chatDao().getChatById(id)
                        chat?.let {
                            val updatedChat = it.copy(
                                lastMessage = "📷 Image",
                                lastMessageTime = System.currentTimeMillis()
                            )
                            database.chatDao().updateChat(updatedChat)
                        }
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@ChatActivity, "Failed to send image", Toast.LENGTH_SHORT).show()
                }
            }
        } else {
            Toast.makeText(this, "Not connected. Go to Discover tab to connect.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun compressImage(bitmap: Bitmap): Bitmap {
        val maxWidth = 800
        val maxHeight = 600
        val scaleFactor = minOf(maxWidth.toFloat() / bitmap.width, maxHeight.toFloat() / bitmap.height)
        return if (scaleFactor < 1.0f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scaleFactor).toInt(),
                (bitmap.height * scaleFactor).toInt(),
                true
            )
        } else bitmap
    }

    /**
     * ✅ أهم تعديل:
     * - لو الرسالة routed: هنخزنها على chatId = fromId (srcNodeId)
     * - لو direct: هنخزنها على chatId الحالي المفتوح
     * - لو الرسالة جاية لشات تاني غير المفتوح: هنخزنها برضه في DB (وهتظهر في Chats list)
     */
    private fun handleReceivedMessage(
        text: String,
        isImage: Boolean,
        imageData: String?,
        fromId: String?,
        isRouted: Boolean
    ) {
        val effectiveChatId = if (isRouted && !fromId.isNullOrBlank()) fromId else chatId
        if (effectiveChatId.isNullOrBlank()) return

        lifecycleScope.launch {
            val message = MessageEntity(
                chatId = effectiveChatId,
                text = text,
                isSentByMe = false,
                isImage = isImage,
                imageData = imageData
            )
            database.messageDao().insertMessage(message)

            // optional: update chat last message (لو عندك DAO methods موجودة)
            val chat = database.chatDao().getChatById(effectiveChatId)
            chat?.let {
                val updatedChat = it.copy(
                    lastMessage = if (isImage) "📷 Image" else text,
                    lastMessageTime = System.currentTimeMillis(),
                    unreadCount = if (effectiveChatId == chatId) it.unreadCount else it.unreadCount + 1
                )
                database.chatDao().updateChat(updatedChat)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        wifiService?.isChatActivityVisible = true
        wifiService?.visibleChatId = chatId
    }

    override fun onPause() {
        super.onPause()
        wifiService?.isChatActivityVisible = false
        wifiService?.visibleChatId = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (serviceBound) {
            wifiService?.isChatActivityVisible = false
            wifiService?.visibleChatId = null
            unbindService(serviceConnection)
            serviceBound = false
        }
    }
}
