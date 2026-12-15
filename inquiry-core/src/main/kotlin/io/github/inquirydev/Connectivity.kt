package io.github.inquirydev

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.Serializable

/** Opt a client into Inquiry's network wait when it uses a remote endpoint. */
fun interface NetworkModelClient : ModelClient {
    val requiresNetwork: Boolean get() = true
}

internal fun androidConnectivity(context: Context): Flow<Boolean> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        trySend(true)
        close()
        return@callbackFlow
    }
    val registration = Any()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(registration) { trySend(true) }
        }

        override fun onLost(network: Network) {
            synchronized(registration) { trySend(false) }
        }
    }
    try {
        synchronized(registration) {
            manager.registerDefaultNetworkCallback(callback)
            trySend(manager.activeNetwork != null)
        }
    } catch (_: SecurityException) {
        trySend(true)
        close()
        return@callbackFlow
    }
    awaitClose { manager.unregisterNetworkCallback(callback) }
}

internal class ConnectivityLost : Exception()

@Serializable
data class NetworkWait(val timeoutMillis: Long)

/** Progress saved at a model boundary when a network wait expires. */
@Serializable
data class NetworkCheckpoint(
    val usage: TokenUsage,
    val previousUsage: TokenUsage,
    val partialRetries: Int,
    val fileIds: List<String>,
    val remainingRunMillis: Long? = null,
)

internal class NetworkWaitExpired(val checkpoint: NetworkCheckpoint) : Exception()

internal suspend fun <T> StateFlow<Boolean>.whileOnline(generate: suspend () -> T): T = supervisorScope {
    val lost = async(start = CoroutineStart.UNDISPATCHED) { first { !it } }
    if (lost.isCompleted) throw ConnectivityLost()
    val response = async { generate() }
    try {
        select {
            response.onAwait { it }
            lost.onAwait { throw ConnectivityLost() }
        }
    } finally {
        response.cancel()
        lost.cancel()
    }
}
