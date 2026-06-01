package com.plymouthbins.app.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.plymouthbins.app.data.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Voluntary donations via Google Play Billing.
 *
 * Ten fixed-price one-time products (£1…£10) back a single slider in
 * [com.plymouthbins.app.ui.DonateDialog]: the slider selects which product the
 * Donate button launches. £0 is not a product — it just dismisses the dialog.
 *
 * Products are **consumed** immediately after purchase so a supporter can give
 * again. Google Play is the only payment surface (Play-policy compliant).
 *
 * Required Play Console products (in-app, consumable):
 *   donate_1, donate_2, …, donate_10
 */
class DonationBilling(
    appContext: Context,
    private val onDonated: () -> Unit,
) {
    /** A donation amount and, once Play responds, its localised price string. */
    data class Tier(val pounds: Int, val productId: String, val price: String?)

    private val _tiers = MutableStateFlow(DEFAULT_TIERS)
    val tiers: StateFlow<List<Tier>> = _tiers.asStateFlow()

    private val _ready = MutableStateFlow(false)
    /** True once product prices have loaded — Donate is a no-op before this. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private var productDetails: Map<String, ProductDetails> = emptyMap()

    private val purchasesListener = PurchasesUpdatedListener { result, purchases ->
        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            purchases.forEach { handlePurchase(it) }
        }
    }

    private val client = BillingClient.newBuilder(appContext.applicationContext)
        .setListener(purchasesListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
        )
        .build()

    /** Connect (idempotent) and load prices. Safe to call from a DisposableEffect. */
    fun connect() {
        if (client.isReady) {
            queryProducts()
            return
        }
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    queryProducts()
                } else {
                    AppLog.w("Billing setup failed: ${result.responseCode} ${result.debugMessage}")
                }
            }

            override fun onBillingServiceDisconnected() {
                _ready.value = false
            }
        })
    }

    private fun queryProducts() {
        val products = POUND_TIERS.map { p ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(productId(p))
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
        client.queryProductDetailsAsync(params) { result, list ->
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                productDetails = list.associateBy { it.productId }
                _tiers.value = POUND_TIERS.map { p ->
                    val pd = productDetails[productId(p)]
                    Tier(p, productId(p), pd?.oneTimePurchaseOfferDetails?.formattedPrice)
                }
                _ready.value = productDetails.isNotEmpty()
                if (productDetails.isEmpty()) {
                    AppLog.w("Billing: no donation products returned — are they active in Play Console?")
                }
            } else {
                AppLog.w("Billing query failed: ${result.responseCode} ${result.debugMessage}")
            }
        }
    }

    /** Launch Play's purchase sheet for the given pound tier. No-op if not ready. */
    fun donate(activity: Activity, pounds: Int) {
        val pd = productDetails[productId(pounds)] ?: run {
            AppLog.w("Billing: donate($pounds) before products loaded")
            return
        }
        val offer = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(pd)
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(offer))
            .build()
        client.launchBillingFlow(activity, flowParams)
    }

    private fun handlePurchase(purchase: Purchase) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        // Consume so the supporter can donate again later.
        val consumeParams = ConsumeParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        client.consumeAsync(consumeParams) { _, _ -> }
        AppLog.i("Donation received: ${purchase.products.joinToString()}")
        onDonated()
    }

    fun release() {
        if (client.isReady) client.endConnection()
    }

    companion object {
        /** £1…£10 — one Play product per pound. */
        val POUND_TIERS = (1..10).toList()
        fun productId(pounds: Int) = "donate_$pounds"
        private val DEFAULT_TIERS = POUND_TIERS.map { Tier(it, productId(it), null) }
    }
}
