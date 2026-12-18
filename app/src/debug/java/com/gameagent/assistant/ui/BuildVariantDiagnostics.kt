package com.gameagent.assistant.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

object BuildVariantDiagnostics {

    @Composable
    fun DebugPanel(
        modifier: Modifier = Modifier
    ) {
        // Debug diagnostics slot kept isolated from production capture triggers.
    }
}
