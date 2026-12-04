package io.github.xiaotong6666.maihoku.features.aipro

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import io.github.xiaotong6666.maihoku.R
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProOfferSnapshot
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPlanAException
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPlanAMessage
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPlanAPolicy
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPlanAState
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPlanAStateStore
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProPurchaseSnapshot
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProTrial
import io.github.xiaotong6666.maihoku.features.aipro.logic.AiProTrialCatalog
import io.github.xiaotong6666.maihoku.features.googleone.billing.OfferPhase
import io.github.xiaotong6666.maihoku.hook.ModuleResources
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.round
import io.github.xiaotong6666.maihoku.MaiHokuLog as Log

/**
 * AI Pro trial stacking and Plan A, ported from the supplied Frida scripts.
 *
 * TODO(port): the host-side adb/frida-server bootstrap and the external
 * `module_910.apk` DexClassLoader are not needed inside LSPosed. Billing 9.1.0
 * is linked directly and Play Billing replaces the Frida bridge.
 */
internal class AiProBillingSession(activity: Activity) {
    private val activityRef = WeakReference(activity)
    private val planState = AiProPlanAStateStore(activity.applicationContext)
    private var client: BillingClient? = null
    private var progressDialog: AlertDialog? = null
    private var pendingPlanA: PendingPlanA? = null
    private var lastProducts: Map<String, ProductDetails> = emptyMap()

    @Volatile private var requestId = 0

    @Volatile private var closed = false
    private var connectionWatchdog: Runnable? = null
    private var verifyingPlanA = false

    private val uiHandler = Handler(Looper.getMainLooper())

    private data class PendingPlanA(
        val stage: String,
        val message: AiProPlanAMessage,
    )

