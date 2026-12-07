package com.intj.layover.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MarkEmailRead
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intj.layover.calling.LayoverApiException
import com.intj.layover.diagnostics.LayoverFileLogger
import com.intj.layover.model.GenderOption
import com.intj.layover.navigation.LayoverBackground
import com.intj.layover.ui.theme.LayoverTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class AuthTab {
    LOGIN,
    SIGN_UP
}

private enum class OnlineIdAvailabilityState {
    IDLE,
    CHECKING,
    AVAILABLE,
    TAKEN,
    ERROR
}

private val SIGNUP_ONLINE_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,32}$")
private val EMAIL_FORMAT_REGEX = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
private const val ONLINE_ID_AVAILABILITY_DEBOUNCE_MS = 400L

@Composable
fun AuthScreen(
    onCheckOnlineIdAvailability: suspend (onlineId: String) -> Result<Boolean>,
    onRequestLoginOtp: suspend (identifier: String) -> Result<String>,
    onVerifyLoginOtp: suspend (identifier: String, otp: String) -> Result<Unit>,
    onRequestSignupOtp: suspend (onlineId: String, username: String, email: String, age: Int, gender: GenderOption) -> Result<Unit>,
    onVerifySignupOtp: suspend (onlineId: String, username: String, email: String, otp: String, age: Int, gender: GenderOption) -> Result<Unit>,
    onAuthSuccess: () -> Unit
) {
    val colors = LayoverTheme.colors
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(AuthTab.LOGIN) }

    // Login state (Step 1: Identifier -> Step 2: 6-digit OTP)
    var loginIdentifier by remember { mutableStateOf("") }
    var loginOtpStep by remember { mutableStateOf(false) }
    var loginMaskedEmail by remember { mutableStateOf("") }
    var loginOtpInput by remember { mutableStateOf("") }
    var loginLoading by remember { mutableStateOf(false) }
    var loginResending by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }
    var loginInfo by remember { mutableStateOf<String?>(null) }

    // Sign Up state (Step 1: Details -> Step 2: 6-digit OTP)
    var usernameInput by remember { mutableStateOf("") }
    var ageInput by remember { mutableStateOf("") }
    var selectedGender by remember { mutableStateOf<GenderOption?>(null) }
    var signupOnlineId by remember { mutableStateOf("") }
    var signupEmail by remember { mutableStateOf("") }
    var availabilityState by remember { mutableStateOf(OnlineIdAvailabilityState.IDLE) }
    var checkedOnlineId by remember { mutableStateOf<String?>(null) }
    var availabilityRetryTrigger by remember { mutableIntStateOf(0) }
    var signupOtpStep by remember { mutableStateOf(false) }
    var signupOtpInput by remember { mutableStateOf("") }
    var signupLoading by remember { mutableStateOf(false) }
    var signupResending by remember { mutableStateOf(false) }
    var signupError by remember { mutableStateOf<String?>(null) }
    var signupInfo by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedTab, signupOtpStep, signupOnlineId, availabilityRetryTrigger) {
        if (selectedTab != AuthTab.SIGN_UP || signupOtpStep) return@LaunchedEffect
        val candidate = signupOnlineId.trim()
        if (!SIGNUP_ONLINE_ID_REGEX.matches(candidate)) {
            availabilityState = OnlineIdAvailabilityState.IDLE
            checkedOnlineId = null
            return@LaunchedEffect
        }
        availabilityState = OnlineIdAvailabilityState.CHECKING
        checkedOnlineId = null
        delay(ONLINE_ID_AVAILABILITY_DEBOUNCE_MS)
        val result = onCheckOnlineIdAvailability(candidate)
        if (signupOnlineId.trim() == candidate) {
            result.onSuccess { isAvailable ->
                checkedOnlineId = candidate
                availabilityState = if (isAvailable) {
                    OnlineIdAvailabilityState.AVAILABLE
                } else {
                    OnlineIdAvailabilityState.TAKEN
                }
            }.onFailure {
                checkedOnlineId = null
                availabilityState = OnlineIdAvailabilityState.ERROR
            }
        }
    }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = colors.darkBackground.copy(alpha = 0.72f),
        unfocusedContainerColor = colors.darkBackground.copy(alpha = 0.72f),
        disabledContainerColor = colors.incomingBubble.copy(alpha = 0.55f),
        focusedBorderColor = colors.cyanPrimary,
        unfocusedBorderColor = colors.incomingBubble,
        disabledBorderColor = colors.incomingBubble.copy(alpha = 0.7f),
        focusedTextColor = colors.lightText,
        unfocusedTextColor = colors.lightText,
        disabledTextColor = colors.mutedText,
        focusedPlaceholderColor = colors.mutedText,
        unfocusedPlaceholderColor = colors.mutedText,
        disabledPlaceholderColor = colors.mutedText
    )

    val isBusy = loginLoading || loginResending || signupLoading || signupResending

    LayoverBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "Layover",
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                color = colors.lightText
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = when {
                    selectedTab == AuthTab.LOGIN && loginOtpStep -> "Enter the 6-digit verification code"
                    selectedTab == AuthTab.SIGN_UP && signupOtpStep -> "Verify your email to finish creating your account"
                    selectedTab == AuthTab.LOGIN -> "Passwordless sign in with Email OTP"
                    else -> "Create your Layover account"
                },
                fontSize = 14.sp,
                color = colors.mutedText,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Mode switcher: Login | Sign Up (hidden while in OTP step)
            if (!loginOtpStep && !signupOtpStep) {
                Surface(
                    color = colors.cardSurface.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, colors.incomingBubble),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AuthModeTabButton(
                            label = "Login",
                            selected = selectedTab == AuthTab.LOGIN,
                            onClick = {
                                if (!isBusy) {
                                    if (selectedTab != AuthTab.LOGIN) {
                                        LayoverFileLogger.log("Auth UI: switched tab to Login")
                                    }
                                    selectedTab = AuthTab.LOGIN
                                    loginError = null
                                    loginInfo = null
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        AuthModeTabButton(
                            label = "Sign Up",
                            selected = selectedTab == AuthTab.SIGN_UP,
                            onClick = {
                                if (!isBusy) {
                                    if (selectedTab != AuthTab.SIGN_UP) {
                                        LayoverFileLogger.log("Auth UI: switched tab to Sign Up")
                                    }
                                    selectedTab = AuthTab.SIGN_UP
                                    signupError = null
                                    signupInfo = null
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface.copy(alpha = 0.94f)),
                border = BorderStroke(1.dp, colors.incomingBubble)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp)
                ) {
                    if (selectedTab == AuthTab.LOGIN) {
                        if (!loginOtpStep) {
                            // Login Step 1: Online ID or Email
                            Text(
                                text = "Online ID or Email",
                                color = colors.lightText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = loginIdentifier,
                                onValueChange = {
                                    loginIdentifier = it
                                    loginError = null
                                    loginInfo = null
                                },
                                singleLine = true,
                                enabled = !loginLoading,
                                placeholder = { Text("Enter Online ID or email", color = colors.mutedText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Person,
                                        contentDescription = null,
                                        tint = colors.cyanAccent
                                    )
                                },
                                supportingText = {
                                    Text(
                                        text = "We will send a 6-digit login code to your registered email.",
                                        color = colors.mutedText,
                                        fontSize = 12.sp
                                    )
                                },
                                colors = fieldColors,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (loginError != null) {
                                Spacer(modifier = Modifier.height(12.dp))
                                InlineAuthErrorBanner(message = loginError!!)
                            }

                            Spacer(modifier = Modifier.height(20.dp))

                            val canRequestLoginOtp = loginIdentifier.trim().isNotEmpty() && !loginLoading

                            Button(
                                onClick = {
                                    if (!canRequestLoginOtp) return@Button
                                    val cleanIdentifier = loginIdentifier.trim()
                                    loginLoading = true
                                    loginError = null
                                    loginInfo = null
                                    scope.launch {
                                        val result = onRequestLoginOtp(cleanIdentifier)
                                        loginLoading = false
                                        result.onSuccess { masked ->
                                            loginMaskedEmail = masked
                                            loginOtpInput = ""
                                            loginOtpStep = true
                                            loginError = null
                                            loginInfo = null
                                            LayoverFileLogger.log("Auth UI: moved to Login OTP verification step")
                                        }.onFailure { err ->
                                            loginError = err.message ?: "Could not send verification code."
                                        }
                                    }
                                },
                                enabled = canRequestLoginOtp,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.cyanPrimary,
                                    contentColor = colors.darkBackground
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                            ) {
                                if (loginLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.darkBackground
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text("Sending Code...", fontWeight = FontWeight.Bold)
                                } else {
                                    Text("Log In", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }
                            }
                        } else {
                            // Login Step 2: 6-digit OTP verification
                            OtpVerificationSection(
                                destinationEmail = loginMaskedEmail,
                                otpValue = loginOtpInput,
                                onOtpChange = { raw ->
                                    loginOtpInput = raw.filter { it.isDigit() }.take(6)
                                    loginError = null
                                },
                                primaryButtonLabel = "Verify & Log In",
                                primaryLoadingLabel = "Verifying...",
                                isVerifying = loginLoading,
                                isResending = loginResending,
                                errorMessage = loginError,
                                infoMessage = loginInfo,
                                fieldColors = fieldColors,
                                onVerify = {
                                    val cleanId = loginIdentifier.trim()
                                    val cleanOtp = loginOtpInput.trim()
                                    if (cleanOtp.length != 6 || loginLoading || loginResending) return@OtpVerificationSection
                                    loginLoading = true
                                    loginError = null
                                    loginInfo = null
                                    scope.launch {
                                        val result = onVerifyLoginOtp(cleanId, cleanOtp)
                                        loginLoading = false
                                        result.onSuccess {
                                            onAuthSuccess()
                                        }.onFailure { err ->
                                            loginError = err.message ?: "Verification failed. Please check the code."
                                        }
                                    }
                                },
                                onResend = {
                                    val cleanId = loginIdentifier.trim()
                                    if (loginLoading || loginResending) return@OtpVerificationSection
                                    loginResending = true
                                    loginError = null
                                    loginInfo = null
                                    scope.launch {
                                        val result = onRequestLoginOtp(cleanId)
                                        loginResending = false
                                        result.onSuccess { masked ->
                                            loginMaskedEmail = masked
                                            loginInfo = "A new 6-digit code has been sent."
                                        }.onFailure { err ->
                                            loginError = err.message ?: "Failed to resend code."
                                        }
                                    }
                                },
                                onBack = {
                                    if (!loginLoading && !loginResending) {
                                        loginOtpStep = false
                                        loginOtpInput = ""
                                        loginError = null
                                        loginInfo = null
                                        LayoverFileLogger.log("Auth UI: returned from Login OTP step to identifier step")
                                    }
                                }
                            )
                        }
                    } else {
                        // Sign Up mode
                        val hasSpace = usernameInput.any { it.isWhitespace() }
                        val tooLong = usernameInput.length > 7
                        val isUsernameValid = usernameInput.isNotEmpty() && !hasSpace && !tooLong

                        val trimmedAge = ageInput.trim()
                        val parsedAge = trimmedAge.toIntOrNull()
                        val isAgeValid = parsedAge != null && parsedAge in 13..120

                        val trimmedOnlineId = signupOnlineId.trim()
                        val isOnlineIdFormatValid = SIGNUP_ONLINE_ID_REGEX.matches(trimmedOnlineId)
                        val showOnlineIdFormatError = trimmedOnlineId.isNotEmpty() && !isOnlineIdFormatValid
                        val isOnlineIdConfirmedAvailable = isOnlineIdFormatValid &&
                            availabilityState == OnlineIdAvailabilityState.AVAILABLE &&
                            checkedOnlineId == trimmedOnlineId

                        val trimmedEmail = signupEmail.trim()
                        val isEmailValid = trimmedEmail.length <= 254 && EMAIL_FORMAT_REGEX.matches(trimmedEmail)
                        val showEmailError = trimmedEmail.isNotEmpty() && !isEmailValid

                        val usernameError = when {
                            hasSpace -> "Spaces are not allowed in your username."
                            tooLong -> "Username must be 7 characters or fewer."
                            else -> null
                        }
                        val ageError = when {
                            trimmedAge.isEmpty() -> null
                            parsedAge == null -> "Enter a valid age in years."
                            parsedAge !in 13..120 -> "Age must be between 13 and 120."
                            else -> null
                        }

                        if (!signupOtpStep) {
                            LaunchedEffect(usernameError, ageError, showOnlineIdFormatError, showEmailError) {
                                when {
                                    usernameError != null -> LayoverFileLogger.logThrottled(
                                        "auth_ui_val_username",
                                        "Auth UI: signup validation blocked -> username invalid ($usernameError)"
                                    )
                                    ageError != null -> LayoverFileLogger.logThrottled(
                                        "auth_ui_val_age",
                                        "Auth UI: signup validation blocked -> age invalid ($ageError)"
                                    )
                                    showOnlineIdFormatError -> LayoverFileLogger.logThrottled(
                                        "auth_ui_val_online_id",
                                        "Auth UI: signup validation blocked -> invalid Online ID format (len=${trimmedOnlineId.length})"
                                    )
                                    showEmailError -> LayoverFileLogger.logThrottled(
                                        "auth_ui_val_email",
                                        "Auth UI: signup validation blocked -> invalid email format"
                                    )
                                }
                            }

                            // Sign Up Step 1: Details
                            Text(
                                text = "Username",
                                color = colors.lightText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = usernameInput,
                                onValueChange = {
                                    usernameInput = it
                                    signupError = null
                                },
                                singleLine = true,
                                enabled = !signupLoading,
                                placeholder = { Text("Up to 7 chars, no spaces", color = colors.mutedText) },
                                supportingText = {
                                    Text(
                                        text = usernameError ?: "${usernameInput.length}/7 characters • No spaces",
                                        color = if (usernameError != null) Color(0xFFFF5252) else colors.mutedText,
                                        fontSize = 12.sp
                                    )
                                },
                                isError = usernameError != null,
                                colors = fieldColors,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(10.dp))

                            Text(
                                text = "Your Age",
                                color = colors.lightText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = ageInput,
                                onValueChange = {
                                    ageInput = it
                                    signupError = null
                                },
                                singleLine = true,
                                enabled = !signupLoading,
                                placeholder = { Text("Enter age (e.g. 25)", color = colors.mutedText) },
                                supportingText = {
                                    Text(
                                        text = ageError ?: "Required (13–120 years)",
                                        color = if (ageError != null) Color(0xFFFF5252) else colors.mutedText,
                                        fontSize = 12.sp
                                    )
                                },
                                isError = ageError != null,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = fieldColors,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(10.dp))

                            Text(
                                text = "Select Gender",
                                color = colors.lightText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                GenderOption.entries.forEach { option ->
                                    val isSelected = selectedGender == option
                                    Surface(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable(enabled = !signupLoading) {
                                                selectedGender = option
                                                signupError = null
                                            },
                                        color = if (isSelected) {
                                            colors.cyanPrimary.copy(alpha = 0.18f)
                                        } else {
                                            colors.incomingBubble
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(
                                            width = 1.5.dp,
                                            color = if (isSelected) colors.cyanPrimary else Color.Transparent
                                        )
                                    ) {
                                        Box(
                                            modifier = Modifier.padding(vertical = 10.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = option.label,
                                                color = if (isSelected) colors.cyanPrimary else colors.lightText,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                fontSize = 14.sp
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            // Editable Online ID with debounced availability check
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Online ID",
                                    color = colors.lightText,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (availabilityState == OnlineIdAvailabilityState.ERROR && isOnlineIdFormatValid) {
                                    TextButton(
                                        onClick = { availabilityRetryTrigger += 1 },
                                        enabled = !signupLoading
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = "Retry",
                                            tint = colors.cyanPrimary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Retry", color = colors.cyanPrimary, fontSize = 12.sp)
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = signupOnlineId,
                                onValueChange = { raw ->
                                    signupOnlineId = raw.filterNot { it.isWhitespace() }.take(32)
                                    signupError = null
                                },
                                enabled = !signupLoading,
                                singleLine = true,
                                placeholder = { Text("Choose your Online ID", color = colors.mutedText) },
                                isError = showOnlineIdFormatError ||
                                    availabilityState == OnlineIdAvailabilityState.TAKEN ||
                                    availabilityState == OnlineIdAvailabilityState.ERROR,
                                trailingIcon = {
                                    when {
                                        availabilityState == OnlineIdAvailabilityState.CHECKING -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = colors.cyanPrimary
                                            )
                                        }
                                        isOnlineIdConfirmedAvailable -> {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = "Online ID is available",
                                                tint = Color(0xFF4ADE80),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        availabilityState == OnlineIdAvailabilityState.TAKEN ||
                                            availabilityState == OnlineIdAvailabilityState.ERROR -> {
                                            Icon(
                                                imageVector = Icons.Default.ErrorOutline,
                                                contentDescription = "Online ID unavailable",
                                                tint = Color(0xFFFF5252),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                },
                                supportingText = {
                                    Column {
                                        Text(
                                            text = "4–32 characters: letters, numbers, _ or -",
                                            color = if (showOnlineIdFormatError) Color(0xFFFF5252) else colors.mutedText,
                                            fontSize = 12.sp
                                        )
                                        when (availabilityState) {
                                            OnlineIdAvailabilityState.CHECKING -> {
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = "Checking availability...",
                                                    color = colors.mutedText,
                                                    fontSize = 12.sp
                                                )
                                            }
                                            OnlineIdAvailabilityState.AVAILABLE -> {
                                                if (checkedOnlineId == trimmedOnlineId) {
                                                    Spacer(modifier = Modifier.height(2.dp))
                                                    Text(
                                                        text = "Online ID is available",
                                                        color = Color(0xFF4ADE80),
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Medium
                                                    )
                                                }
                                            }
                                            OnlineIdAvailabilityState.TAKEN -> {
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = "Online ID is already taken",
                                                    color = Color(0xFFFF5252),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium
                                                )
                                            }
                                            OnlineIdAvailabilityState.ERROR -> {
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = "Could not verify availability",
                                                    color = Color(0xFFFF5252),
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium
                                                )
                                            }
                                            OnlineIdAvailabilityState.IDLE -> Unit
                                        }
                                    }
                                },
                                colors = fieldColors,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            Spacer(modifier = Modifier.height(10.dp))

                            // Email field (replaces Password)
                            Text(
                                text = "Email",
                                color = colors.lightText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = signupEmail,
                                onValueChange = { raw ->
                                    signupEmail = raw.filterNot { it.isWhitespace() }
                                    signupError = null
                                },
                                singleLine = true,
                                enabled = !signupLoading,
                                placeholder = { Text("name@example.com", color = colors.mutedText) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Email,
                                        contentDescription = null,
                                        tint = colors.cyanAccent
                                    )
                                },
                                supportingText = {
                                    Text(
                                        text = if (showEmailError) {
                                            "Enter a valid email address."
                                        } else {
                                            "Used for 6-digit OTP verification & passwordless login"
                                        },
                                        color = if (showEmailError) Color(0xFFFF5252) else colors.mutedText,
                                        fontSize = 12.sp
                                    )
                                },
                                isError = showEmailError,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                colors = fieldColors,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (signupError != null) {
                                Spacer(modifier = Modifier.height(12.dp))
                                InlineAuthErrorBanner(message = signupError!!)
                            }

                            Spacer(modifier = Modifier.height(20.dp))

                            val canRequestSignupOtp = isUsernameValid &&
                                isAgeValid &&
                                selectedGender != null &&
                                isOnlineIdConfirmedAvailable &&
                                isEmailValid &&
                                !signupLoading

                            Button(
                                onClick = {
                                    val chosenGender = selectedGender ?: return@Button
                                    val chosenAge = parsedAge ?: return@Button
                                    if (!canRequestSignupOtp) return@Button
                                    signupLoading = true
                                    signupError = null
                                    signupInfo = null
                                    scope.launch {
                                        val result = onRequestSignupOtp(
                                            trimmedOnlineId,
                                            usernameInput.trim().take(7),
                                            trimmedEmail.lowercase(),
                                            chosenAge,
                                            chosenGender
                                        )
                                        signupLoading = false
                                        result.onSuccess {
                                            signupOtpInput = ""
                                            signupOtpStep = true
                                            signupError = null
                                            signupInfo = null
                                            LayoverFileLogger.log("Auth UI: moved to Sign Up OTP verification step")
                                        }.onFailure { err ->
                                            val isTakenConflict =
                                                (err is LayoverApiException && (err.errorCode == "ONLINE_ID_TAKEN")) ||
                                                    err.message?.contains("Online ID is already taken", ignoreCase = true) == true
                                            if (isTakenConflict) {
                                                availabilityState = OnlineIdAvailabilityState.TAKEN
                                                checkedOnlineId = trimmedOnlineId
                                            }
                                            signupError = err.message ?: "Could not send verification code."
                                        }
                                    }
                                },
                                enabled = canRequestSignupOtp,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.cyanPrimary,
                                    contentColor = colors.darkBackground
                                ),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                            ) {
                                if (signupLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = colors.darkBackground
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text("Sending Code...", fontWeight = FontWeight.Bold)
                                } else {
                                    Text("Sign Up", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }
                            }
                        } else {
                            // Sign Up Step 2: 6-digit OTP verification
                            OtpVerificationSection(
                                destinationEmail = trimmedEmail.lowercase(),
                                otpValue = signupOtpInput,
                                onOtpChange = { raw ->
                                    signupOtpInput = raw.filter { it.isDigit() }.take(6)
                                    signupError = null
                                },
                                primaryButtonLabel = "Verify & Create Account",
                                primaryLoadingLabel = "Creating account...",
                                isVerifying = signupLoading,
                                isResending = signupResending,
                                errorMessage = signupError,
                                infoMessage = signupInfo,
                                fieldColors = fieldColors,
                                onVerify = {
                                    val chosenGender = selectedGender ?: return@OtpVerificationSection
                                    val chosenAge = parsedAge ?: return@OtpVerificationSection
                                    val cleanOtp = signupOtpInput.trim()
                                    if (cleanOtp.length != 6 || signupLoading || signupResending) return@OtpVerificationSection
                                    signupLoading = true
                                    signupError = null
                                    signupInfo = null
                                    scope.launch {
                                        val result = onVerifySignupOtp(
                                            trimmedOnlineId,
                                            usernameInput.trim().take(7),
                                            trimmedEmail.lowercase(),
                                            cleanOtp,
                                            chosenAge,
                                            chosenGender
                                        )
                                        signupLoading = false
                                        result.onSuccess {
                                            onAuthSuccess()
                                        }.onFailure { err ->
                                            val isTakenConflict =
                                                err is LayoverApiException && err.errorCode == "ONLINE_ID_TAKEN"
                                            if (isTakenConflict) {
                                                availabilityState = OnlineIdAvailabilityState.TAKEN
                                                checkedOnlineId = trimmedOnlineId
                                            }
                                            signupError = err.message ?: "Verification failed. Please check the code."
                                        }
                                    }
                                },
                                onResend = {
                                    val chosenGender = selectedGender ?: return@OtpVerificationSection
                                    val chosenAge = parsedAge ?: return@OtpVerificationSection
                                    if (signupLoading || signupResending) return@OtpVerificationSection
                                    signupResending = true
                                    signupError = null
                                    signupInfo = null
                                    scope.launch {
                                        val result = onRequestSignupOtp(
                                            trimmedOnlineId,
                                            usernameInput.trim().take(7),
                                            trimmedEmail.lowercase(),
                                            chosenAge,
                                            chosenGender
                                        )
                                        signupResending = false
                                        result.onSuccess {
                                            signupInfo = "A new 6-digit code has been sent."
                                        }.onFailure { err ->
                                            signupError = err.message ?: "Failed to resend code."
                                        }
                                    }
                                },
                                onBack = {
                                    if (!signupLoading && !signupResending) {
                                        signupOtpStep = false
                                        signupOtpInput = ""
                                        signupError = null
                                        signupInfo = null
                                        LayoverFileLogger.log("Auth UI: returned from Sign Up OTP step to details step")
                                    }
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun OtpVerificationSection(
    destinationEmail: String,
    otpValue: String,
    onOtpChange: (String) -> Unit,
    primaryButtonLabel: String,
    primaryLoadingLabel: String,
    isVerifying: Boolean,
    isResending: Boolean,
    errorMessage: String?,
    infoMessage: String?,
    fieldColors: androidx.compose.material3.TextFieldColors,
    onVerify: () -> Unit,
    onResend: () -> Unit,
    onBack: () -> Unit
) {
    val colors = LayoverTheme.colors
    val busy = isVerifying || isResending

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.MarkEmailRead,
            contentDescription = null,
            tint = colors.cyanPrimary,
            modifier = Modifier.size(40.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "Check your email",
            color = colors.lightText,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "We sent a 6-digit verification code to",
            color = colors.mutedText,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = destinationEmail,
            color = colors.cyanAccent,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(18.dp))

        OutlinedTextField(
            value = otpValue,
            onValueChange = onOtpChange,
            singleLine = true,
            enabled = !busy,
            placeholder = { Text("Enter 6-digit code", color = colors.mutedText) },
            supportingText = {
                Text(
                    text = "${otpValue.length}/6 digits • Expires in 10 minutes",
                    color = colors.mutedText,
                    fontSize = 12.sp
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = fieldColors,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )

        if (infoMessage != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = infoMessage,
                color = Color(0xFF4ADE80),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (errorMessage != null) {
            Spacer(modifier = Modifier.height(10.dp))
            InlineAuthErrorBanner(message = errorMessage)
        }

        Spacer(modifier = Modifier.height(18.dp))

        Button(
            onClick = onVerify,
            enabled = otpValue.length == 6 && !busy,
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.cyanPrimary,
                contentColor = colors.darkBackground
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            if (isVerifying) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = colors.darkBackground
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(primaryLoadingLabel, fontWeight = FontWeight.Bold)
            } else {
                Text(primaryButtonLabel, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onBack,
                enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    tint = colors.lightText,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Back", color = colors.lightText, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }

            OutlinedButton(
                onClick = onResend,
                enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                if (isResending) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.cyanPrimary
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = colors.cyanPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Resend Code", color = colors.cyanPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun AuthModeTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LayoverTheme.colors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) colors.cyanPrimary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) colors.darkBackground else colors.lightText,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp
        )
    }
}

@Composable
private fun InlineAuthErrorBanner(message: String) {
    Surface(
        color = Color(0xFFEF4444).copy(alpha = 0.14f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = message,
            color = Color(0xFFF87171),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        )
    }
}
