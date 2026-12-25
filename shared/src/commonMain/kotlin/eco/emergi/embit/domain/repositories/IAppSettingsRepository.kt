package eco.emergi.embit.domain.repositories

/**
 * Cross-cutting entry point for the `/api/v1/me/app-settings` document: flushes any locally
 * dirty settings write (sync settings, user preferences, participation settings or analytics
 * consent) that could not reach the server when it was made. Implemented by whichever
 * repository backs those documents, so a call site that only cares about flushing (e.g.
 * `SyncBatteryDataUseCase`) can depend on this narrow interface alone instead of the specific
 * settings repository it happens to share an implementation with.
 */
interface IAppSettingsRepository {
    /**
     * Retries any write that was cached locally because it could not reach the server (offline,
     * or made while in local-only mode before signing in). A no-op when nothing is pending or
     * when still in local-only mode.
     */
    suspend fun retryPendingWrites(): Result<Unit>
}
