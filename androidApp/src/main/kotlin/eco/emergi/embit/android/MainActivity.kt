package eco.emergi.embit.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import eco.emergi.embit.android.ui.EmbitApp
import eco.emergi.embit.android.ui.theme.EmbitTheme
import eco.emergi.embit.data.emrgi.EmrgiAnalytics
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject

/**
 * Main activity for the Embit app.
 * Uses Jetpack Compose for the entire UI.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    // Koin, not Hilt: EmrgiAnalytics depends on Koin-only types (EmrgiApiClient, TokenStore),
    // which Hilt's graph cannot resolve (see EmbitApplication's DI boundary note).
    private val emrgiAnalytics: EmrgiAnalytics by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            // Get user preferences repository from Koin
            val userPreferencesRepository: IUserPreferencesRepository = koinInject()

            // Observe user preferences for high-contrast mode
            val userPreferences by userPreferencesRepository.observeUserPreferences()
                .collectAsState(initial = null)

            EmbitTheme(
                highContrast = userPreferences?.highContrastMode ?: false
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    EmbitApp()
                }
            }
        }
    }

    /** Flushes any queued analytics while the app is still authenticated/consented. */
    override fun onStop() {
        super.onStop()
        lifecycleScope.launch { emrgiAnalytics.flush() }
    }
}
