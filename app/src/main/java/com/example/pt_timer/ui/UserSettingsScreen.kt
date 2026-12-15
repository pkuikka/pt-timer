package com.example.pt_timer.ui

// Add these imports
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.pt_timer.BuildConfig
import com.example.pt_timer.R


@Composable
fun UserSettingsScreen(
    writeCommunicationDelay: Float,
    onDelayChanged: (Float) -> Unit,
    onNavigateUp: () -> Unit,
    displaySwipeVelocity: Float,
    onSwipeVelocityChanged: (Float) -> Unit,
    displaySwipeDistance: Float,
    onSwipeDistanceChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val mediumPadding = dimensionResource(R.dimen.padding_medium)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("User Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateUp) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = modifier
                .padding(innerPadding)
                .padding(mediumPadding)
        ) {
            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "PT-Timer controller version: ${BuildConfig.VERSION_NAME} " +
                            if (BuildConfig.DEBUG) "(debug)" else "(release)",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "Communication settings",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            val delaySliderState = rememberSliderState(
                value = writeCommunicationDelay,
                steps = 9,
                trackRange = 50f..550f
            )
            LaunchedEffect(writeCommunicationDelay) {
                if (!delaySliderState.isDragging) {
                    delaySliderState.value = writeCommunicationDelay
                }
            }
            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "Write Delay: ${delaySliderState.value.toLong()} ms",
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Slider(
                state = delaySliderState,
                onValueChange = { delaySliderState.value = it },
                onValueChangeFinished = { onDelayChanged(delaySliderState.value) }
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "Display settings",
                    style = MaterialTheme.typography.titleMedium
                )
            }

            val velocitySliderState = rememberSliderState(
                value = displaySwipeVelocity,
                steps = 9,
                trackRange = 50f..550f
            )
            LaunchedEffect(displaySwipeVelocity) {
                if (!velocitySliderState.isDragging) {
                    velocitySliderState.value = displaySwipeVelocity
                }
            }
            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "Display Swipe Velocity: ${velocitySliderState.value.toLong()} units/s",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Slider(
                state = velocitySliderState,
                onValueChange = { velocitySliderState.value = it },
                onValueChangeFinished = { onSwipeVelocityChanged(velocitySliderState.value) }
            )

            val distanceSliderState = rememberSliderState(
                value = displaySwipeDistance,
                steps = 19,
                trackRange = 50f..1050f
            )
            LaunchedEffect(displaySwipeDistance) {
                if (!distanceSliderState.isDragging) {
                    distanceSliderState.value = displaySwipeDistance
                }
            }
            Row(Modifier.fillMaxWidth()) {
                Text(
                    text = "Display Swipe Distance: ${distanceSliderState.value.toLong()} units",
                    style = MaterialTheme.typography.bodyMedium // Correct style for Material 3
                )
            }

            Slider(
                state = distanceSliderState,
                onValueChange = { distanceSliderState.value = it },
                onValueChangeFinished = { onSwipeDistanceChange(distanceSliderState.value) }
            )
        }
    }
}


@Preview(showBackground = true)
@Composable
fun UserSettingsScreenPreview() {
    UserSettingsScreen(
        writeCommunicationDelay = 100f,
        onDelayChanged = {},
        onNavigateUp = {},
        displaySwipeVelocity = 150f,
        displaySwipeDistance = 300f,
        onSwipeVelocityChanged = {},
        onSwipeDistanceChange = {}
    )
}
