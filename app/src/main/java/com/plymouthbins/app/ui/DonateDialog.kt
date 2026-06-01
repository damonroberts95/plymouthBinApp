package com.plymouthbins.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.plymouthbins.app.billing.DonationBilling
import kotlin.math.roundToInt

/** Walk the ContextWrapper chain to the hosting Activity (needed to launch billing). */
fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/**
 * Builds a [DonationBilling], connects it for the lifetime of the composition,
 * and releases it on dispose. [onDonated] fires on the main thread when a
 * purchase completes.
 */
@Composable
fun rememberDonationBilling(onDonated: () -> Unit): DonationBilling {
    val ctx = LocalContext.current
    val latestOnDonated = rememberUpdatedState(onDonated)
    val billing = remember {
        DonationBilling(ctx.applicationContext) { latestOnDonated.value() }
    }
    DisposableEffect(Unit) {
        billing.connect()
        onDispose { billing.release() }
    }
    return billing
}

/**
 * Voluntary-donation dialog. A single slider runs £0…£10; £0 just closes the
 * dialog, any other value launches Play's purchase sheet for that tier.
 *
 * @param onDonate launch the purchase for the chosen pound amount (>0).
 * @param onClose  dismiss the dialog (also called after [onDonate]).
 */
@Composable
fun DonateDialog(
    billing: DonationBilling,
    onDonate: (pounds: Int) -> Unit,
    onClose: () -> Unit,
) {
    // Positions 0..10 — index 0 is "£0 / no thanks", the rest are pound tiers.
    val maxPounds = DonationBilling.POUND_TIERS.max() // 10
    var pounds by remember { mutableIntStateOf(3) } // sensible default
    val tiers by billing.tiers.collectAsState()
    val ready by billing.ready.collectAsState()

    val priceLabel: String = when {
        pounds == 0 -> "£0"
        else -> tiers.firstOrNull { it.pounds == pounds }?.price ?: "£$pounds"
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Support Plymouth Bins") },
        text = {
            Column {
                Text(
                    "This app is free, ad-free and built by one Plymouth resident in " +
                        "spare time. If it has saved you a missed collection, a small " +
                        "one-off tip helps keep it maintained. Entirely optional.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    if (pounds == 0) "Maybe later" else "Donate $priceLabel",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Slider(
                    value = pounds.toFloat(),
                    onValueChange = { pounds = it.roundToInt() },
                    valueRange = 0f..maxPounds.toFloat(),
                    steps = maxPounds - 1, // 11 stops (0..10) ⇒ 9 internal steps
                )
                Text(
                    "Slide to £0 to dismiss",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (pounds > 0 && !ready) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Connecting to Google Play…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            val canDonate = pounds == 0 || ready
            TextButton(
                enabled = canDonate,
                onClick = {
                    if (pounds > 0) onDonate(pounds)
                    onClose()
                },
            ) {
                Text(if (pounds == 0) "No thanks" else "Donate $priceLabel")
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("Close") }
        },
    )
}
