package com.example.audiosender

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        // Must match FRAME_SIZE in main.rs / rec.rs — samples per channel
        // per packet. Kept small (~3.3ms) to stay under the ~1500-byte
        // Wi-Fi/Ethernet MTU and avoid IP fragmentation.
        private const val FRAME_SIZE = 160
        private const val PACKET_SAMPLES = FRAME_SIZE * CHANNELS
        private const val RECORD_PERMISSION_REQUEST = 1001
    }

    private var audioRecord: AudioRecord? = null
    private var sendThread: Thread? = null
    private val isSending = AtomicBoolean(false)

    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ipInput = findViewById(R.id.ipInput)
        portInput = findViewById(R.id.portInput)
        statusText = findViewById(R.id.statusText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)

        portInput.setText("9002")
        stopButton.isEnabled = false

        startButton.setOnClickListener { onStartClicked() }
        stopButton.setOnClickListener { stopSending() }
    }

    private fun onStartClicked() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_PERMISSION_REQUEST
            )
            return
        }
        startSending()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == RECORD_PERMISSION_REQUEST &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startSending()
        } else {
            statusText.text = "Microphone permission denied"
        }
    }

    private fun startSending() {
        val host = ipInput.text.toString().trim()
        val port = portInput.text.toString().trim().toIntOrNull()
        if (host.isEmpty() || port == null) {
            statusText.text = "Enter a valid receiver IP and port"
            return
        }

        // ENCODING_PCM_FLOAT gives 32-bit float samples directly, matching
        // the f32 PCM the Rust receiver expects — no manual conversion.
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            statusText.text = "Device doesn't support 48kHz stereo float capture"
            return
        }
        // Buffer a few packets deep so AudioRecord isn't starved between reads.
        val bufferBytes = maxOf(minBufBytes, PACKET_SAMPLES * 4 * 4)

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT,
            bufferBytes
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            statusText.text = "Failed to initialize AudioRecord"
            record.release()
            return
        }

        audioRecord = record
        isSending.set(true)
        startButton.isEnabled = false
        stopButton.isEnabled = true
        statusText.text = "Streaming to $host:$port"

        sendThread = Thread {
            runSendLoop(record, host, port)
        }.also { it.start() }
    }

    private fun runSendLoop(record: AudioRecord, host: String, port: Int) {
        val socket = DatagramSocket()
        val address = InetAddress.getByName(host)
        val floatBuf = FloatArray(PACKET_SAMPLES)
        // Wire format: [seq: u32 BE][PCM f32 LE samples] — must match
        // what rec.rs expects.
        val packetBuf = ByteBuffer.allocate(4 + PACKET_SAMPLES * 4)
        var seq = 0

        record.startRecording()
        try {
            while (isSending.get()) {
                var offset = 0
                // Block until a full packet's worth of samples is captured.
                while (offset < PACKET_SAMPLES && isSending.get()) {
                    val n = record.read(
                        floatBuf, offset, PACKET_SAMPLES - offset, AudioRecord.READ_BLOCKING
                    )
                    if (n < 0) {
                        // Negative return is an AudioRecord error code, not
                        // a sample count — bail out of this packet.
                        break
                    }
                    offset += n
                }
                if (!isSending.get()) break

                packetBuf.clear()
                packetBuf.order(ByteOrder.BIG_ENDIAN)
                packetBuf.putInt(seq)
                packetBuf.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until PACKET_SAMPLES) {
                    packetBuf.putFloat(floatBuf[i])
                }

                val packet = DatagramPacket(packetBuf.array(), packetBuf.capacity(), address, port)
                try {
                    socket.send(packet)
                } catch (e: Exception) {
                    // Drop this packet on send failure; keep streaming.
                }

                // Int overflow wraps in two's complement, matching Rust's
                // u32 wrapping_add bit pattern once written as raw bytes.
                seq += 1
            }
        } finally {
            record.stop()
            socket.close()
        }
    }

    private fun stopSending() {
        isSending.set(false)
        sendThread?.join(500)
        sendThread = null
        audioRecord?.release()
        audioRecord = null
        startButton.isEnabled = true
        stopButton.isEnabled = false
        statusText.text = "Stopped"
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSending()
    }
}
