package com.dashphone.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dashphone.app.ui.AppRole
import com.dashphone.app.ui.DashphoneAction
import com.dashphone.app.ui.components.ScreenHeader
import com.dashphone.app.ui.components.SectionCard

@Composable
fun RoleSelectionScreen(onAction: (DashphoneAction) -> Unit) {
    Scaffold { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(PaddingValues(horizontal = 20.dp, vertical = 28.dp)),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            ScreenHeader(
                title = "Set up Dashphone",
                subtitle = "Install this app on both phones, then give each phone one role.",
            )
            SectionCard {
                Text("Master phone", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Keep this phone with you. It controls recording and receives status over Bluetooth.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { onAction(DashphoneAction.SelectRole(AppRole.MASTER)) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Use as master") }
            }
            SectionCard {
                Text("Client camera", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Mount this phone as the camera. Captured media stays in its Gallery.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { onAction(DashphoneAction.SelectRole(AppRole.CLIENT)) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Use as client") }
            }
            Text(
                "The client always shows an Android foreground-service notification while armed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
