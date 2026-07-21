package com.plymouthbins.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private const val PAYPAL_DONATE_URL =
    "https://www.paypal.com/donate?business=damonroberts27%40gmail.com" +
        "&currency_code=GBP&item_name=Plymouth+Bins+App"

/** Opens PayPal's hosted donate page in the browser. */
fun openPayPalDonate(ctx: Context) {
    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAYPAL_DONATE_URL)))
}

/**
 * Voluntary-donation dialog. Donating opens PayPal in the browser; the app
 * never handles payment details itself.
 *
 * @param onDonate open the PayPal donate page.
 * @param onClose  dismiss the dialog (also called after [onDonate]).
 */
@Composable
fun DonateDialog(
    onDonate: () -> Unit,
    onClose: () -> Unit,
) {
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
                Spacer(Modifier.height(16.dp))
                Text(
                    "Donating opens PayPal in your browser — pick any amount there.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDonate()
                onClose()
            }) {
                Text("Donate via PayPal")
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("No thanks") }
        },
    )
}
