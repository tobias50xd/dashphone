package com.dashphone.app.ui

import androidx.compose.runtime.Composable
import com.dashphone.app.ui.screens.ClientScreen
import com.dashphone.app.ui.screens.MasterScreen
import com.dashphone.app.ui.screens.PairingScreen
import com.dashphone.app.ui.screens.RoleSelectionScreen
import com.dashphone.app.ui.theme.DashphoneTheme

@Composable
fun DashphoneApp(
    state: DashphoneUiState,
    onAction: (DashphoneAction) -> Unit,
) {
    DashphoneTheme {
        when {
            state.role == null -> RoleSelectionScreen(onAction)
            !state.paired -> PairingScreen(
                state = state.pairing ?: PairingUiState(role = state.role),
                onAction = onAction,
            )
            state.role == AppRole.MASTER -> MasterScreen(state.master, onAction)
            else -> ClientScreen(state.client, onAction)
        }
    }
}