    fun showMenu() {
        val activity = activityRef.get() ?: return
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val entries = arrayOf(
            text(activity, R.string.aipro_menu_direct),
            text(activity, R.string.aipro_menu_scan),
            text(activity, R.string.aipro_menu_status),
            text(activity, R.string.aipro_menu_plan_a),
            text(activity, R.string.aipro_menu_play_subscriptions),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_menu_title))
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> showDirectSkuPicker()
                    1 -> scanTrials()
                    2 -> showStatus()
                    3 -> showPlanAMenu()
                    4 -> openPlaySubscriptions(activity)
                }
            }
            .setNegativeButton(text(activity, R.string.aipro_close), null)
            .show()
    }

    private fun showDirectSkuPicker() {
        val activity = activityRef.get() ?: return
        val skus = AiProTrialCatalog.candidateSkus.toTypedArray()
        val selected = BooleanArray(skus.size)
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_direct_title))
            .setMessage(text(activity, R.string.aipro_direct_hint))
            .setMultiChoiceItems(skus, selected) { _, index, checked -> selected[index] = checked }
            .setPositiveButton(text(activity, R.string.aipro_direct_checkout)) { _, _ ->
                val picked = skus.filterIndexed { index, _ -> selected[index] }
                if (picked.isEmpty()) {
                    toast(R.string.aipro_direct_none)
                } else {
                    queryDirectOffers(picked)
                }
            }
            .setNegativeButton(text(activity, R.string.aipro_cancel), null)
            .show()
    }

    private fun queryDirectOffers(productIds: List<String>) {
        startBilling(R.string.aipro_querying) { billing, id ->
            showProgress(R.string.aipro_direct_progress_title)
            queryProducts(billing, id, productIds, { products ->
                dismissProgress()
                lastProducts = lastProducts + products.associateBy { it.productId }
                val offers = products.flatMap { product ->
                    product.subscriptionOfferDetails.orEmpty().map { offer -> product to offer }
                }
                showDirectOffers(offers)
            }, { code, message ->
                dismissProgress()
                toast(R.string.aipro_query_failed, code, message)
            })
        }
    }

    private fun showDirectOffers(offers: List<Pair<ProductDetails, ProductDetails.SubscriptionOfferDetails>>) {
        val activity = activityRef.get() ?: return
        if (offers.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.aipro_direct_title))
                .setMessage(text(activity, R.string.aipro_direct_empty))
                .setPositiveButton(text(activity, R.string.aipro_ok), null)
                .show()
            return
        }
        val labels = offers.map { (product, offer) ->
            val phase = offer.pricingPhases.pricingPhaseList.firstOrNull()
            text(
                activity,
                R.string.aipro_offer_row,
                product.productId,
                offer.offerId ?: offer.basePlanId ?: "-",
                phase?.billingPeriod ?: "-",
                phase?.formattedPrice ?: "-",
            )
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_direct_title))
            .setItems(labels) { _, index ->
                val (product, offer) = offers[index]
                launchOffer(product, offer.offerToken)
            }
            .setNegativeButton(text(activity, R.string.aipro_close), null)
            .show()
    }

    private fun launchOffer(product: ProductDetails, offerToken: String) {
        val activity = activityRef.get() ?: return
        val billing = client ?: run {
            toast(R.string.aipro_connection_lost)
            return
        }
        try {
            val params = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(
                    listOf(
                        BillingFlowParams.ProductDetailsParams.newBuilder()
                            .setProductDetails(product)
                            .setOfferToken(offerToken)
                            .build(),
                    ),
                )
                .build()
            val result = billing.launchBillingFlow(activity, params)
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                toast(R.string.aipro_checkout_opened)
            } else {
                toast(R.string.aipro_checkout_failed, result.responseCode, result.debugMessage)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "AI Pro direct checkout failed", error)
            toast(R.string.aipro_checkout_failed, BillingClient.BillingResponseCode.ERROR, error.javaClass.simpleName)
        }
    }

    private fun scanTrials() {
        startBilling(R.string.aipro_querying) { billing, id ->
            showProgress(R.string.aipro_scan_progress_title)
            queryProducts(billing, id, AiProTrialCatalog.candidateSkus, { products ->
                dismissProgress()
                lastProducts = products.associateBy { it.productId }
                val trials = AiProTrialCatalog.select(offerSnapshots(products))
                showTrials(trials)
            }, { code, message ->
                dismissProgress()
                toast(R.string.aipro_query_failed, code, message)
            })
        }
    }

    private fun showTrials(trials: List<AiProTrial>) {
        val activity = activityRef.get() ?: return
        if (trials.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(text(activity, R.string.aipro_trials_title))
                .setMessage(text(activity, R.string.aipro_scan_empty))
                .setPositiveButton(text(activity, R.string.aipro_ok), null)
                .show()
            return
        }
        val labels = trials.map {
            text(
                activity,
                R.string.aipro_trial_row,
                it.productId,
                it.offerId,
                monthsLabel(activity, it.months),
            )
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_trials_title))
            .setMessage(text(activity, R.string.aipro_trials_summary, trials.size))
            .setItems(labels) { _, index -> showTrialDetail(trials[index]) }
            .setPositiveButton(text(activity, R.string.aipro_stack_all)) { _, _ ->
                confirmStack(trials)
            }
            .setNegativeButton(text(activity, R.string.aipro_close), null)
            .show()
    }

    private fun showTrialDetail(trial: AiProTrial) {
        val activity = activityRef.get() ?: return
        AlertDialog.Builder(activity)
            .setTitle(trial.productId)
            .setMessage(
                text(
                    activity,
                    R.string.aipro_trial_detail,
                    trial.offerId,
                    trial.period,
                    monthsLabel(activity, trial.months),
                ),
            )
            .setPositiveButton(text(activity, R.string.aipro_ok), null)
            .show()
    }

    private fun confirmStack(trials: List<AiProTrial>) {
        val activity = activityRef.get() ?: return
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_stack_confirm_title))
            .setMessage(text(activity, R.string.aipro_stack_confirm_message, trials.size))
            .setNegativeButton(text(activity, R.string.aipro_cancel), null)
            .setPositiveButton(text(activity, R.string.aipro_open_checkout)) { _, _ ->
                launchTrials(trials)
            }
            .show()
    }

    private fun launchTrials(trials: List<AiProTrial>) {
        val activity = activityRef.get() ?: return
        val billing = client ?: run {
            toast(R.string.aipro_connection_lost)
            return
        }
        val entries = trials.mapNotNull { trial ->
            val product = lastProducts[trial.productId] ?: return@mapNotNull null
            BillingFlowParams.ProductDetailsParams.newBuilder()
                .setProductDetails(product)
                .setOfferToken(trial.offerToken)
                .build()
        }
        if (entries.size != trials.size) {
            toast(R.string.aipro_product_missing)
            return
        }
        try {
            val params = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(entries)
                .build()
            val result = billing.launchBillingFlow(activity, params)
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                toast(R.string.aipro_checkout_opened)
            } else {
                toast(R.string.aipro_checkout_failed, result.responseCode, result.debugMessage)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "AI Pro trial checkout failed", error)
            toast(R.string.aipro_checkout_failed, BillingClient.BillingResponseCode.ERROR, error.javaClass.simpleName)
        }
    }

    private fun showStatus() {
        startBilling(R.string.aipro_querying) { billing, id ->
            queryPurchases(billing, id, { purchases ->
                val activity = activityRef.get() ?: return@queryPurchases
                val active = purchases.any { purchase ->
                    purchase.products.any { product ->
                        product.contains(".ai") || product.contains("gemini") || product.contains("ultra")
                    }
                }
                val body = if (purchases.isEmpty()) {
                    text(activity, R.string.aipro_status_empty)
                } else {
                    purchases.joinToString("\n\n") { purchase ->
                        text(
                            activity,
                            R.string.aipro_status_item,
                            purchase.products.joinToString(", ").ifBlank { "-" },
                            purchase.purchaseState,
                            purchase.isAcknowledged,
                            purchase.isAutoRenewing,
                        )
                    }
                }
                AlertDialog.Builder(activity)
                    .setTitle(text(activity, R.string.aipro_status_title))
                    .setMessage(
                        text(
                            activity,
                            if (active) R.string.aipro_status_summary_active else R.string.aipro_status_summary_inactive,
                        ) + "\n\n" + body,
                    )
                    .setPositiveButton(text(activity, R.string.aipro_ok), null)
                    .show()
            }, { code, message ->
                toast(R.string.aipro_query_failed, code, message)
            })
        }
    }

    private fun showPlanAMenu() {
        val activity = activityRef.get() ?: return
        val state = planState.load()
        val entries = arrayOf(
            text(activity, R.string.aipro_plan_stage1),
            text(activity, R.string.aipro_plan_stage2),
            text(activity, R.string.aipro_plan_stage3),
            text(activity, R.string.aipro_plan_verify),
            text(activity, R.string.aipro_plan_reset),
        )
        AlertDialog.Builder(activity)
            .setTitle(text(activity, R.string.aipro_plan_title))
            .setMessage(
                text(
                    activity,
                    R.string.aipro_plan_state,
                    state.lastStage.ifBlank { "-" },
                    state.products.joinToString(", ").ifBlank { "-" },
                ),
            )
            .setItems(entries) { _, index ->
                when (index) {
                    0 -> launchPlanA(AiProPlanAPolicy.STAGE_INITIAL)

                    1 -> launchPlanA(AiProPlanAPolicy.STAGE_ADD_ULTRA)

                    2 -> launchPlanA(AiProPlanAPolicy.STAGE_STRIP_BASE)

                    3 -> verifyPlanAFromMenu()

                    4 -> {
                        planState.reset()
                        toast(R.string.aipro_plan_reset_done)
                    }
                }
            }
            .setNegativeButton(text(activity, R.string.aipro_close), null)
            .show()
    }

    private fun launchPlanA(stage: String) {
        val activity = activityRef.get() ?: return
        val state = planState.load()
        try {
            AiProPlanAPolicy.validateStage(stage, state)
        } catch (error: AiProPlanAException) {
            toast(planErrorMessage(error.reason))
            return
        }
        val skus = AiProPlanAPolicy.productsForQuery(stage)
        startBilling(R.string.aipro_querying) { billing, id ->
            showProgress(R.string.aipro_plan_title)
            queryProducts(billing, id, skus, { products ->
                dismissProgress()
                lastProducts = products.associateBy { it.productId }
                val message = try {
                    AiProPlanAPolicy.buildMessage(stage, offerSnapshots(products), state)
                } catch (error: AiProPlanAException) {
                    toast(planErrorMessage(error.reason))
                    return@queryProducts
                }
                pendingPlanA = PendingPlanA(stage, message)
                launchPlanAFlow(billing, message)
            }, { code, message ->
                dismissProgress()
                toast(R.string.aipro_query_failed, code, message)
            })
        }
    }

    private fun launchPlanAFlow(billing: BillingClient, message: AiProPlanAMessage) {
        val activity = activityRef.get() ?: return
        try {
            val entries = message.items.map { item ->
                val product = lastProducts[item.productId] ?: run {
                    toast(R.string.aipro_product_missing)
                    pendingPlanA = null
                    return
                }
                val builder = BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(product)
                if (item.keep) {
                    val replacement = BillingFlowParams.ProductDetailsParams
                        .SubscriptionProductReplacementParams.newBuilder()
                        .setOldProductId(item.productId)
                        .setReplacementMode(
                            BillingFlowParams.ProductDetailsParams
                                .SubscriptionProductReplacementParams.ReplacementMode.KEEP_EXISTING,
                        )
                        .build()
                    builder.setSubscriptionProductReplacementParams(replacement)
                } else {
                    builder.setOfferToken(item.offerToken)
                    if (item.replaceFrom != null) {
                        val replacement = BillingFlowParams.ProductDetailsParams
                            .SubscriptionProductReplacementParams.newBuilder()
                            .setOldProductId(item.replaceFrom)
                            .setReplacementMode(item.replacementMode)
                            .build()
                        builder.setSubscriptionProductReplacementParams(replacement)
                    }
                }
                builder.build()
            }
            val flow = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(entries)
            if (message.oldToken.isNotBlank()) {
                flow.setSubscriptionUpdateParams(
                    BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                        .setOldPurchaseToken(message.oldToken)
                        .build(),
                )
            }
            val result = billing.launchBillingFlow(activity, flow.build())
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                toast(R.string.aipro_checkout_opened)
            } else {
                pendingPlanA = null
                toast(R.string.aipro_checkout_failed, result.responseCode, result.debugMessage)
            }
        } catch (error: Throwable) {
            pendingPlanA = null
            Log.e(TAG, "AI Pro Plan A checkout failed", error)
            toast(R.string.aipro_checkout_failed, BillingClient.BillingResponseCode.ERROR, error.javaClass.simpleName)
        }
    }

    private fun verifyPlanAFromMenu() {
        val state = planState.load()
        val stage = state.lastStage.ifBlank {
            toast(R.string.aipro_plan_invalid_state)
            return
        }
        pendingPlanA = null
        verifyPlanA(stage, 0)
    }

    private fun verifyPlanA(stage: String, attempt: Int) {
        if (verifyingPlanA) return
        val billing = client ?: return
        val state = planState.load()
        val expected = when (stage) {
            AiProPlanAPolicy.STAGE_INITIAL -> setOf(AiProPlanAPolicy.BASE_SKU, AiProPlanAPolicy.GMAIL_SKU)
            AiProPlanAPolicy.STAGE_ADD_ULTRA -> setOf(AiProPlanAPolicy.BASE_SKU, AiProPlanAPolicy.ULTRA_SKU)
            AiProPlanAPolicy.STAGE_STRIP_BASE -> setOf(AiProPlanAPolicy.ULTRA_SKU)
            else -> return
        }
        val previousToken = if (stage == AiProPlanAPolicy.STAGE_INITIAL) "" else state.latestToken
        verifyingPlanA = true
        queryPurchases(billing, requestId, { purchases ->
            verifyingPlanA = false
            val snapshots = purchases.map { purchase ->
                AiProPurchaseSnapshot(
                    products = purchase.products.toSet(),
                    token = purchase.purchaseToken,
                    purchaseTime = purchase.purchaseTime,
                    purchaseState = purchase.purchaseState,
                )
            }
            val selected = if (stage == AiProPlanAPolicy.STAGE_STRIP_BASE) {
                AiProPlanAPolicy.selectStripBasePurchase(snapshots, previousToken)
            } else {
                AiProPlanAPolicy.selectStagePurchase(snapshots, expected, previousToken)
            }
            if (selected != null) {
                val offerTokens = pendingPlanA?.takeIf { it.stage == stage }
                    ?.message?.items?.associate { it.productId to it.offerToken }
                    .orEmpty()
                planState.record(selected, offerTokens, stage)
                pendingPlanA = null
                toast(R.string.aipro_plan_verified)
            } else if (attempt < VERIFY_RETRIES) {
                uiHandler.postDelayed({ verifyPlanA(stage, attempt + 1) }, VERIFY_RETRY_DELAY_MS)
            } else {
                pendingPlanA = null
                toast(R.string.aipro_plan_not_verified)
            }
        }, { code, message ->
            verifyingPlanA = false
            toast(R.string.aipro_query_failed, code, message)
        })
    }

    private fun startBilling(notice: Int, onReady: (BillingClient, Int) -> Unit) {
        if (closed) return
        val activity = activityRef.get() ?: return
        requestId += 1
        val current = requestId
        client?.endConnection()
        client = null
        connectionWatchdog?.let(uiHandler::removeCallbacks)
        connectionWatchdog = null
        toast(notice)
        Log.i(TAG, "Connecting Play Billing, request=$current")
        try {
            val billing = BillingClient.newBuilder(activity.applicationContext)
                .setListener(
                    PurchasesUpdatedListener { result, purchases ->
                        onPurchasesUpdated(current, result, purchases)
                    },
                )
                .enablePendingPurchases(
                    PendingPurchasesParams.newBuilder().enableOneTimeProducts().build(),
                )
                .build()
            client = billing
            val watchdog = Runnable {
                if (!isCurrent(current) || client !== billing) return@Runnable
                Log.w(TAG, "Play Billing setup timed out, request=$current")
                toast(R.string.aipro_connection_timeout)
            }
            connectionWatchdog = watchdog
            uiHandler.postDelayed(watchdog, CONNECTION_TIMEOUT_MS)
            billing.startConnection(
                object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) {
                        if (!isCurrent(current)) return
                        uiHandler.removeCallbacks(watchdog)
                        connectionWatchdog = null
                        Log.i(
                            TAG,
                            "Play Billing setup finished: ${result.responseCode} ${result.debugMessage}",
                        )
                        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                            onReady(billing, current)
                        } else {
                            toast(R.string.aipro_connection_failed, result.responseCode, result.debugMessage)
                        }
                    }

                    override fun onBillingServiceDisconnected() {
                        uiHandler.removeCallbacks(watchdog)
                        connectionWatchdog = null
                        if (isCurrent(current)) toast(R.string.aipro_connection_lost)
                    }
                },
            )
        } catch (error: Throwable) {
            Log.e(TAG, "AI Pro billing initialization failed", error)
            toast(R.string.aipro_init_failed, error.javaClass.simpleName)
        }
    }

    private fun onPurchasesUpdated(id: Int, result: BillingResult, purchases: List<Purchase>?) {
        if (!isCurrent(id)) return
        val pending = pendingPlanA
        if (pending != null) {
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                verifyPlanA(pending.stage, 0)
            } else if (result.responseCode != BillingClient.BillingResponseCode.USER_CANCELED) {
                pendingPlanA = null
                toast(R.string.aipro_checkout_failed, result.responseCode, result.debugMessage)
            }
            return
        }
        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
            toast(R.string.aipro_purchase_callback)
        }
    }

    private fun queryProducts(
        billing: BillingClient,
        id: Int,
        productIds: List<String>,
        onComplete: (List<ProductDetails>) -> Unit,
        onError: (Int, String) -> Unit,
    ) {
        val batches = productIds.distinct().chunked(QUERY_BATCH_SIZE)
        val found = LinkedHashMap<String, ProductDetails>()
        var index = 0
        fun next() {
            if (!isCurrent(id) || client !== billing) return
            if (index >= batches.size) {
                onComplete(found.values.toList())
                return
            }
            val batch = batches[index++]
            val finished = AtomicBoolean(false)
            val watchdog = Runnable {
                if (!finished.compareAndSet(false, true)) return@Runnable
                if (isCurrent(id) && client === billing) onError(BillingClient.BillingResponseCode.SERVICE_TIMEOUT, "")
            }
            uiHandler.postDelayed(watchdog, QUERY_TIMEOUT_MS)
            try {
                val products = batch.map { sku ->
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(sku)
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build()
                }
                val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
                billing.queryProductDetailsAsync(
                    params,
                    ProductDetailsResponseListener { result, details ->
                        uiHandler.post {
                            if (!finished.compareAndSet(false, true)) return@post
                            uiHandler.removeCallbacks(watchdog)
                            if (!isCurrent(id) || client !== billing) return@post
                            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                                onError(result.responseCode, result.debugMessage)
                            } else {
                                details.productDetailsList.orEmpty().forEach { found[it.productId] = it }
                                next()
                            }
                        }
                    },
                )
            } catch (error: Throwable) {
                if (finished.compareAndSet(false, true)) {
                    uiHandler.removeCallbacks(watchdog)
                    Log.w(TAG, "AI Pro product query failed", error)
                    onError(BillingClient.BillingResponseCode.ERROR, error.javaClass.simpleName)
                }
            }
        }
        next()
    }

    private fun queryPurchases(
        billing: BillingClient,
        id: Int,
        onComplete: (List<Purchase>) -> Unit,
        onError: (Int, String) -> Unit,
    ) {
        try {
            billing.queryPurchasesAsync(
                QueryPurchasesParams.newBuilder()
                    .setProductType(BillingClient.ProductType.SUBS)
                    .build(),
                PurchasesResponseListener { result, purchases ->
                    uiHandler.post {
                        if (!isCurrent(id) || client !== billing) return@post
                        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                            onComplete(purchases)
                        } else {
                            onError(result.responseCode, result.debugMessage)
                        }
                    }
                },
            )
        } catch (error: Throwable) {
            Log.w(TAG, "AI Pro purchase query failed", error)
            onError(BillingClient.BillingResponseCode.ERROR, error.javaClass.simpleName)
        }
    }

    private fun showProgress(title: Int) {
        val activity = activityRef.get() ?: return
        dismissProgress()
        progressDialog = AlertDialog.Builder(activity)
            .setTitle(text(activity, title))
            .setMessage(text(activity, R.string.aipro_scan_progress))
            .setNegativeButton(text(activity, R.string.aipro_stop)) { _, _ -> stopBilling() }
            .setOnCancelListener { stopBilling() }
            .show()
    }

    private fun dismissProgress() {
        progressDialog?.dismiss()
        progressDialog = null
    }

    private fun stopBilling() {
        requestId += 1
        pendingPlanA = null
        verifyingPlanA = false
        connectionWatchdog?.let(uiHandler::removeCallbacks)
        connectionWatchdog = null
        client?.endConnection()
        client = null
        dismissProgress()
        toast(R.string.aipro_query_stopped)
    }

    private fun openPlaySubscriptions(activity: Activity) {
        try {
            activity.startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/account/subscriptions"),
                ),
            )
        } catch (error: Exception) {
            Log.w(TAG, "Unable to open Play subscription management", error)
            toast(R.string.aipro_play_subscriptions_failed)
        }
    }

    private fun offerSnapshots(products: List<ProductDetails>): List<AiProOfferSnapshot> = products.flatMap { product ->
        product.subscriptionOfferDetails.orEmpty().map { offer ->
            AiProOfferSnapshot(
                productId = product.productId,
                offerId = offer.offerId ?: offer.basePlanId ?: "",
                offerToken = offer.offerToken,
                phases = offer.pricingPhases.pricingPhaseList.map {
                    OfferPhase(it.priceAmountMicros, it.formattedPrice, it.billingPeriod, it.billingCycleCount)
                },
            )
        }
    }

    private fun monthsLabel(activity: Activity, months: Double): String {
        val rounded = round(months)
        return if (abs(months - rounded) < 0.01) {
            text(activity, R.string.aipro_months, rounded.toInt())
        } else {
            text(activity, R.string.aipro_months_decimal, String.format(Locale.US, "%.1f", months))
        }
    }

    private fun planErrorMessage(reason: AiProPlanAException.Reason): Int = when (reason) {
        AiProPlanAException.Reason.MISSING_OFFER -> R.string.aipro_plan_missing_offer
        AiProPlanAException.Reason.INVALID_STATE -> R.string.aipro_plan_invalid_state
    }

    private fun isCurrent(id: Int): Boolean = !closed && id == requestId

    private fun text(activity: Activity, resourceId: Int, vararg arguments: Any): String = ModuleResources.text(activity, resourceId, *arguments)

    private fun toast(resourceId: Int, vararg arguments: Any) {
        val activity = activityRef.get() ?: return
        activity.runOnUiThread {
            if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, text(activity, resourceId, *arguments), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun close() {
        closed = true
        requestId += 1
        pendingPlanA = null
        verifyingPlanA = false
        connectionWatchdog?.let(uiHandler::removeCallbacks)
        connectionWatchdog = null
        dismissProgress()
        client?.endConnection()
        client = null
        activityRef.clear()
    }

    private companion object {
        const val TAG = "AiPro"
        const val QUERY_BATCH_SIZE = 20
        const val QUERY_TIMEOUT_MS = 20_000L
        const val CONNECTION_TIMEOUT_MS = 15_000L
        const val VERIFY_RETRIES = 5
        const val VERIFY_RETRY_DELAY_MS = 2_000L
    }
}
