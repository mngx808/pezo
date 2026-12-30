package com.pezo.agent

import android.app.Application
import com.pezo.agent.api.PezoApiClient
import com.pezo.agent.security.SecureKeyStore

class PezoApp : Application() {
    lateinit var keyStore: SecureKeyStore
        private set

    lateinit var api: PezoApiClient
        private set

    override fun onCreate() {
        super.onCreate()
        keyStore = SecureKeyStore(this)
        api = PezoApiClient(baseUrlProvider = { keyStore.getBaseUrl() })
    }
}
