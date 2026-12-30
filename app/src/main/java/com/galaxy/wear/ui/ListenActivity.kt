package com.galaxy.wear.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.galaxy.wear.GalaxyWearApplication
import com.galaxy.wear.domain.SpeechEnd
import com.galaxy.wear.ui.components.Pill
import com.galaxy.wear.ui.theme.GalaxyWearTheme
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.theme.WhiteSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 手表自己没有听写时的那一页:录一句,交给电脑转成文字。
 *
 * 交回结果的样子和系统听写([RecognizerIntent])一样,所以调用方([rememberAsking])不用分是谁听的。
 * 说完停一下就自动交;点一下屏幕是「我说完了」。
 */
class ListenActivity : ComponentActivity() {

    private sealed interface Page {
        data object Listening : Page
        data object Turning : Page
        data class Failed(val why: String) : Page
    }

    private var page by mutableStateOf<Page>(Page.Listening)
    private var levels by mutableStateOf(List(BARS) { 0 })
    private var recorder: MediaRecorder? = null
    private var saidEnough = false
    private val file by lazy { File(cacheDir, "said.m4a") }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listen() else typeInstead()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { GalaxyWearTheme { Page() } }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** 离开这一页就不录了(划走、来电话、手放下)。 */
    override fun onStop() {
        super.onStop()
        if (recorder != null) finish()
    }

    override fun onDestroy() {
        stopRecording()
        file.delete()
        super.onDestroy()
    }

    private fun listen() {
        page = Page.Listening
        saidEnough = false
        lifecycleScope.launch {
            val mic = try {
                startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "麦克风打不开: ${e.message}")
                stopRecording()
                page = Page.Failed("麦克风打不开")
                return@launch
            }
            val end = SpeechEnd()
            var verdict = SpeechEnd.Verdict.LISTENING
            var at = 0L
            while (verdict == SpeechEnd.Verdict.LISTENING && !saidEnough) {
                delay(TICK_MS)
                at += TICK_MS
                val level = mic.maxAmplitude
                levels = levels.drop(1) + level
                verdict = end.feed(level, at)
            }
            val whole = stopRecording()
            if (verdict == SpeechEnd.Verdict.NOTHING || !whole) page = Page.Failed("没听到") else turnIntoText()
        }
    }

    private suspend fun turnIntoText() {
        page = Page.Turning
        (application as GalaxyWearApplication).transcribe(file.readBytes(), "audio/mp4")
            .onSuccess {
                setResult(RESULT_OK, Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(it)))
                finish()
            }
            .onFailure { page = Page.Failed(it.message ?: "没转成文字") }
    }

    private fun startRecording(): MediaRecorder {
        @Suppress("DEPRECATION")
        val mic = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = mic
        mic.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        mic.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        mic.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        mic.setAudioChannels(1)
        mic.setAudioSamplingRate(16_000)
        mic.setAudioEncodingBitRate(32_000) // 一分钟 240 KB,经手机的蓝牙也传得动
        mic.setOutputFile(file)
        mic.prepare()
        mic.start()
        return mic
    }

    /** 录音完整才是 true:刚开始就停会抛异常,那样的文件用不了。 */
    private fun stopRecording(): Boolean {
        val mic = recorder ?: return false
        recorder = null
        val whole = runCatching { mic.stop() }.isSuccess
        mic.release()
        return whole
    }

    private fun typeInstead() {
        setResult(RESULT_TYPE_INSTEAD)
        finish()
    }

    @Composable
    private fun Page() {
        val now = page
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.fillMaxSize().background(SpaceBlack)
                .clickable(enabled = now == Page.Listening) { saidEnough = true },
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (now == Page.Listening) Bars(levels)
                Text(
                    when (now) {
                        Page.Listening -> "在听…"
                        Page.Turning -> "转成文字…"
                        is Page.Failed -> now.why
                    },
                    style = MaterialTheme.typography.body1,
                    color = WhiteSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                if (now is Page.Failed) {
                    Pill("再说一次") { listen() }
                    Pill("打字", quiet = true) { typeInstead() }
                }
            }
        }
    }

    companion object {
        private const val TAG = "ListenActivity"
        private const val BARS = 9
        private const val TICK_MS = 80L
        const val RESULT_TYPE_INSTEAD = RESULT_FIRST_USER
    }
}

/** 音量条:画的是真的音量,不出声就是平的。 */
@Composable
private fun Bars(levels: List<Int>) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.height(56.dp)) {
        levels.forEach { level ->
            val part = kotlin.math.sqrt(level / 32767f)
            Box(Modifier.width(5.dp).height(5.dp + 51.dp * part).background(WhitePrimary, CircleShape))
        }
    }
}
