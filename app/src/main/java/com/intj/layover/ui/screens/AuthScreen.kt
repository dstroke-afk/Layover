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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
private const val ONLINE_ID_AVAILABILITY_DEBOUNCE_MS = 400L

@Composable
fun AuthScreen(
    onCheckOnlineIdAvailability: suspend (onlineId: String) -> Result<Boolean>,
    onLogin: suspend (onlineId: String, password: String) -> Result<Unit>,
    onSignUp: suspend (onlineId: String, username: String, password: String, age: Int, gender: GenderOption) -> Result<Unit>,
    onAuthSuccess: () -> Unit
) {
    val colors = LayoverTheme.colors
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(AuthTab.LOGIN) }

    // Login state
    var loginOnlineId by remember { mutableStateOf("") }
    var loginPassword by remember { mutableStateOf("") }
    var loginPasswordVisible by remember { mutableStateOf(false) }
    var loginLoading by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }

    // Sign Up state
    var usernameInput by remember { mutableStateOf("") }
    var ageInput by remember { mutableStateOf("") }
    var selectedGender by remember { mutableStateOf<GenderOption?>(null) }
    var signupOnlineId by remember { mutableStateOf("") }
    var availabilityState by remember { mutableStateOf(OnlineIdAvailabilityState.IDLE) }
    var checkedOnlineId by remember { mutableStateOf<String?>(null) }
    var availabilityRetryTrigger by remember { mutableIntStateOf(0) }
    var signupPassword by remember { mutableStateOf("") }
    var signupPasswordVisible by remember { mutableStateOf(false) }
    var signupLoading by remember { mutableStateOf(false) }
    var signupError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedTab, signupOnlineId, availabilityRetryTrigger) {
        if (selectedTab != AuthTab.SIGN_UP) return@LaunchedEffect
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
                text = if (selectedTab == AuthTab.LOGIN) {
                    "Sign in with your Online ID"
                } else {
                    "Create your Layover account"
                },
                fontSize = 14.sp,
                color = colors.mutedText
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Mode switcher: Login | Sign Up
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
                            if (!loginLoading && !signupLoading) {
                                if (selectedTab != AuthTab.LOGIN) {
                                    LayoverFileLogger.log("Auth UI: switched tab to Login")
                                }
                                selectedTab = AuthTab.LOGIN
                                loginError = null
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    AuthModeTabButton(
                        label = "Sign Up",
                        selected = selectedTab == AuthTab.SIGN_UP,
                        onClick = {
                            if (!loginLoading && !signupLoading) {
                                if (selectedTab != AuthTab.SIGN_UP) {
                                    LayoverFileLogger.log("Auth UI: switched tab to Sign Up")
                                }
                                selectedTab = AuthTab.SIGN_UP
                                signupError = null
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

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
                        Text(
                            text = "Online ID",
                            color = colors.lightText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = loginOnlineId,
                            onValueChange = {
                                loginOnlineId = it
                                loginError = null
                            },
                            singleLine = true,
                            enabled = !loginLoading,
                            placeholder = { Text("Enter your Online ID", color = colors.mutedText) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    tint = colors.cyanAccent
                                )
                            },
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(14.dp))

                        Text(
                            text = "Password",
                            color = colors.lightText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = loginPassword,
                            onValueChange = {
                                loginPassword = it
                                loginError = null
                            },
                            singleLine = true,
                            enabled = !loginLoading,
                            placeholder = { Text("Enter your password", color = colors.mutedText) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = colors.cyanAccent
                                )
                            },
                            trailingIcon = {
                                IconButton(onClick = { loginPasswordVisible = !loginPasswordVisible }) {
                                    Icon(
                                        imageVector = if (loginPasswordVisible) {
                                            Icons.Default.VisibilityOff
                                        } else {
                                            Icons.Default.Visibility
                                        },
                                        contentDescription = if (loginPasswordVisible) "Hide password" else "Show password",
                                        tint = colors.mutedText
                                    )
                                }
                            },
                            visualTransformation = if (loginPasswordVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (loginError != null) {
                            Spacer(modifier = Modifier.height(12.dp))
                            InlineAuthErrorBanner(message = loginError!!)
                        }

                        Spacer(modifier = Modifier.height(20.dp))

                        val canLogin = loginOnlineId.trim().isNotEmpty() &&
                            loginPassword.isNotEmpty() &&
                            !loginLoading

                        Button(
                            onClick = {
                                if (!canLogin) return@Button
                                loginLoading = true
                                loginError = null
                                scope.launch {
                                    val result = onLogin(loginOnlineId.trim(), loginPassword)
                                    loginLoading = false
                                    result.onSuccess {
                                        onAuthSuccess()
                                    }.onFailure { err ->
                                        loginError = err.message ?: "Login failed. Please check your credentials."
                                    }
                                }
                            },
                            enabled = canLogin,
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
                                Text("Logging in...", fontWeight = FontWeight.Bold)
                            } else {
                                Text("Login", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                        }
                    } else {
                        // Sign Up mode
                        val hasSpace = usernameInput.any { it.isWhitespace() }
                        val tooLong = usernameInput.length > 7
                        val isUsernameValid = usernameInput.isNotEmpty() && !hasSpace && !tooLong

                        val trimmedAge = ageInput.trim()
                        val parsedAge = trimmedAge.toIntOrNull()
                        val isAgeValid = parsedAge != null && parsedAge in 13..120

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
                        val passwordTooShort = signupPassword.isNotEmpty() && signupPassword.length < 4
                        val isPasswordValid = signupPassword.length >= 4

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

                        // Editable user-chosen Online ID field with debounced availability check
                        val trimmedOnlineId = signupOnlineId.trim()
                        val isOnlineIdFormatValid = SIGNUP_ONLINE_ID_REGEX.matches(trimmedOnlineId)
                        val showOnlineIdFormatError = trimmedOnlineId.isNotEmpty() && !isOnlineIdFormatValid
                        val isOnlineIdConfirmedAvailable = isOnlineIdFormatValid &&
                            availabilityState == OnlineIdAvailabilityState.AVAILABLE &&
                            checkedOnlineId == trimmedOnlineId

                        LaunchedEffect(usernameError, ageError, showOnlineIdFormatError, passwordTooShort) {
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
                                passwordTooShort -> LayoverFileLogger.logThrottled(
                                    "auth_ui_val_password",
                                    "Auth UI: signup validation blocked -> password too short (len=${signupPassword.length})"
                                )
                            }
                        }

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
                                    onClick = {
                                        availabilityRetryTrigger += 1
                                    },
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
                                val noSpaces = raw.filterNot { it.isWhitespace() }.take(32)
                                signupOnlineId = noSpaces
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

                        // Password field
                        Text(
                            text = "Password",
                            color = colors.lightText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = signupPassword,
                            onValueChange = {
                                signupPassword = it
                                signupError = null
                            },
                            singleLine = true,
                            enabled = !signupLoading,
                            placeholder = { Text("At least 4 characters", color = colors.mutedText) },
                            trailingIcon = {
                                IconButton(onClick = { signupPasswordVisible = !signupPasswordVisible }) {
                                    Icon(
                                        imageVector = if (signupPasswordVisible) {
                                            Icons.Default.VisibilityOff
                                        } else {
                                            Icons.Default.Visibility
                                        },
                                        contentDescription = if (signupPasswordVisible) "Hide password" else "Show password",
                                        tint = colors.mutedText
                                    )
                                }
                            },
                            supportingText = {
                                Text(
                                    text = if (passwordTooShort) {
                                        "Password must be at least 4 characters."
                                    } else {
                                        "Minimum 4 characters"
                                    },
                                    color = if (passwordTooShort) Color(0xFFFF5252) else colors.mutedText,
                                    fontSize = 12.sp
                                )
                            },
                            isError = passwordTooShort,
                            visualTransformation = if (signupPasswordVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            colors = fieldColors,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (signupError != null) {
                            Spacer(modifier = Modifier.height(12.dp))
                            InlineAuthErrorBanner(message = signupError!!)
                        }

                        Spacer(modifier = Modifier.height(20.dp))

                        val canSignUp = isUsernameValid &&
                            isAgeValid &&
                            selectedGender != null &&
                            isOnlineIdConfirmedAvailable &&
                            isPasswordValid &&
                            !signupLoading

                        Button(
                            onClick = {
                                val targetOnlineId = trimmedOnlineId.takeIf { isOnlineIdConfirmedAvailable } ?: return@Button
                                val chosenGender = selectedGender ?: return@Button
                                val chosenAge = parsedAge ?: return@Button
                                if (!canSignUp) return@Button
                                signupLoading = true
                                signupError = null
                                scope.launch {
                                    val result = onSignUp(
                                        targetOnlineId,
                                        usernameInput.trim().take(7),
                                        signupPassword,
                                        chosenAge,
                                        chosenGender
                                    )
                                    signupLoading = false
                                    result.onSuccess {
                                        onAuthSuccess()
                                    }.onFailure { err ->
                                        val isTakenConflict =
                                            (err is LayoverApiException && (err.statusCode == 409 || err.errorCode == "ONLINE_ID_TAKEN")) ||
                                                err.message?.contains("already taken", ignoreCase = true) == true
                                        if (isTakenConflict) {
                                            availabilityState = OnlineIdAvailabilityState.TAKEN
                                            checkedOnlineId = targetOnlineId
                                            signupError = "Online ID is already taken. Please choose another one."
                                        } else {
                                            signupError = err.message ?: "Sign up failed. Please try again."
                                        }
                                    }
                                }
                            },
                            enabled = canSignUp,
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
                                Text("Creating account...", fontWeight = FontWeight.Bold)
                            } else {
                                Text("Sign Up", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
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
