package eco.emergi.embit.android.ui.screens

import android.app.Activity
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import eco.emergi.embit.android.R
import eco.emergi.embit.android.analytics.AnalyticsManager
import eco.emergi.embit.android.ui.components.GoogleSignInButton
import eco.emergi.embit.data.emrgi.EmrgiSessionRepository
import eco.emergi.embit.data.firebase.FirebaseAuthRepository
import eco.emergi.embit.domain.models.AuthState
import eco.emergi.embit.domain.repositories.IAuthRepository
import eco.emergi.embit.domain.usecases.auth.*
import eco.emergi.embit.platform.DeviceIdentity
import eco.emergi.embit.platform.SignedOutSignal
import eco.emergi.embit.platform.auth.GoogleSignInManager
import eco.emergi.embit.presentation.AuthUiState
import eco.emergi.embit.presentation.AuthViewModel
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** Unwraps a Compose [android.content.Context] (which may be a ContextWrapper, e.g. a themed context) to find its hosting Activity, instead of assuming [LocalContext] is always one. */
private tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Login screen: Firebase phone-number verification and Google sign-in, both exchanged for an
 * emrgi bearer session. Non-members (and anyone who skips) continue in local-only mode.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    analyticsManager: AnalyticsManager,
    onLoginSuccess: (isNewUser: Boolean) -> Unit,
    onContinueLocalOnly: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Google Sign-In Manager
    val googleSignInManager = remember { GoogleSignInManager(context) }

    // Get use cases / repositories from Koin
    val observeAuthStateUseCase: ObserveAuthStateUseCase = koinInject()
    val startPhoneVerificationUseCase: StartPhoneVerificationUseCase = koinInject()
    val confirmCodeUseCase: ConfirmCodeUseCase = koinInject()
    val signOutUseCase: SignOutUseCase = koinInject()
    val getCurrentUserUseCase: GetCurrentUserUseCase = koinInject()
    val signInWithGoogleUseCase: SignInWithGoogleUseCase = koinInject()
    val isNewUserUseCase: IsNewUserUseCase = koinInject()
    val authRepository: IAuthRepository = koinInject()
    val sessionRepository: EmrgiSessionRepository = koinInject()
    val deviceIdentity: DeviceIdentity = koinInject()
    val signedOutSignal: SignedOutSignal = koinInject()
    val userPreferencesRepository: eco.emergi.embit.domain.repositories.IUserPreferencesRepository = koinInject()

    // Create ViewModel
    val viewModel = remember(scope) {
        AuthViewModel(
            observeAuthStateUseCase = observeAuthStateUseCase,
            startPhoneVerificationUseCase = startPhoneVerificationUseCase,
            confirmCodeUseCase = confirmCodeUseCase,
            signOutUseCase = signOutUseCase,
            getCurrentUserUseCase = getCurrentUserUseCase,
            signInWithGoogleUseCase = signInWithGoogleUseCase,
            isNewUserUseCase = isNewUserUseCase,
            authRepository = authRepository,
            sessionRepository = sessionRepository,
            deviceIdentity = deviceIdentity,
            signedOutSignal = signedOutSignal,
            userPreferencesRepository = userPreferencesRepository,
            viewModelScope = scope
        )
    }

    // Phone verification needs a host Activity for Firebase's reCAPTCHA fallback. LocalContext
    // may be a ContextWrapper rather than the Activity itself, so unwrap it instead of casting.
    LaunchedEffect(Unit) {
        val hostActivity = context.findActivity()
        if (hostActivity != null) {
            (authRepository as? FirebaseAuthRepository)?.attachActivity(hostActivity)
        }
    }

    val uiState by viewModel.uiState.collectAsState()
    val authState by viewModel.authState.collectAsState()
    val isNewUser by viewModel.isNewUser.collectAsState()
    val currentUser by viewModel.currentUser.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }

    var phoneNumber by remember { mutableStateOf("") }
    var verificationCode by remember { mutableStateOf("") }
    var codeSent by rememberSaveable { mutableStateOf(false) }
    // Which provider actually completed sign-in, set right before the call that leads to it
    // (confirmCode for phone, signInWithGoogle for Google) rather than guessed from UI state.
    var authMethodUsed by remember { mutableStateOf<String?>(null) }

    // One Tap launcher
    val oneTapLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let { data ->
                val idToken = googleSignInManager.getGoogleIdToken(data)
                if (idToken != null) {
                    authMethodUsed = "google"
                    viewModel.signInWithGoogle(idToken)
                } else {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            message = context.getString(R.string.error_google_id_token),
                            duration = SnackbarDuration.Short
                        )
                    }
                }
            }
        }
    }

    // Handle auth state changes
    LaunchedEffect(authState) {
        when (val state = authState) {
            AuthState.SignedIn -> {
                analyticsManager.logLogin(authMethodUsed ?: "unknown")
                currentUser?.let { analyticsManager.setUserId(it.uid) }
                onLoginSuccess(isNewUser)
            }
            is AuthState.NotAMember -> {
                // Handled inline below (join screen); user stays local-only until they act.
            }
            is AuthState.Error -> {
                analyticsManager.logError(
                    errorType = "login_failed",
                    errorMessage = state.message,
                    errorContext = "LoginScreen"
                )
            }
            else -> {}
        }
    }

    // Handle UI state messages
    LaunchedEffect(uiState) {
        when (val state = uiState) {
            is AuthUiState.Success -> {
                if (state.message == "Verification code sent") {
                    codeSent = true
                }
                snackbarHostState.showSnackbar(
                    message = state.message,
                    duration = SnackbarDuration.Short
                )
                viewModel.clearUiState()
            }
            is AuthUiState.Error -> {
                snackbarHostState.showSnackbar(
                    message = state.message,
                    duration = SnackbarDuration.Long
                )
                viewModel.clearUiState()
            }
            else -> {}
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { heading() }
                )

                Spacer(modifier = Modifier.height(8.dp))

                val taglineText = stringResource(R.string.app_tagline)
                Text(
                    text = taglineText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(48.dp))

                if (authState is AuthState.NotAMember) {
                    val joinUrl = (authState as AuthState.NotAMember).joinUrl
                    JoinEmrgiCard(joinUrl = joinUrl, onContinueLocalOnly = {
                        viewModel.continueLocalOnly()
                        onContinueLocalOnly()
                    })
                    return@Column
                }

                // Google Sign-In button
                GoogleSignInButton(
                    onClick = {
                        scope.launch {
                            try {
                                val result = googleSignInManager.beginOneTapSignIn()
                                oneTapLauncher.launch(
                                    IntentSenderRequest.Builder(result.pendingIntent.intentSender).build()
                                )
                            } catch (e: Exception) {
                                snackbarHostState.showSnackbar(
                                    message = context.getString(R.string.error_google_signin_unavailable, e.message ?: "Unknown error"),
                                    duration = SnackbarDuration.Short
                                )
                            }
                        }
                    },
                    isLoading = uiState is AuthUiState.Loading,
                    enabled = uiState !is AuthUiState.Loading,
                    modifier = Modifier.semantics {
                        contentDescription = "Sign in with Google button"
                        role = Role.Button
                    }
                )

                Spacer(modifier = Modifier.height(24.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HorizontalDivider(modifier = Modifier.weight(1f))
                    Text(
                        text = "  or use your phone number  ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider(modifier = Modifier.weight(1f))
                }

                Spacer(modifier = Modifier.height(24.dp))

                OutlinedTextField(
                    value = phoneNumber,
                    onValueChange = { phoneNumber = it },
                    label = { Text("Phone number") },
                    placeholder = { Text("+15551234567") },
                    leadingIcon = {
                        Icon(Icons.Default.Phone, contentDescription = "Phone icon")
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Phone,
                        imeAction = ImeAction.Done
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Phone number input field, E.164 format" },
                    enabled = uiState !is AuthUiState.Loading && !codeSent
                )

                Spacer(modifier = Modifier.height(16.dp))

                if (codeSent) {
                    OutlinedTextField(
                        value = verificationCode,
                        onValueChange = { verificationCode = it },
                        label = { Text("Verification code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (verificationCode.isNotBlank()) {
                                    authMethodUsed = "phone"
                                    viewModel.confirmCode(verificationCode)
                                }
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Verification code input field" },
                        enabled = uiState !is AuthUiState.Loading
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = {
                            authMethodUsed = "phone"
                            viewModel.confirmCode(verificationCode)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = "Verify code button"
                            },
                        enabled = verificationCode.isNotBlank() && uiState !is AuthUiState.Loading
                    ) {
                        if (uiState is AuthUiState.Loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Text("Verify code")
                        }
                    }
                } else {
                    Button(
                        onClick = { viewModel.startPhoneVerification(phoneNumber.trim()) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = "Send verification code button"
                            },
                        enabled = phoneNumber.isNotBlank() && uiState !is AuthUiState.Loading
                    ) {
                        if (uiState is AuthUiState.Loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Text("Send code")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                TextButton(
                    onClick = {
                        viewModel.continueLocalOnly()
                        onContinueLocalOnly()
                    },
                    enabled = uiState !is AuthUiState.Loading,
                    modifier = Modifier.semantics {
                        contentDescription = "Continue without an account"
                        role = Role.Button
                    }
                ) {
                    Text("Continue without an account")
                }

                Spacer(modifier = Modifier.height(24.dp))

                val privacyNotice = stringResource(R.string.auth_privacy_notice)
                Text(
                    text = privacyNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }
    }
}

/**
 * Shown when Firebase authenticated the user but they are not an emrgi member yet
 * ([AuthState.NotAMember]). Links out to the join flow; the app keeps working local-only.
 */
@Composable
private fun JoinEmrgiCard(
    joinUrl: String,
    onContinueLocalOnly: () -> Unit
) {
    val context = LocalContext.current

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "You're not an emrgi member yet",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() }
        )

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Join emrgi to sync your battery data and unlock grid features. Until then, " +
                "Embit keeps working locally on this device.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(24.dp))

        Button(
            onClick = {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, joinUrl.toUri())
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .semantics {
                    role = Role.Button
                    contentDescription = "Join emrgi"
                }
        ) {
            Text("Join emrgi")
        }

        Spacer(modifier = Modifier.height(12.dp))

        TextButton(onClick = onContinueLocalOnly) {
            Text("Continue without an account")
        }
    }
}
