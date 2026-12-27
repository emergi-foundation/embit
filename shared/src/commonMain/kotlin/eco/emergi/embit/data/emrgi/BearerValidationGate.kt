package eco.emergi.embit.data.emrgi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-lifetime, write-once "has `GET /api/v1/me` ever succeeded for the bearer this
 * process is holding" flag, shared between whatever validates the bearer
 * (`AppStateManager`'s [EmrgiSessionRepository.restoreSession] call) and anything else that
 * must not run against an as-yet-unconfirmed bearer - currently the periodic `DataSyncWorker`
 * (EMBIT-A18 round 4 item 2). [markValidated] is idempotent and never reverts to unvalidated:
 * once a process has confirmed one bearer, every later sign-in within that same process comes
 * from a just-succeeded `/auth/firebase/exchange`, which is validation enough on its own (see
 * [EmrgiSessionRepository]'s KDoc), so a later sign-out does not reset this flag.
 */
class BearerValidationGate {
    private val _validated = MutableStateFlow(false)
    val validated: StateFlow<Boolean> = _validated.asStateFlow()

    fun markValidated() {
        _validated.value = true
    }
}
