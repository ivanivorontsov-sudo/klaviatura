// SPDX-License-Identifier: GPL-3.0-only
package ru.klaviatura.voice

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import helium314.keyboard.latin.R
import java.io.File
import kotlin.concurrent.thread

/**
 * Local voice tools and the keyboard's recordings library.
 * Transcription never submits the active form or sends audio to a server.
 */
class VoiceRecorderActivity : Activity() {
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var output: File? = null
    private var selectedAudio: Uri? = null
    private lateinit var status: TextView
    private lateinit var recordButton: Button
    private lateinit var transcript: EditText
    private lateinit var transcribeButton: Button
    private lateinit var recordingLibrary: LinearLayout
    private var recording = false
    private var insertedText = false
    private var language = "ru"

    private lateinit var ui: VoiceUi
    private lateinit var page: ScrollView
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        // 1.6.0: the page follows the keyboard theme (light / dark) instead of always using the dark
        // platform theme with light backgrounds, which produced grey-on-white buttons and black text on dark.
        val palette = VoicePalette.resolve(this)
        setTheme(if (palette.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        VoiceInput.init(this)
        language = VoiceInput.currentLang().takeIf { VoiceInput.supported(it) } ?: "ru"
        title = "Голосовые инструменты"
        ui = VoiceUi(this, palette)
        val p = palette
        fun dp(value: Int) = ui.dp(value)
        window.decorView.setBackgroundColor(p.background)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(p.background))

        // top app bar: title + close, never under the status bar / cutout (insets applied below)
        val appBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(20), 0, dp(8), 0)
            setBackgroundColor(p.background)
        }
        val pageTitle = ui.text(title, 22f, p.onSurface).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val closeIcon = ui.button("✕", VoiceUi.Kind.TEXT) { finish() }.apply {
            contentDescription = "Закрыть"
            textSize = 20f
            setTextColor(p.onSurface)
            setPadding(0, 0, 0, 0)
        }
        appBar.addView(pageTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        appBar.addView(closeIcon, LinearLayout.LayoutParams(dp(48), dp(48)))

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        fun section(label: String) = ui.text(label, 14f, p.primary, bold = true).apply { setPadding(dp(4), dp(20), dp(4), dp(8)) }
        fun full(v: View, top: Int = 8) = content.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

        status = ui.text("Записи хранятся локально на устройстве", 14f, p.onSurfaceWeak).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = ui.rounded(p.surface, 16f)
        }
        recordButton = ui.button("● Начать запись", VoiceUi.Kind.FILLED) { toggleRecording() }
        ui.setRecording(recordButton, false)
        val play = ui.button("▶ Прослушать", VoiceUi.Kind.TONAL) { playRecording() }
        val share = ui.button("Прикрепить…", VoiceUi.Kind.TONAL) { shareRecording() }
        val lastRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lastRow.addView(play, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        lastRow.addView(share, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })

        val libraryTitle = section("Записи, созданные клавиатурой")
        recordingLibrary = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val choose = ui.button("Выбрать аудиофайл…", VoiceUi.Kind.TONAL) { chooseAudio() }
        transcribeButton = ui.button("Расшифровать локально", VoiceUi.Kind.TONAL) { transcribeSelected() }
        ui.setEnabledLook(transcribeButton, false)
        transcript = EditText(this).apply {
            hint = "Здесь появится текст. Проверьте и отредактируйте его перед вставкой."
            minLines = 4
            maxLines = 12
            gravity = Gravity.TOP
            textSize = 16f
            setTextColor(p.onSurface)
            setHintTextColor(p.onSurfaceWeak)
            background = ui.rounded(p.surface, 16f, androidx.core.graphics.ColorUtils.setAlphaComponent(p.onSurfaceWeak, 0x50))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val insert = ui.button("Вставить текст в поле ввода", VoiceUi.Kind.FILLED) {
            val value = transcript.text?.toString().orEmpty()
            if (VoiceInput.commitImportedText(value)) {
                insertedText = true
                Toast.makeText(this@VoiceRecorderActivity, "Текст вставлен. Ничего не отправлено.", Toast.LENGTH_LONG).show()
                finish()
            } else Toast.makeText(this@VoiceRecorderActivity, "Не удалось вставить: вернитесь в поле ввода и откройте диктофон с клавиатуры ещё раз", Toast.LENGTH_LONG).show()
        }
        val close = ui.button("Закрыть", VoiceUi.Kind.OUTLINED) { finish() }

        full(status, 4)
        full(recordButton, 12)
        full(lastRow, 8)
        content.addView(libraryTitle)
        full(recordingLibrary, 0)
        content.addView(section("Расшифровка файла"))
        full(choose, 0)
        full(transcribeButton)
        full(transcript, 12)
        full(insert, 12)
        full(close, 8)

        page = ScrollView(this).apply {
            isFillViewport = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            clipToPadding = false
            setBackgroundColor(p.background)
            addView(content)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.background)
            addView(appBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(page, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        // Edge-to-edge (forced on Android 15+): draw behind transparent bars, pad by the real insets
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 35) {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !p.dark
            isAppearanceLightNavigationBars = !p.dark
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            applyInsets(view, insets)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
        page.post {
            transcript.clearFocus()
            page.requestFocus()
            page.scrollTo(0, 0)
        }
        refreshRecordingLibrary()

        intent.getStringExtra(EXTRA_TRIM_FILE)?.let { path ->
            val file = File(path)
            if (file.isFile) window.decorView.post { showTrimDialog(file) }
        }
    }

    /** status bar / cutout on top, navigation bar or the IME at the bottom, side bars in landscape */
    internal fun applyInsets(view: View, insets: WindowInsetsCompat) {
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, 0)
        page.setPadding(0, 0, 0, maxOf(bars.bottom, ime.bottom))
    }

    private fun refreshRecordingLibrary() {
        recordingLibrary.removeAllViews()
        val p = ui.p
        val files = KeyboardAudioRecorder.recordings(this)
        if (files.isEmpty()) {
            recordingLibrary.addView(ui.text("Пока нет сохранённых записей. Нажмите «Начать запись» или удерживайте второй микрофон на клавиатуре.", 14f, p.onSurfaceWeak).apply {
                setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
                background = ui.rounded(p.surface, 16f)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return
        }

        files.forEach { file ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ui.dp(16), ui.dp(12), ui.dp(12), ui.dp(12))
                background = ui.rounded(p.surface, 16f)
            }
            val sizeMb = file.length() / 1_048_576.0
            val duration = audioDurationMs(file)
            val name = ui.text(file.name, 15f, p.onSurface, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
            val info = ui.text("${formatDuration(duration)} · %.1f МБ".format(sizeMb), 13f, p.onSurfaceWeak).apply { setPadding(0, ui.dp(2), 0, ui.dp(10)) }
            card.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val firstRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            firstRow.addView(libraryButton("▶ Слушать") { playFile(file) }, actionButtonParams(1f))
            firstRow.addView(libraryButton("Текст") { transcribeFile(file) }, actionButtonParams(1f))
            firstRow.addView(libraryButton("Обрезать") { showTrimDialog(file) }, actionButtonParams(1f))
            val secondRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            secondRow.addView(libraryButton("Отправить") { KeyboardAudioRecorder.shareFile(this@VoiceRecorderActivity, file) }, actionButtonParams(1f))
            secondRow.addView(libraryButton("Удалить", VoiceUi.Kind.DANGER) { confirmDelete(file) }, actionButtonParams(1f))
            card.addView(firstRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(secondRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            recordingLibrary.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ui.dp(8)
            })
        }
    }

    private fun actionButtonParams(weight: Float) = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, weight
    ).apply {
        val margin = ui.dp(3)
        setMargins(margin, margin, margin, margin)
    }

    private fun libraryButton(label: String, kind: VoiceUi.Kind = VoiceUi.Kind.TONAL, action: () -> Unit) =
        ui.button(label, kind, small = true, onClick = action)

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this, dialogTheme())
            .setTitle("Удалить запись?")
            .setMessage(file.name)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                val deleted = if (file == KeyboardAudioRecorder.file()) {
                    KeyboardAudioRecorder.deleteCurrent()
                    true
                } else file.delete()
                if (deleted) {
                    if (output == file) output = null
                    status.text = "Запись удалена"
                    refreshRecordingLibrary()
                } else Toast.makeText(this, "Не удалось удалить файл", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun chooseAudio() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        startActivityForResult(intent, 42)
    }

    @Deprecated("Use Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        selectedAudio = uri
        ui.setEnabledLook(transcribeButton, true)
        status.text = "Файл выбран. Нажмите «Расшифровать локально»."
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
    }

    private fun transcribeSelected() {
        val uri = selectedAudio ?: return
        transcribeUri(uri)
    }

    private fun transcribeFile(file: File) {
        val uri = runCatching { FileProvider.getUriForFile(this, "$packageName.voicefiles", file) }.getOrNull() ?: return
        ui.setEnabledLook(transcribeButton, true)
        selectedAudio = uri
        transcribeUri(uri)
    }

    private fun transcribeUri(uri: Uri) {
        selectedAudio = uri
        if (!VoiceInput.hasModel(language)) {
            status.text = "Скачиваю офлайн-модель распознавания для $language. После загрузки нажмите ещё раз."
            ui.setEnabledLook(transcribeButton, false)
            VoiceInput.download(language)
            transcribeButton.postDelayed({ ui.setEnabledLook(transcribeButton, selectedAudio != null) }, 1500)
            return
        }
        ui.setEnabledLook(transcribeButton, false)
        status.text = "Расшифровываю на устройстве… это может занять время"
        thread(name = "kl-audio-transcribe") {
            try {
                val text = AudioFileTranscriber.transcribe(this, uri, VoiceInput.modelDir(language).absolutePath)
                runOnUiThread {
                    transcript.setText(VoiceText.format(text, language, commands = false))
                    status.text = if (text.isBlank()) "Речь не распознана. Попробуйте другой файл или модель." else "Готово. Проверьте текст — он пока никуда не вставлен."
                    ui.setEnabledLook(transcribeButton, selectedAudio != null)
                }
            } catch (e: Exception) {
                android.util.Log.e("KlVoice", "audio file transcription failed", e)
                runOnUiThread {
                    status.text = "Не удалось расшифровать: ${e.message ?: e.javaClass.simpleName}"
                    ui.setEnabledLook(transcribeButton, selectedAudio != null)
                }
            }
        }
    }

    private fun toggleRecording() {
        if (recording) stopRecording() else {
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41)
                return
            }
            startRecording()
        }
    }

    @Suppress("DEPRECATION")
    private fun createRecorder(): MediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

    private fun startRecording() {
        runCatching {
            val dir = File(filesDir, "recordings").apply { mkdirs() }
            output = File(dir, "voice-${System.currentTimeMillis()}.m4a")
            val r = createRecorder()
            recorder = r
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(output!!.absolutePath)
            r.prepare()
            r.start()
            recording = true
            recordButton.text = "■ Остановить"; ui.setRecording(recordButton, true)
            status.text = "Идёт запись… файл остаётся на устройстве"
        }.onFailure {
            releaseRecorder()
            Toast.makeText(this, "Не удалось начать запись: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        if (!recording) return
        runCatching { recorder?.stop() }.onFailure { output?.delete() }
        releaseRecorder()
        recording = false
        recordButton.text = "● Записать ещё"; ui.setRecording(recordButton, false)
        status.text = if (output?.isFile == true) "Запись готова: ${output!!.name}" else "Запись не сохранена"
        refreshRecordingLibrary()
    }

    private fun releaseRecorder() {
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        recorder = null
    }

    private fun playRecording() {
        val file = output?.takeIf { it.isFile } ?: KeyboardAudioRecorder.recordings(this).firstOrNull()
        if (file == null) {
            Toast.makeText(this, "Сначала сделайте запись", Toast.LENGTH_SHORT).show()
            return
        }
        playFile(file)
    }

    private fun playFile(file: File) {
        runCatching {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { it.release(); player = null }
                prepare()
                start()
            }
            status.text = "Воспроизведение: ${file.name}"
        }.onFailure { Toast.makeText(this, "Не удалось воспроизвести запись", Toast.LENGTH_SHORT).show() }
    }

    private fun shareRecording() {
        if (recording) stopRecording()
        val file = output?.takeIf { it.isFile } ?: KeyboardAudioRecorder.recordings(this).firstOrNull()
        if (file == null) {
            Toast.makeText(this, "Сначала сделайте запись", Toast.LENGTH_SHORT).show()
            return
        }
        KeyboardAudioRecorder.shareFile(this, file)
        status.text = "Выберите приложение или чат для отправки аудиофайла"
    }

    private fun audioDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun formatDuration(durationMs: Long): String {
        val seconds = durationMs.coerceAtLeast(0L) / 1_000L
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun showTrimDialog(file: File) {
        if (!file.isFile) return
        val durationMs = audioDurationMs(file)
        if (durationMs < 1_000L) {
            Toast.makeText(this, "Запись слишком короткая для обрезки", Toast.LENGTH_SHORT).show()
            return
        }

        var startMs = 0L
        var endMs = durationMs
        val minLength = minOf(1_000L, durationMs / 4L)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8))
        }
        val startLabel = TextView(this)
        val startSlider = SeekBar(this).apply { max = 1000; progress = 0 }
        val endLabel = TextView(this)
        val endSlider = SeekBar(this).apply { max = 1000; progress = 1000 }
        fun updateLabels() {
            startLabel.text = "Начало: ${formatDuration(startMs)}"
            endLabel.text = "Конец: ${formatDuration(endMs)}"
        }
        startSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                startMs = durationMs * progress / 1000L
                if (endMs - startMs < minLength) startMs = (endMs - minLength).coerceAtLeast(0L)
                updateLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        endSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                endMs = durationMs * progress / 1000L
                if (endMs - startMs < minLength) endMs = (startMs + minLength).coerceAtMost(durationMs)
                updateLabels()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        panel.addView(startLabel)
        panel.addView(startSlider)
        panel.addView(endLabel)
        panel.addView(endSlider)
        updateLabels()

        val dialog = AlertDialog.Builder(this, dialogTheme())
            .setTitle("Обрезать запись")
            .setMessage("Выберите начало и конец фрагмента. Исходный файл останется нетронутым.")
            .setView(panel)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить копию", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                status.text = "Обрезаю аудио без повторного сжатия…"
                thread(name = "kl-audio-trim") {
                    try {
                        val trimmed = AudioTrimmer.trimToCopy(file, startMs, endMs)
                        runOnUiThread {
                            dialog.dismiss()
                            status.text = "Обрезанная копия сохранена: ${trimmed.name}"
                            refreshRecordingLibrary()
                            Toast.makeText(this, "Готово: ${trimmed.name}", Toast.LENGTH_LONG).show()
                        }
                    } catch (error: Exception) {
                        android.util.Log.e("KlVoice", "audio trim failed", error)
                        runOnUiThread {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            status.text = "Не удалось обрезать: ${error.message ?: error.javaClass.simpleName}"
                            Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else if (requestCode == 41) Toast.makeText(this, "Для записи нужен доступ к микрофону", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        if (!insertedText) VoiceInput.cancelExternalInsert()
        if (recording) stopRecording()
        runCatching { player?.release() }
        player = null
        super.onDestroy()
    }

    private fun dialogTheme() = if (ui.p.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert

    companion object {
        const val EXTRA_TRIM_FILE = "ru.klaviatura.voice.extra.TRIM_FILE"
    }
}
