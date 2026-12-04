package io.embodit.jieyan.ui.session.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import io.embodit.jieyan.R
import io.embodit.jieyan.domain.LicenseError
import io.embodit.jieyan.domain.LicenseStatus
import io.embodit.jieyan.ui.session.SessionEvent
import io.embodit.jieyan.ui.session.SessionUiState
import io.embodit.jieyan.ui.session.debug.probe
import io.embodit.jieyan.ui.theme.JieyanColors
import io.embodit.jieyan.ui.theme.JieyanType

/**
 * A1 - A4 (design/license.md): what the lobby card shows until this headset is activated. Same card,
 * same place; the address and the PIN are not there, so nobody can be asked to connect yet.
 *
 * A1 未激活 · A2 验证中 (field and key locked) · A3 没通过 (the reason under the field) · A4 已到期.
 */
@Composable
internal fun ColumnScope.ActivationCard(state: SessionUiState, onEvent: (SessionEvent) -> Unit) {
    val scheme = PicoTheme.colorScheme
    val checking = state.license == LicenseStatus.CHECKING
    val expired = state.license == LicenseStatus.EXPIRED
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(modifier = Modifier.size(12.dp).border(2.dp, if (expired) scheme.alert else scheme.labelSecondary, CircleShape))
        Text(
            text = stringResource(if (expired) R.string.license_title_expired else R.string.license_title),
            color = scheme.labelPrimary,
            style = JieyanType.title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.probe("license_title"),
        )
    }
    Text(text = stringResource(if (expired) R.string.license_body_expired else R.string.license_body), color = scheme.labelSecondary, style = JieyanType.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        TextField(
            value = state.licenseDraft,
            onValueChange = { onEvent(SessionEvent.LicenseTyped(it)) },
            modifier = Modifier.weight(1f).probe("license_field"),
            placeholder = { Text(text = stringResource(R.string.license_placeholder), color = scheme.labelTertiary, style = JieyanType.address) },
            enabled = !checking,
            textStyle = JieyanType.address,
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onEvent(SessionEvent.LicenseSubmitted) }),
        )
        Button(
            onClick = { onEvent(SessionEvent.LicenseSubmitted) },
            enabled = !checking,
            modifier = Modifier.probe("activate"),
            size = ActivateButtonSize,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = scheme.interaction, contentColor = JieyanColors.InkOnChalk),
        ) {
            Text(text = stringResource(if (checking) R.string.license_button_checking else R.string.license_button), color = JieyanColors.InkOnChalk, style = JieyanType.body)
        }
    }
    // one line under the field: what is going on, or why the code was not taken
    Text(
        text =
            when {
                checking -> stringResource(R.string.license_checking)
                state.licenseError == LicenseError.NONE -> ""
                else -> licenseErrorText(state.licenseError, state.licenseMessage)
            },
        color = if (checking) scheme.labelSecondary else if (state.licenseError == LicenseError.NETWORK) scheme.alert else scheme.error,
        style = JieyanType.body,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().probe("license_status"),
    )
    Spacer(modifier = Modifier.weight(1f))
    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(scheme.fillTertiary))
    Text(text = stringResource(R.string.license_foot), color = scheme.labelSecondary, style = JieyanType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun licenseErrorText(error: LicenseError, serverWords: String?): String {
    val text =
        stringResource(
            when (error) {
                LicenseError.EMPTY -> R.string.license_error_empty
                LicenseError.INVALID -> R.string.license_error_invalid
                LicenseError.USED -> R.string.license_error_used
                LicenseError.EXPIRED -> R.string.license_error_expired
                LicenseError.NETWORK -> R.string.license_error_network
                else -> R.string.license_error_server
            },
        )
    // the server's own wording only where the app has none of its own
    return if (error == LicenseError.SERVER && serverWords != null) "$text · $serverWords" else text
}

/** 「已激活」 on the pairing card's title row; the days left once the end is near. Nothing in a build without the gate. */
@Composable
internal fun LicenseBadge(state: SessionUiState, modifier: Modifier = Modifier) {
    if (state.license != LicenseStatus.ACTIVE) return
    val scheme = PicoTheme.colorScheme
    val days = state.licenseDaysLeft
    val near = days != null && days <= io.embodit.jieyan.domain.LicenseRules.WARN_DAYS
    Text(
        text = if (near) stringResource(R.string.license_badge_days, days ?: 0) else stringResource(R.string.license_badge),
        color = if (near) scheme.alert else scheme.labelSecondary,
        style = JieyanType.label,
        maxLines = 1,
        modifier = modifier.probe("license_badge"),
    )
}

private val ActivateButtonSize = ButtonDefaults.Small.copy(height = 44.dp, minWidth = 104.dp)
