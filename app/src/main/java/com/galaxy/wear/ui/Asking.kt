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
import androidx.wear.input.RemoteInputIntentHelper

/** 人怎么把一句话说给智能体：开口说，或者用手表自己的输入界面打。 */
class Asking internal constructor(val speak: () -> Unit, val type: () -> Unit)

private const val KEY_TEXT = "ask_text"

/**
 * 语音页和会话页共用的一处输入。说和打都用系统的界面，不用本 App 自己要麦克风权限。
 *
 * 不是每块表都有系统语音识别（国行没有谷歌服务的那些就可能没有）：没有就直接打开输入界面，不让人卡在这里。
 *
 * @param onText 人说完 / 打完的那句
 * @param onNothing 没说成：取消了，或者没听清
 */
@Composable
fun rememberAsking(onText: (String) -> Unit, onNothing: () -> Unit = {}): Asking {
    val text by rememberUpdatedState(onText)
    val nothing by rememberUpdatedState(onNothing)
    fun got(said: String?) = if (said.isNullOrBlank()) nothing() else text(said.trim())

    val typed = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        got(result.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(KEY_TEXT)?.toString())
    }
    val spoken = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        got(result.data?.takeIf { result.resultCode == Activity.RESULT_OK }
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull())
    }
    return remember(typed, spoken) {
        val type = {
            val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
            RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(RemoteInput.Builder(KEY_TEXT).setLabel("跟它说").build()))
            runCatching { typed.launch(intent) }.onFailure {
                Log.e("Asking", "手表没有可用的输入界面: ${it.message}")
                nothing()
            }
            Unit
        }
        val speak = {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            runCatching { spoken.launch(intent) }.onFailure {
                Log.w("Asking", "这块表没有系统语音识别,改用输入界面: ${it.message}")
                type()
            }
            Unit
        }
        Asking(speak, type)
    }
}
