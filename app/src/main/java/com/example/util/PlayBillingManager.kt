package com.example.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PlayBillingUiState(
    val isBillingReady: Boolean = false,
    val isPurchaseInProgress: Boolean = false,
    val monthlyFormattedPrice: String? = null,
    val yearlyFormattedPrice: String? = null
)

/**
 * Unwraps ContextWrapper (such as LocalizedActivityContext) safely to retrieve the host Activity
 * required by Google Play BillingClient.launchBillingFlow().
 */
fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? Activity
}

/**
 * Official Google Play Billing Library (v8) manager for Google Play Console subscriptions.
 *
 * Google Play Console Subscription Product IDs:
 * - Monthly Plan (₹99 / month):  "studio_monthly_99"
 * - Yearly Plan  (₹599 / year):  "studio_yearly_599"
 *
 * Entitlements are NEVER unlocked locally on button click; they unlock ONLY after Google Play
 * returns a PURCHASED state and the purchase is acknowledged.
 */
class PlayBillingManager private constructor(private val appContext: Context) {

    private val subscriptionManager = SubscriptionManager.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(PlayBillingUiState())
    val uiState: StateFlow<PlayBillingUiState> = _uiState.asStateFlow()

    private val _billingMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val billingMessages: SharedFlow<String> = _billingMessages.asSharedFlow()

