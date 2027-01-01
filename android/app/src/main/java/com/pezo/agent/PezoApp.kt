package com.pezo.agent

import android.app.Application
import com.pezo.agent.api.PezoApiClient
import com.pezo.agent.security.SecureKeyStore
import com.pezo.agent.ui.LocaleHelper
import com.pezo.agent.voice.VoiceController

class PezoApp : Application() {
    lateinit var keyStore: SecureKeyStore
        private set

    lateinit var api: PezoApiClient
        private set

    /** App-scoped VoiceController so audio playback survives backgrounding and activity recreation. */
    val voiceController: VoiceController by lazy { VoiceController(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        keyStore = SecureKeyStore(this)
        LocaleHelper.applySavedLocale(this)
        api = PezoApiClient(baseUrlProvider = { keyStore.getBaseUrl() })
    }
}
