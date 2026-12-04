package io.github.leugenea.codexbarmobile

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Localize the displayed diagnostics without changing the state or its enum identifiers. */
@Composable
internal fun ConnectionStatusText(state: ConnectionState, modifier: Modifier) {
    Text(stringResource(R.string.gate_state, stringResource(connectionPhaseLabel(state.phase)),
        stringResource(connectionProblemLabel(state.problem))), modifier)
}

internal fun connectionPhaseLabel(phase: ConnectionPhase): Int = when (phase) {
    ConnectionPhase.RESTORING -> R.string.gate_phase_restoring
    ConnectionPhase.IDLE -> R.string.gate_phase_idle
    ConnectionPhase.AUTHENTICATING -> R.string.gate_phase_authenticating
    ConnectionPhase.READING -> R.string.gate_phase_reading
    ConnectionPhase.OBSERVED -> R.string.gate_phase_observed
    ConnectionPhase.RESTORED -> R.string.gate_phase_restored
    ConnectionPhase.CANCELLED -> R.string.gate_phase_cancelled
    ConnectionPhase.SIGNING_OUT -> R.string.gate_phase_signing_out
    ConnectionPhase.SIGNED_OUT -> R.string.gate_phase_signed_out
    ConnectionPhase.REAUTH_REQUIRED -> R.string.gate_phase_reauth_required
    ConnectionPhase.FAILED -> R.string.gate_phase_failed
}

internal fun connectionProblemLabel(problem: ConnectionProblem?): Int = when (problem) {
    ConnectionProblem.STORAGE -> R.string.gate_problem_storage
    ConnectionProblem.AUTH -> R.string.gate_problem_auth
    ConnectionProblem.READ -> R.string.gate_problem_read
    ConnectionProblem.BROWSER -> R.string.gate_problem_browser
    null -> R.string.gate_problem_none
}