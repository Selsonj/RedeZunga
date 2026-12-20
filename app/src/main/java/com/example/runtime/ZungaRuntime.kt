package com.example.runtime

import android.content.Context
import com.example.data.ZungaRepository
import com.example.data.database.ZungaDatabase
import com.example.network.ZungaMeshEngine
import com.example.security.IdentityStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Application-scoped runtime. The mesh engine and repository live here (not in
 * the Activity/ViewModel) so the foreground service can keep them alive while
 * the UI is not visible.
 */
class ZungaRuntime(context: Context) {
    private val appContext = context.applicationContext

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val identityStore = IdentityStore(appContext)
    val database = ZungaDatabase.getDatabase(appContext)
    val engine = ZungaMeshEngine(appContext, scope, database, identityStore)
    val repository = ZungaRepository(appContext, database, engine, scope)

    fun startMesh(): Boolean = engine.startServices()

    fun stopMesh() {
        engine.stopServices()
    }
}
