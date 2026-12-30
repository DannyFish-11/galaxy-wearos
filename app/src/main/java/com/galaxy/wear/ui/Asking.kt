package com.galaxy.wear.ui

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.speech.RecognizerIntent
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.wear.input.RemoteInputIntentHelper

/** 人怎么把一句话说给智能体：开口说，或者用手表自己的输入界面打。 */
class Asking internal constructor(val speak: () -> Unit, val type: () -> Unit)

private const val KEY_TEXT = "ask_text"

/** 系统听写自己坏了(不是人取消、也不是没听清)：国内的表上谷歌那套常常连不上网。 */
private val RECOGNIZER_BROKEN = setOf(
    RecognizerIntent.RESULT_CLIENT_ERROR,
    RecognizerIntent.RESULT_SERVER_ERROR,
    RecognizerIntent.RESULT_NETWORK_ERROR,
)

/**
 * 全 App 共用的一处输入。开口说先用手表系统的听写；没有、或者它坏了，就自己录音交给电脑转成文字
 * ([ListenActivity])；麦克风不给用，就打字。
 *
 * @param onText 人说完 / 打完的那句。取消了、没听清就什么都不发生，人还在原来那一页。
 */
@Composable
fun rememberAsking(onText: (String) -> Unit): Asking {
    val context = LocalContext.current
    val text by rememberUpdatedState(onText)
    fun got(said: String?) { if (!said.isNullOrBlank()) text(said.trim()) }
    fun said(data: Intent?) = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()

    val typed = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        got(result.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(KEY_TEXT)?.toString())
    }
    val type = {
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(RemoteInput.Builder(KEY_TEXT).setLabel("跟它说").build()))
        runCatching { typed.launch(intent) }.onFailure { Log.e("Asking", "手表没有可用的输入界面: ${it.message}") }
        Unit
    }
    val heardByComputer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == ListenActivity.RESULT_TYPE_INSTEAD) type() else got(said(result.data))
    }
    val askComputer = { heardByComputer.launch(Intent(context, ListenActivity::class.java)) }
    val spoken = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        when (result.resultCode) {
            Activity.RESULT_OK -> got(said(result.data))
            in RECOGNIZER_BROKEN -> askComputer()
        }
    }
    return remember(typed, spoken, heardByComputer) {
        val speak = {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            runCatching { spoken.launch(intent) }.onFailure {
                Log.i("Asking", "这块表没有系统听写,录音交给电脑: ${it.message}")
                askComputer()
            }
            Unit
        }
        Asking(speak, type)
    }
}
