package com.example

import android.content.Context
import com.example.ai.GeminiTranslationService
import com.example.crypto.KeystoreCryptoEngine
import com.example.data.CboardDatabase
import com.example.data.CboardPreferencesRepository
import com.example.data.CboardVaultRepository
import com.example.system.ApkExportAndUpdater

/**
 * Shared singleton dependency graph used by both MainActivity and CboardImeService.
 */
class CboardDependencies private constructor(appContext: Context) {
    val cryptoEngine = KeystoreCryptoEngine(appContext)
    val database = CboardDatabase.getInstance(appContext)
    val vaultRepository = CboardVaultRepository(database, cryptoEngine)
    val preferencesRepository = CboardPreferencesRepository(appContext)
    val translationService = GeminiTranslationService(appContext)
    val apkExporter = ApkExportAndUpdater(appContext)

    companion object {
        @Volatile
        private var INSTANCE: CboardDependencies? = null

        fun get(context: Context): CboardDependencies {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: CboardDependencies(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
