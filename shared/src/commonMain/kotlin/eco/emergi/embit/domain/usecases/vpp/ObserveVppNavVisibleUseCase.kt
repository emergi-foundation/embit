package eco.emergi.embit.domain.usecases.vpp

import eco.emergi.embit.data.emrgi.EmrgiFeatureFlags
import eco.emergi.embit.platform.TokenStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest

/**
 * Whether the VPP bottom-nav item should be visible. Re-evaluates the `embit_vpp_v1` flag
 * every time the emrgi bearer appears or disappears in [TokenStore] - i.e. on sign-in/sign-out
 * - rather than only on whatever next triggered an [EmrgiFeatureFlags] refresh, so the item
 * shows up immediately once sign-in completes. While signed out, short-circuits to `false`
 * without calling [EmrgiFeatureFlags.isEnabled] (which would otherwise fetch and cache a
 * local-only-mode failure).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ObserveVppNavVisibleUseCase(
    private val tokenStore: TokenStore,
    private val featureFlags: EmrgiFeatureFlags
) {
    operator fun invoke(): Flow<Boolean> =
        tokenStore.tokenFlow
            .map { it != null }
            .distinctUntilChanged()
            .mapLatest { signedIn -> signedIn && featureFlags.isEnabled(EmrgiFeatureFlags.VPP_V1) }
}
