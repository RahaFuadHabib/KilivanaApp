package com.example.farmapp.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.farmapp.network.SessionSnapshot

internal fun farmerOverviewSessionMatches(expected: SessionSnapshot, current: SessionSnapshot): Boolean {
    val owner = expected.auth ?: return false
    val auth = current.auth ?: return false
    return owner.role == "FARMER" && !expected.isDemo && !expected.loggingOut && !current.loggingOut && !current.isDemo && current.generation == expected.generation &&
        auth.role == "FARMER" && auth.userId == owner.userId &&
        auth.sessionOrigin == owner.sessionOrigin && auth.backendContract == owner.backendContract
}

internal class FarmerOverviewReadFailure(status: Int) : IllegalStateException(when (status) {
    401 -> "Your session expired. Sign in again to load supply history."
    403 -> "This Farmer account does not have permission to read supply history."
    404 -> "Supply history is not available from the configured backend."
    else -> "Supply history could not be loaded (HTTP $status). Pull to refresh."
})

/** A successful empty history is zero; failed or unrequested history is never invented as zero. */
internal class FarmerOverviewCountController(private val isCurrent: () -> Boolean) {
    private val request = CropRefreshController()
    val loading get() = request.refreshing
    var count by mutableStateOf<Int?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    suspend fun refresh(load: suspend () -> Int) {
        request.refresh({
            check(isCurrent())
            load().also { check(isCurrent()); require(it >= 0) }
        }, onSuccess = { count = it; error = null }, onFailure = { failure ->
            if (!isCurrent()) { count = null; error = "Sign in again to load your overview." }
            else error = if (failure is FarmerOverviewReadFailure) failure.message else "Supply history could not be loaded. Pull to refresh and retry."
        })
    }
}

internal fun farmerOverviewMetricText(count: Int?, loading: Boolean, error: String?): String = when {
    loading -> "Loading…"
    error != null -> "Retry"
    count != null -> count.toString()
    else -> "Not loaded"
}
