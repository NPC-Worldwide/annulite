package com.annulite.coach.summaries

import com.annulite.data.AnnuliteDatabase
import com.annulite.ring.AnnuliteEvent
import com.annulite.ring.AnnuliteEventBus
import com.annulite.settings.ApiKeyStore
import kotlinx.coroutines.*

/**
 * Ported from CoachSummaryCoordinator.swift.
 * Subscribes to AnnuliteEventBus and triggers coach-summary regeneration on new
 * data, debounced so streaming packets coalesce into one refresh. The service
 * self-gates (signature + rate limit), so this just nudges it on relevant events.
 * Lives for the app lifetime, like EventPersistenceSubscriber.
 */
class CoachSummaryCoordinator(
    private val db: AnnuliteDatabase,
    private val apiKeyStore: ApiKeyStore,
    /** Optional multi-provider settings, threaded through to the service so
     *  summaries follow the selected coach provider. */
    providerSettings: com.annulite.coach.config.CoachProviderSettingsStore? = null,
    /** The user's step-source preference, threaded to the service so the coach's
     *  today/sleep summaries quote the same step figure Today does (review item 5,
     *  PR #98). The service reads it per generation, so a toggle takes effect on
     *  the next card regeneration without an app restart. */
    stepSourcePrefs: com.annulite.settings.StepSourcePrefs,
    /** True while the wearer's Bedtime / sleep quiet-hours window is open (#140). */
    nightInProgress: (sessionEndAt: Long) -> Boolean = { false },
) {
    private val service = CoachSummaryService(db, apiKeyStore, providerSettings, stepSourcePrefs, nightInProgress)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var streamJob: Job? = null
    private var debounceJob: Job? = null
    private var pendingToday = false
    private var pendingSleep = false

    /** Debounce window — long enough for a sleep download / activity sync to settle. */
    private val debounceMs = 30_000L

    fun start() {
        if (streamJob != null) return
        streamJob = scope.launch {
            AnnuliteEventBus.events.collect { event -> handle(event) }
        }
    }

    fun stop() {
        streamJob?.cancel(); streamJob = null
        debounceJob?.cancel(); debounceJob = null
    }

    fun destroy() { scope.cancel() }

    private fun handle(event: AnnuliteEvent) {
        when (event) {
            is AnnuliteEvent.ActivityUpdate,
            is AnnuliteEvent.HeartRateSample,
            is AnnuliteEvent.Spo2Result,
            is AnnuliteEvent.BloodSugarSample,
            is AnnuliteEvent.HistoryMeasurement -> {
                pendingToday = true
                scheduleRefresh()
            }
            is AnnuliteEvent.SleepTimeline -> {
                pendingSleep = true
                pendingToday = true
                scheduleRefresh()
            }
            // A completed full sync is exactly the signal the sleep-card sync gate
            // (iOS #65) waits on — re-check so a night that arrived too early to pass
            // the gate isn't stranded until some unrelated event happens to fire.
            is AnnuliteEvent.SyncProgress -> if (event.stage == "done") {
                pendingSleep = true
                scheduleRefresh()
            }
            else -> {}
        }
    }

    private fun scheduleRefresh() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(debounceMs)
            if (!apiKeyStore.coachEnabled) {
                pendingToday = false; pendingSleep = false; return@launch
            }
            if (pendingToday) { pendingToday = false; service.refreshTodayIfNeeded() }
            if (pendingSleep) { pendingSleep = false; service.refreshSleepDayIfNeeded() }
        }
    }
}