    private val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
        _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                if (!purchases.isNullOrEmpty()) {
                    handlePurchases(purchases, isUserInitiated = true)
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                emitMessage("પેમેન્ટ રદ કરવામાં આવ્યું છે.")
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                emitMessage("તમારું Google Play સબસ્ક્રિપ્શન પહેલેથી જ એક્ટિવ છે, રિસ્ટોર કરી રહ્યા છીએ...")
                queryActiveSubscriptions()
            }
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.NETWORK_ERROR -> {
                emitMessage("ઈન્ટરનેટ અથવા Google Play સેવા ઉપલબ્ધ નથી. કૃપા કરીને ફરી પ્રયાસ કરો.")
            }
            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> {
                emitMessage("આ ડિવાઇસ પર Google Play પેમેન્ટ ઉપલબ્ધ નથી.")
            }
            else -> {
                Log.w(TAG, "Billing error ${billingResult.responseCode}: ${billingResult.debugMessage}")
                emitMessage("Google Play પેમેન્ટ પૂર્ણ થયું નથી. કૃપા કરીને ફરી પ્રયાસ કરો.")
            }
        }
    }

    private val billingClient: BillingClient = BillingClient.newBuilder(appContext)
        .setListener(purchasesUpdatedListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build()
        )
        .enableAutoServiceReconnection()
        .build()

    init {
        startConnection()
    }

    fun startConnection(onConnected: (() -> Unit)? = null) {
        if (billingClient.isReady) {
            _uiState.value = _uiState.value.copy(isBillingReady = true)
            onConnected?.invoke()
            return
        }

        try {
            billingClient.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(billingResult: BillingResult) {
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        _uiState.value = _uiState.value.copy(isBillingReady = true)
                        querySubscriptionPrices()
                        queryActiveSubscriptions()
                        onConnected?.invoke()
                    } else {
                        _uiState.value = _uiState.value.copy(isBillingReady = false)
                        Log.w(TAG, "Billing setup failed (${billingResult.responseCode}): ${billingResult.debugMessage}")
                    }
                }

                override fun onBillingServiceDisconnected() {
                    // Auto service reconnection handles reconnecting automatically on next API call
                    _uiState.value = _uiState.value.copy(isBillingReady = false)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start Google Play Billing connection: ${e.message}")
            _uiState.value = _uiState.value.copy(isBillingReady = false)
        }
    }

    /**
     * Queries live localized prices from Google Play Console for display in the subscription dialog.
     */
    fun querySubscriptionPrices() {
        val params = buildProductDetailsParams(listOf(PRODUCT_ID_MONTHLY, PRODUCT_ID_YEARLY))
        billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
            if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                Log.w(TAG, "querySubscriptionPrices failed: ${billingResult.debugMessage}")
                return@queryProductDetailsAsync
            }

            var monthlyPrice: String? = _uiState.value.monthlyFormattedPrice
            var yearlyPrice: String? = _uiState.value.yearlyFormattedPrice

            for (details in queryResult.productDetailsList) {
                val formatted = extractDisplayPrice(details)
                when (details.productId) {
                    PRODUCT_ID_MONTHLY -> if (!formatted.isNullOrBlank()) monthlyPrice = formatted
                    PRODUCT_ID_YEARLY -> if (!formatted.isNullOrBlank()) yearlyPrice = formatted
                }
            }

            _uiState.value = _uiState.value.copy(
                monthlyFormattedPrice = monthlyPrice,
                yearlyFormattedPrice = yearlyPrice
            )
        }
    }

    /**
     * Queries active Google Play subscriptions to restore purchases, acknowledge pending transitions,
     * or lock expired/cancelled Google Play subscriptions.
     */
    fun queryActiveSubscriptions() {
        if (!billingClient.isReady) {
            startConnection()
            return
        }

        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()

        billingClient.queryPurchasesAsync(params) { billingResult, purchasesList ->
            if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                Log.w(TAG, "queryActiveSubscriptions failed: ${billingResult.debugMessage}")
                return@queryPurchasesAsync
            }

            val validPurchased = purchasesList.filter { purchase ->
                purchase.purchaseState == Purchase.PurchaseState.PURCHASED &&
                    purchase.products.any { it == PRODUCT_ID_MONTHLY || it == PRODUCT_ID_YEARLY }
            }

            if (validPurchased.isNotEmpty()) {
                handlePurchases(validPurchased, isUserInitiated = false)
            } else {
                // Google Play confirmed no active subscription for this account on this device
                subscriptionManager.reconcileNoActivePlaySubscription()
            }
        }
    }

    /**
     * Launches the official Google Play Console subscription checkout sheet.
     * Queries fresh ProductDetails per Google Play best practices (never uses stale cached ProductDetails).
     */
    fun launchSubscriptionPurchase(
        activity: Activity?,
        planKey: String,
        onErrorMessage: ((String) -> Unit)? = null
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            val msg = "પેમેન્ટ સ્ક્રીન ખુલી શકી નથી. કૃપા કરીને ફરી પ્રયાસ કરો."
            emitMessage(msg)
            onErrorMessage?.invoke(msg)
            return
        }

        val productId = resolveProductId(planKey)
        if (productId == null) {
            val msg = "અમાન્ય સબસ્ક્રિપ્શન પ્લાન."
            emitMessage(msg)
            onErrorMessage?.invoke(msg)
            return
        }

        _uiState.value = _uiState.value.copy(isPurchaseInProgress = true)

        val executeFlow: () -> Unit = {
            val subsSupport = billingClient.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS)
            if (subsSupport.responseCode != BillingClient.BillingResponseCode.OK) {
                _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
                val msg = "આ ડિવાઇસનું Google Play Store સબસ્ક્રિપ્શન સપોર્ટ કરતું નથી."
                emitMessage(msg)
                onErrorMessage?.invoke(msg)
            } else {
                val params = buildProductDetailsParams(listOf(productId))
                billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
                    if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                        _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
                        val msg = "Google Play સાથે કનેક્ટ થઈ શક્યું નથી. કૃપા કરીને ઈન્ટરનેટ તપાસી ફરી પ્રયાસ કરો."
                        emitMessage(msg)
                        onErrorMessage?.invoke(msg)
                        return@queryProductDetailsAsync
                    }

                    val productDetails = queryResult.productDetailsList.firstOrNull { it.productId == productId }
                    val offerToken = productDetails?.subscriptionOfferDetails?.firstOrNull()?.offerToken

                    if (productDetails == null || offerToken.isNullOrBlank()) {
                        _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
                        val msg = "Google Play Console માં પ્લાન ($productId) હજી એક્ટિવ નથી અથવા Play Store અપડેટ નથી."
                        emitMessage(msg)
                        onErrorMessage?.invoke(msg)
                        return@queryProductDetailsAsync
                    }

                    val productDetailsParams = BillingFlowParams.ProductDetailsParams.newBuilder()
                        .setProductDetails(productDetails)
                        .setOfferToken(offerToken)
                        .build()

                    val flowParams = BillingFlowParams.newBuilder()
                        .setProductDetailsParamsList(listOf(productDetailsParams))
                        .build()

                    mainHandler.post {
                        val launchResult = billingClient.launchBillingFlow(activity, flowParams)
                        if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                            _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
                            if (launchResult.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
                                emitMessage("આ પ્લાન પહેલેથી જ ખરીદેલો છે, રિસ્ટોર કરી રહ્યા છીએ...")
                                queryActiveSubscriptions()
                            } else {
                                val msg = "Google Play પેમેન્ટ શરૂ થઈ શક્યું નથી (Code: ${launchResult.responseCode})."
                                emitMessage(msg)
                                onErrorMessage?.invoke(msg)
                            }
                        }
                    }
                }
            }
        }

        if (billingClient.isReady) {
            executeFlow()
        } else {
            startConnection(onConnected = executeFlow)
            // Timeout safeguard if Play Store cannot connect on devices without Play Services
            mainHandler.postDelayed({
                if (_uiState.value.isPurchaseInProgress && !billingClient.isReady) {
                    _uiState.value = _uiState.value.copy(isPurchaseInProgress = false)
                    val msg = "Google Play Store કનેક્ટ થયું નથી. કૃપા કરીને Play Store લૉગિન અને ઈન્ટરનેટ ચકાસો."
                    emitMessage(msg)
                    onErrorMessage?.invoke(msg)
                }
            }, 6000L)
        }
    }

    private fun handlePurchases(purchases: List<Purchase>, isUserInitiated: Boolean) {
        for (purchase in purchases) {
            when (purchase.purchaseState) {
                Purchase.PurchaseState.PURCHASED -> {
                    val matchedProductId = purchase.products.firstOrNull {
                        it == PRODUCT_ID_MONTHLY || it == PRODUCT_ID_YEARLY
                    } ?: continue

                    if (!purchase.isAcknowledged) {
                        val ackParams = AcknowledgePurchaseParams.newBuilder()
                            .setPurchaseToken(purchase.purchaseToken)
                            .build()
                        billingClient.acknowledgePurchase(ackParams) { ackResult ->
                            if (ackResult.responseCode == BillingClient.BillingResponseCode.OK) {
                                grantEntitlement(matchedProductId, purchase, isUserInitiated)
                            } else {
                                Log.e(TAG, "Acknowledge failed (${ackResult.responseCode}): ${ackResult.debugMessage}")
                                if (isUserInitiated) {
                                    emitMessage("પેમેન્ટ કન્ફર્મ કરવામાં થોડો સમય લાગી રહ્યો છે, કૃપા કરીને ફરી એપ ખોલો.")
                                }
                            }
                        }
                    } else {
                        grantEntitlement(matchedProductId, purchase, isUserInitiated)
                    }
                }

                Purchase.PurchaseState.PENDING -> {
                    // Per Google Play policy: do NOT grant entitlement or acknowledge while PENDING
                    if (isUserInitiated) {
                        emitMessage("તમારું પેમેન્ટ પેન્ડિંગ છે. Google Play તરફથી કન્ફર્મ થતાં જ પ્લાન આપમેળે અનલૉક થઈ જશે.")
                    }
                }

                else -> {
                    // Unspecified state - do not grant entitlement
                }
            }
        }
    }

    private fun grantEntitlement(productId: String, purchase: Purchase, notifyUser: Boolean) {
        subscriptionManager.activateVerifiedGooglePlaySubscription(
            productId = productId,
            purchaseTimeMillis = purchase.purchaseTime,
            orderId = purchase.orderId
        )
        if (notifyUser) {
            emitMessage("Google Play પેમેન્ટ સફળ! તમારું સબસ્ક્રિપ્શન અનલૉક થઈ ગયું છે 🎉")
        }
    }

    private fun buildProductDetailsParams(productIds: List<String>): QueryProductDetailsParams {
        val products = productIds.map { id ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        }
        return QueryProductDetailsParams.newBuilder()
            .setProductList(products)
            .build()
    }

    private fun extractDisplayPrice(details: ProductDetails): String? {
        val phase = details.subscriptionOfferDetails
            ?.firstOrNull()
            ?.pricingPhases
            ?.pricingPhaseList
            ?.lastOrNull()
        return phase?.formattedPrice
    }

    private fun emitMessage(message: String) {
        scope.launch {
            _billingMessages.emit(message)
        }
    }

    companion object {
        private const val TAG = "PlayBillingManager"

        const val PRODUCT_ID_MONTHLY = "studio_monthly_99"
        const val PRODUCT_ID_YEARLY = "studio_yearly_599"

        fun resolveProductId(planKey: String): String? {
            return when (planKey.trim().lowercase()) {
                "monthly", PRODUCT_ID_MONTHLY -> PRODUCT_ID_MONTHLY
                "yearly", PRODUCT_ID_YEARLY -> PRODUCT_ID_YEARLY
                else -> null
            }
        }

        fun durationMillisForProduct(productId: String): Long {
            return when (productId) {
                PRODUCT_ID_YEARLY -> SubscriptionManager.ONE_YEAR_MILLIS
                else -> SubscriptionManager.ONE_MONTH_MILLIS
            }
        }

        @Volatile
        private var instance: PlayBillingManager? = null

        fun getInstance(context: Context): PlayBillingManager {
            return instance ?: synchronized(this) {
                instance ?: PlayBillingManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
