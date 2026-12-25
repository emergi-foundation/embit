package eco.emergi.embit.android.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import eco.emergi.embit.android.R
import eco.emergi.embit.domain.repositories.IUserPreferencesRepository
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private data class GridRegionOption(val code: String, val displayName: String)

/** WattTime balancing authority codes, the same set `LocationBasedGridManager` used to infer from GPS. */
private val GRID_REGION_OPTIONS = listOf(
    GridRegionOption("CAISO_NORTH", "California (CAISO)"),
    GridRegionOption("ERCOT", "Texas (ERCOT)"),
    GridRegionOption("NYISO", "New York (NYISO)"),
    GridRegionOption("ISONE", "New England (ISO-NE)"),
    GridRegionOption("PJM", "Mid-Atlantic & Midwest (PJM)"),
    GridRegionOption("MISO", "Midwest (MISO)"),
    GridRegionOption("SPP", "Southwest (SPP)"),
    GridRegionOption("BPAT", "Western US (Bonneville)"),
    GridRegionOption("FPL", "Florida"),
    GridRegionOption("PACE", "Southeast US")
)

private const val DEFAULT_GRID_REGION = "CAISO_NORTH"

/**
 * Lets the user pick their electric grid balancing authority directly, with no location
 * permission or GPS lookup. Defaults to [DEFAULT_GRID_REGION] if skipped.
 */
@Composable
fun GridRegionPickerScreen(
    onComplete: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val userPreferencesRepository: IUserPreferencesRepository = koinInject()

    var selectedRegion by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    Scaffold { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.LocationOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(64.dp)
                )

                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = "Choose your grid region",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() }
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Pick the electric grid region closest to you so Embit can show " +
                        "accurate carbon and renewable energy data.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(24.dp))

                GRID_REGION_OPTIONS.forEach { option ->
                    val isSelected = option.code == selectedRegion
                    OutlinedCard(
                        onClick = { selectedRegion = option.code },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .semantics {
                                role = Role.RadioButton
                                stateDescription = if (isSelected) "Selected" else "Not selected"
                                contentDescription = option.displayName
                            },
                        colors = if (isSelected) {
                            CardDefaults.outlinedCardColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        } else {
                            CardDefaults.outlinedCardColors()
                        }
                    ) {
                        Text(
                            text = option.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                Button(
                    onClick = {
                        val region = selectedRegion ?: DEFAULT_GRID_REGION
                        scope.launch {
                            isSaving = true
                            userPreferencesRepository.updateLocation(region)
                            isSaving = false
                            onComplete()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Save grid region selection"
                        },
                    enabled = !isSaving
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(24.dp)
                                .semantics {
                                    liveRegion = LiveRegionMode.Polite
                                    contentDescription = "Saving"
                                },
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Text(stringResource(R.string.action_continue))
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                TextButton(onClick = onComplete, enabled = !isSaving) {
                    Text(stringResource(R.string.action_skip))
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = stringResource(R.string.permission_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
