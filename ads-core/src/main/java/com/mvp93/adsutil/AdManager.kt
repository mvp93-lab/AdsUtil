package com.mvp93.adsutil

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAd
import com.google.android.libraries.ads.mobile.sdk.appopen.AppOpenAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.banner.AdSize
import com.google.android.libraries.ads.mobile.sdk.banner.AdView
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAd
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.ExperimentalApi
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAd
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAd
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoader
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdLoaderCallback
import com.google.android.libraries.ads.mobile.sdk.nativead.NativeAdRequest
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAd
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAdOptions
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAdPosition
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAdPresentationScope
import com.google.android.libraries.ads.mobile.sdk.pip.PictureInPictureAdRequest
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardItem
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAd
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdEventCallback
import com.google.android.ump.UserMessagingPlatform
import com.mvp93.adsutil.utils.AdsConstants
import com.mvp93.adsutil.utils.findActivity
import com.mvp93.adsutil.utils.isDebug
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

@OptIn(ExperimentalApi::class)
object AdManager {
    enum class InitializationStatus {
        NOT_STARTED,
        INITIALIZED,
        BLOCKED_OR_FAILED
    }

    internal const val APP_OPEN_AD_EXPIRATION_MS = 4 * 60 * 60 * 1000L
    internal const val INIT_WAIT_TIMEOUT_MS = 5000L

    private data class CachedAppOpenAd(
        val ad: AppOpenAd,
        val loadedAtMs: Long
    )

    private data class CachedBanner(
        val adView: AdView,
        val requestedAdUnitId: String,
        val adSize: AdSize
    )

    private data class CachedNativeAd(
        val ad: NativeAd,
        val requestedAdUnitId: String
    )

    private val interstitialCache = ConcurrentHashMap<String, InterstitialAd>()
    private val interstitialLoads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val bannerCache = ConcurrentHashMap<String, CachedBanner>()
    private val nativeAdCache = ConcurrentHashMap<String, CachedNativeAd>()
    private val nativeAdLoads = ConcurrentHashMap<String, CompletableDeferred<NativeLoadOutcome<NativeAd>>>()
    private val rewardedCache = ConcurrentHashMap<String, RewardedAd>()
    private val rewardedLoads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pipCache = ConcurrentHashMap<String, PictureInPictureAd>()
    private val pipLoads = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pipObservers = ConcurrentHashMap<String, Pair<WeakReference<LifecycleOwner>, LifecycleEventObserver>>()
    private val appOpenAdCache = AtomicReference<CachedAppOpenAd?>(null)
    private val appOpenLoadMutex = Mutex()
    internal var clockMs: () -> Long = System::currentTimeMillis

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val initMutex = Mutex()

    private val _isAdsEnabled = MutableStateFlow(true)
    val isAdsEnabled = _isAdsEnabled.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized = _isInitialized.asStateFlow()

    private val _initializationStatus = MutableStateFlow(InitializationStatus.NOT_STARTED)
    val initializationStatus = _initializationStatus.asStateFlow()

    fun setAdsEnabled(enabled: Boolean) {
        _isAdsEnabled.value = enabled
        if (!enabled) {
            val bannersToDestroy = bannerCache.values.map { it.adView }
            bannerCache.clear()
            destroyAdViewsOnMain(bannersToDestroy)
            val pipsToDestroy = pipCache.values.toList()
            pipCache.clear()
            pipObservers.keys.toList().forEach { detachPipObserver(it) }
            destroyPipAdsOnMain(pipsToDestroy)
            val nativesToDestroy = nativeAdCache.values.map { it.ad }.distinct()
            nativeAdCache.clear()
            destroyNativeAdsOnMain(nativesToDestroy)
            interstitialCache.clear()
            rewardedCache.clear()
            appOpenAdCache.set(null)
            AdPreloaderManager.stopAll()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            scope.launch { block() }
        }
    }

    private fun destroyAdViewsOnMain(adViews: List<AdView>) {
        if (adViews.isEmpty()) return
        runOnMain { adViews.forEach { it.destroy() } }
    }

    private fun destroyNativeAdsOnMain(nativeAds: List<NativeAd>) {
        if (nativeAds.isEmpty()) return
        runOnMain { nativeAds.forEach { it.destroy() } }
    }

    private fun detachPipObserver(adUnitId: String) {
        pipObservers.remove(adUnitId)?.let { (ownerRef, observer) ->
            ownerRef.get()?.let { owner ->
                runOnMain { owner.lifecycle.removeObserver(observer) }
            }
        }
    }

    private fun destroyPipAdsOnMain(pipAds: List<PictureInPictureAd>) {
        if (pipAds.isEmpty()) return
        runOnMain {
            pipAds.forEach {
                it.adEventCallback = null
                it.hide()
                it.destroy()
            }
        }
    }

    fun destroyBanner(key: String) {
        bannerCache.remove(key)?.let { cached ->
            destroyAdViewsOnMain(listOf(cached.adView))
        }
    }

    fun destroyNativeAd(screenTag: String) {
        nativeAdCache.remove(screenTag)?.let { cached ->
            destroyNativeAdsOnMain(listOf(cached.ad))
        }
    }

    fun getCachedNativeAd(screenTag: String): NativeAd? = nativeAdCache[screenTag]?.ad

    fun getCachedNativeAd(screenTag: String, adUnitId: String): NativeAd? =
        nativeAdCache[screenTag]?.takeIf { it.requestedAdUnitId == adUnitId }?.ad

    suspend fun initialize(context: Context, appId: String) {
        if (_isInitialized.value) return

        initMutex.withLock {
            if (_isInitialized.value) return

            val appContext = context.applicationContext
            // Final safety check for GDPR
            val consentInformation = UserMessagingPlatform.getConsentInformation(appContext)
            val status = consentInformation.consentStatus
            val canAds = consentInformation.canRequestAds()

            Log.d("AdManager", "Initialization attempt. Status: $status, canRequestAds: $canAds")

            if (!canAds) {
                Log.e("AdManager", "ABORTING initialization: SDK says we cannot request ads.")
                _initializationStatus.value = InitializationStatus.BLOCKED_OR_FAILED
                return
            }

            val finalAppId = if (appContext.isDebug()) AdsConstants.ADS_APP_TEST_ID else appId
            Log.d("AdManager", "Calling MobileAds.initialize with ID: $finalAppId")
            try {
                val config = InitializationConfig.Builder(finalAppId).build()
                MobileAds.initialize(appContext, config)
                _isInitialized.value = true
                _initializationStatus.value = InitializationStatus.INITIALIZED
                Log.d("AdManager", "MobileAds Next-Gen initialized successfully")
            } catch (e: Exception) {
                _initializationStatus.value = InitializationStatus.BLOCKED_OR_FAILED
                Log.e("AdManager", "MobileAds Next-Gen initialization failed", e)
            }
        }
    }

    private suspend fun awaitInitialization(): Boolean {
        if (!_isInitialized.value && _initializationStatus.value != InitializationStatus.BLOCKED_OR_FAILED) {
            withTimeoutOrNull(INIT_WAIT_TIMEOUT_MS) {
                _initializationStatus.first { it != InitializationStatus.NOT_STARTED }
            }
        }
        return _isInitialized.value
    }

    private suspend fun canLoadAd(tag: String): Boolean {
        if (!awaitInitialization()) {
            Log.e("AdManager", "Aborting $tag load: AdManager is not initialized.")
            return false
        }
        if (!_isAdsEnabled.value) {
            Log.d("AdManager", "Aborting $tag load: Ads are disabled.")
            return false
        }
        return true
    }

    private fun invokeOnUiThread(activity: Activity?, callback: (() -> Unit)?) {
        if (callback == null) return
        if (activity != null && !activity.isDestroyed) {
            activity.runOnUiThread { callback() }
        } else if (Looper.myLooper() == Looper.getMainLooper()) {
            callback()
        } else {
            scope.launch { callback() }
        }
    }

    private fun Activity.isUsableForAd(): Boolean = !isFinishing && !isDestroyed

    internal fun resolveBannerTestAdUnitId(adSize: AdSize): String {
        val isAdaptive = adSize.isAnchoredAdaptiveBanner ||
            adSize.isInlineAdaptiveBanner ||
            adSize.isLargeAnchoredAdaptiveBanner
        return if (isAdaptive) {
            AdsConstants.ADS_ADAPTIVE_BANNER_TEST_ID
        } else {
            AdsConstants.AD_BANNER_TEST_ID
        }
    }

    @MainThread
    @JvmOverloads
    fun getOrCreateBanner(
        context: Context,
        key: String,
        adUnitId: String,
        adSize: AdSize = AdSize.BANNER
    ): AdView? {
        if (!_isInitialized.value || !_isAdsEnabled.value) return null

        val finalAdUnitId = if (context.isDebug()) resolveBannerTestAdUnitId(adSize) else adUnitId
        val currentActivity = context.findActivity()
        bannerCache[key]?.let { cached ->
            val cachedActivity = cached.adView.context.findActivity()
            val isStale = cached.requestedAdUnitId != adUnitId ||
                cached.adSize != adSize ||
                cachedActivity == null ||
                !cachedActivity.isUsableForAd() ||
                (currentActivity != null && cachedActivity !== currentActivity)
            if (!isStale) {
                return cached.adView
            }
            if (bannerCache.remove(key, cached)) {
                destroyAdViewsOnMain(listOf(cached.adView))
            }
        }

        Log.d("AdManager", "Creating new BannerAd instance for key: $key with ID: $finalAdUnitId, size: $adSize")
        val newAdView = AdView(context)
        val newEntry = CachedBanner(adView = newAdView, requestedAdUnitId = adUnitId, adSize = adSize)
        val existing = bannerCache.putIfAbsent(key, newEntry)
        if (existing != null) {
            destroyAdViewsOnMain(listOf(newAdView))
            return existing.adView
        }

        val bannerRequest = BannerAdRequest.Builder(finalAdUnitId, adSize).build()
        newAdView.loadAd(bannerRequest, object : AdLoadCallback<BannerAd> {
            override fun onAdLoaded(ad: BannerAd) {
                Log.d("AdManager", "BannerAd ($key) loaded successfully")
            }

            override fun onAdFailedToLoad(adError: LoadAdError) {
                Log.e("AdManager", "BannerAd ($key) failed to load: ${adError.message}")
                bannerCache.remove(key, newEntry)
            }
        })
        return newAdView
    }

    internal suspend fun <T : Any> deduplicateLoad(
        key: String,
        cache: ConcurrentHashMap<String, T>,
        inFlightLoads: ConcurrentHashMap<String, CompletableDeferred<Boolean>>,
        shouldStore: () -> Boolean = { _isAdsEnabled.value },
        startLoad: (onLoaded: (T) -> Unit, onFailed: () -> Unit) -> Unit
    ): Boolean {
        if (cache.containsKey(key)) return true

        val newDeferred = CompletableDeferred<Boolean>()
        val existing = inFlightLoads.putIfAbsent(key, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        if (cache.containsKey(key)) {
            inFlightLoads.remove(key, newDeferred)
            newDeferred.complete(true)
            return true
        }

        try {
            startLoad(
                { ad ->
                    val stored = shouldStore()
                    if (stored) {
                        cache[key] = ad
                    }
                    inFlightLoads.remove(key, newDeferred)
                    newDeferred.complete(stored)
                },
                {
                    inFlightLoads.remove(key, newDeferred)
                    newDeferred.complete(false)
                }
            )
        } catch (t: Throwable) {
            inFlightLoads.remove(key, newDeferred)
            newDeferred.complete(false)
            throw t
        }
        return newDeferred.await()
    }

    suspend fun loadInterstitial(
        context: Context,
        adUnitId: String
    ): Boolean {
        Log.d("AdManager", "loadInterstitial called for: $adUnitId")
        if (!canLoadAd("interstitial")) return false

        val appContext = context.applicationContext
        val finalAdUnitId = if (appContext.isDebug()) AdsConstants.AD_INTERSTITIAL_TEST_ID else adUnitId
        val request = AdRequest.Builder(finalAdUnitId).build()

        return deduplicateLoad(
            key = adUnitId,
            cache = interstitialCache,
            inFlightLoads = interstitialLoads
        ) { onLoaded, onFailed ->
            InterstitialAd.load(request, object : AdLoadCallback<InterstitialAd> {
                override fun onAdLoaded(ad: InterstitialAd) {
                    Log.d("AdManager", "Interstitial loaded for ID: $adUnitId")
                    onLoaded(ad)
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    Log.e("AdManager", "Interstitial failed to load for ID $adUnitId: ${adError.message}")
                    onFailed()
                }
            })
        }
    }

    fun isInterstitialLoaded(adUnitId: String): Boolean =
        interstitialCache.containsKey(adUnitId) || AdPreloaderManager.isInterstitialAvailable(adUnitId)

    fun showInterstitial(
        context: Context,
        adUnitId: String,
        reloadAfterShow: Boolean = true,
        onAdClosed: (() -> Unit)? = null
    ) {
        val activity = context.findActivity()
        if (!_isAdsEnabled.value) {
            invokeOnUiThread(activity, onAdClosed)
            return
        }

        if (activity == null || !activity.isUsableForAd()) {
            Log.e("AdManager", "Cannot show Interstitial: valid Activity not found or already destroyed")
            invokeOnUiThread(activity, onAdClosed)
            return
        }

        val appContext = context.applicationContext
        runOnMain {
            if (!_isAdsEnabled.value || !activity.isUsableForAd()) {
                invokeOnUiThread(activity, onAdClosed)
                return@runOnMain
            }

            val cachedAd = interstitialCache.remove(adUnitId)
            val preloadedAd = if (cachedAd == null) AdPreloaderManager.pollInterstitialIfActive(adUnitId) else null
            val ad = cachedAd ?: preloadedAd
            if (ad == null) {
                Log.e("AdManager", "Interstitial not ready for ID: $adUnitId")
                invokeOnUiThread(activity, onAdClosed)
                return@runOnMain
            }

            val shouldReloadManually = reloadAfterShow && preloadedAd == null
            ad.adEventCallback = object : InterstitialAdEventCallback {
                override fun onAdDismissedFullScreenContent() {
                    Log.d("AdManager", "Interstitial dismissed for ID: $adUnitId")
                    if (shouldReloadManually) {
                        scope.launch {
                            loadInterstitial(appContext, adUnitId)
                        }
                    }
                    invokeOnUiThread(activity, onAdClosed)
                }

                override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                    Log.e("AdManager", "Interstitial failed to show: ${fullScreenContentError.message}")
                    if (shouldReloadManually) {
                        scope.launch {
                            loadInterstitial(appContext, adUnitId)
                        }
                    }
                    invokeOnUiThread(activity, onAdClosed)
                }

                override fun onAppEvent(name: String, data: String?) {
                    Log.d("AdManager", "App event: $name, $data")
                }
            }
            ad.show(activity)
        }
    }

    internal sealed class NativeLoadOutcome<out T> {
        data class Success<T>(val ad: T) : NativeLoadOutcome<T>()
        data class Failure(val error: LoadAdError) : NativeLoadOutcome<Nothing>()
    }

    internal suspend fun <T : Any> deduplicateNativeLoad(
        loadKey: String,
        getCached: () -> T?,
        inFlightLoads: ConcurrentHashMap<String, CompletableDeferred<NativeLoadOutcome<T>>>,
        shouldStore: () -> Boolean = { _isAdsEnabled.value },
        storeAd: (T) -> Unit,
        discardAd: (T) -> Unit,
        disabledError: () -> LoadAdError = {
            LoadAdError(LoadAdError.ErrorCode.INTERNAL_ERROR, "Ads disabled by remote config")
        },
        startLoad: (onLoaded: (T) -> Unit, onFailed: (LoadAdError) -> Unit) -> Unit
    ): NativeLoadOutcome<T> {
        getCached()?.let { return NativeLoadOutcome.Success(it) }

        val newDeferred = CompletableDeferred<NativeLoadOutcome<T>>()
        val existing = inFlightLoads.putIfAbsent(loadKey, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        getCached()?.let { cached ->
            val outcome = NativeLoadOutcome.Success(cached)
            inFlightLoads.remove(loadKey, newDeferred)
            newDeferred.complete(outcome)
            return outcome
        }

        try {
            startLoad(
                { ad ->
                    val outcome = if (shouldStore()) {
                        storeAd(ad)
                        NativeLoadOutcome.Success(ad)
                    } else {
                        discardAd(ad)
                        NativeLoadOutcome.Failure(disabledError())
                    }
                    inFlightLoads.remove(loadKey, newDeferred)
                    newDeferred.complete(outcome)
                },
                { error ->
                    val outcome = NativeLoadOutcome.Failure(error)
                    inFlightLoads.remove(loadKey, newDeferred)
                    newDeferred.complete(outcome)
                }
            )
        } catch (t: Throwable) {
            inFlightLoads.remove(loadKey, newDeferred)
            newDeferred.complete(
                NativeLoadOutcome.Failure(
                    LoadAdError(LoadAdError.ErrorCode.INTERNAL_ERROR, t.message ?: "Native ad load failed")
                )
            )
            throw t
        }
        return newDeferred.await()
    }

    private fun cacheNativeAd(screenTag: String, adUnitId: String, ad: NativeAd) {
        val previous = nativeAdCache.put(screenTag, CachedNativeAd(ad = ad, requestedAdUnitId = adUnitId))
        if (previous != null && previous.ad !== ad) {
            destroyNativeAdsOnMain(listOf(previous.ad))
        }
    }

    suspend fun loadNativeAd(
        context: Context,
        adUnitId: String,
        screenTag: String,
        onAdLoaded: (NativeAd) -> Unit,
        onAdFailed: (LoadAdError) -> Unit
    ) {
        if (!awaitInitialization()) {
            onAdFailed(LoadAdError(LoadAdError.ErrorCode.INTERNAL_ERROR, "SDK not initialized"))
            return
        }

        if (!_isAdsEnabled.value) {
            onAdFailed(LoadAdError(LoadAdError.ErrorCode.INTERNAL_ERROR, "Ads disabled by remote config"))
            return
        }

        val appContext = context.applicationContext
        val outcome = deduplicateNativeLoad(
            loadKey = "$screenTag\u0000$adUnitId",
            getCached = { getCachedNativeAd(screenTag, adUnitId) },
            inFlightLoads = nativeAdLoads,
            storeAd = { ad -> cacheNativeAd(screenTag, adUnitId, ad) },
            discardAd = { ad ->
                Log.d("AdManager", "Discarding NativeAd ($screenTag): ads disabled while loading")
                destroyNativeAdsOnMain(listOf(ad))
            }
        ) { onLoaded, onFailed ->
            val preloaded = AdPreloaderManager.pollNativeIfActive(adUnitId)
            if (preloaded != null) {
                onLoaded(preloaded)
                return@deduplicateNativeLoad
            }
            val finalAdUnitId = if (appContext.isDebug()) AdsConstants.AD_NATIVE_TEST_ID else adUnitId
            val request = NativeAdRequest.Builder(finalAdUnitId, listOf(NativeAd.NativeAdType.NATIVE)).build()
            NativeAdLoader.load(request, object : NativeAdLoaderCallback {
                override fun onNativeAdLoaded(nativeAd: NativeAd) {
                    onLoaded(nativeAd)
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    onFailed(adError)
                }
            })
        }

        when (outcome) {
            is NativeLoadOutcome.Success -> onAdLoaded(outcome.ad)
            is NativeLoadOutcome.Failure -> onAdFailed(outcome.error)
        }
    }

    internal fun isAppOpenAdValid(loadedAtMs: Long, nowMs: Long = clockMs()): Boolean {
        val elapsed = nowMs - loadedAtMs
        return elapsed in 0 until APP_OPEN_AD_EXPIRATION_MS
    }

    private fun getValidAppOpenAd(): AppOpenAd? {
        val cached = appOpenAdCache.get() ?: return null
        if (!isAppOpenAdValid(cached.loadedAtMs)) {
            if (appOpenAdCache.compareAndSet(cached, null)) {
                runOnMain { cached.ad.destroy() }
            }
            Log.d("AdManager", "Cached AppOpenAd expired, discarding")
            return null
        }
        return cached.ad
    }

    private fun takeValidAppOpenAd(): AppOpenAd? {
        while (true) {
            val cached = appOpenAdCache.get() ?: return null
            if (appOpenAdCache.compareAndSet(cached, null)) {
                if (!isAppOpenAdValid(cached.loadedAtMs)) {
                    runOnMain { cached.ad.destroy() }
                    Log.d("AdManager", "Cached AppOpenAd expired, discarding")
                    return null
                }
                return cached.ad
            }
        }
    }

    suspend fun loadAppOpenAd(
        context: Context,
        adUnitId: String
    ): Boolean {
        if (!canLoadAd("appOpen")) return false

        return appOpenLoadMutex.withLock {
            if (!canLoadAd("appOpen")) return@withLock false
            if (getValidAppOpenAd() != null) {
                Log.d("AdManager", "AppOpenAd already cached and valid, skipping duplicate load")
                return@withLock true
            }

            val appContext = context.applicationContext
            val finalAdUnitId = if (appContext.isDebug()) AdsConstants.ADS_OPEN_APP_TEST_ID else adUnitId
            val request = AdRequest.Builder(finalAdUnitId).build()

            suspendCancellableCoroutine { continuation ->
                AppOpenAd.load(request, object : AdLoadCallback<AppOpenAd> {
                    override fun onAdLoaded(ad: AppOpenAd) {
                        if (!_isAdsEnabled.value) {
                            appOpenAdCache.set(null)
                            runOnMain { ad.destroy() }
                            Log.d("AdManager", "Discarding AppOpenAd: ads disabled while loading")
                            if (continuation.isActive) continuation.resume(false)
                            return
                        }
                        appOpenAdCache.set(CachedAppOpenAd(ad = ad, loadedAtMs = clockMs()))
                        Log.d("AdManager", "AppOpenAd loaded successfully")
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onAdFailedToLoad(adError: LoadAdError) {
                        appOpenAdCache.set(null)
                        Log.e("AdManager", "AppOpenAd failed to load: ${adError.message}")
                        if (continuation.isActive) continuation.resume(false)
                    }
                })
            }
        }
    }

    fun showAppOpenAd(
        activity: Activity,
        onAdDismissed: (() -> Unit)? = null
    ) {
        showAppOpenAdWithOutcome(activity, adUnitId = null) { onAdDismissed?.invoke() }
    }

    fun showAppOpenAd(
        activity: Activity,
        adUnitId: String,
        onAdDismissed: (() -> Unit)? = null
    ) {
        showAppOpenAdWithOutcome(activity, adUnitId = adUnitId) { onAdDismissed?.invoke() }
    }

    internal fun showAppOpenAdWithOutcome(
        activity: Activity,
        adUnitId: String?,
        onFinished: (wasShown: Boolean) -> Unit
    ) {
        if (!_isAdsEnabled.value || !activity.isUsableForAd()) {
            invokeOnUiThread(activity) { onFinished(false) }
            return
        }
        runOnMain {
            if (!_isAdsEnabled.value || !activity.isUsableForAd()) {
                invokeOnUiThread(activity) { onFinished(false) }
                return@runOnMain
            }
            val ad = takeValidAppOpenAd() ?: adUnitId?.let { AdPreloaderManager.pollAppOpenIfActive(it) }
            if (ad == null) {
                invokeOnUiThread(activity) { onFinished(false) }
                return@runOnMain
            }
            ad.adEventCallback = object : AppOpenAdEventCallback {
                override fun onAdDismissedFullScreenContent() {
                    Log.d("AdManager", "AppOpenAd dismissed")
                    invokeOnUiThread(activity) { onFinished(true) }
                }

                override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                    Log.e("AdManager", "AppOpenAd failed to show: ${fullScreenContentError.message}")
                    invokeOnUiThread(activity) { onFinished(false) }
                }
            }
            ad.show(activity)
        }
    }

    fun isAppOpenAdAvailable(): Boolean = getValidAppOpenAd() != null

    fun isAppOpenAdAvailable(adUnitId: String): Boolean =
        getValidAppOpenAd() != null || AdPreloaderManager.isAppOpenAvailable(adUnitId)

    fun isRewardedAdLoaded(adUnitId: String): Boolean =
        rewardedCache.containsKey(adUnitId) || AdPreloaderManager.isRewardedAvailable(adUnitId)

    suspend fun loadRewarded(
        context: Context,
        adUnitId: String
    ): Boolean {
        Log.d("AdManager", "loadRewarded called for: $adUnitId")
        if (!canLoadAd("rewarded")) return false

        val appContext = context.applicationContext
        val finalAdUnitId = if (appContext.isDebug()) AdsConstants.AD_REWARDED_TEST_ID else adUnitId
        val request = AdRequest.Builder(finalAdUnitId).build()

        return deduplicateLoad(
            key = adUnitId,
            cache = rewardedCache,
            inFlightLoads = rewardedLoads
        ) { onLoaded, onFailed ->
            RewardedAd.load(request, object : AdLoadCallback<RewardedAd> {
                override fun onAdLoaded(ad: RewardedAd) {
                    Log.d("AdManager", "Rewarded ad loaded for ID: $adUnitId")
                    onLoaded(ad)
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    Log.e("AdManager", "Rewarded ad failed to load for ID $adUnitId: ${adError.message}")
                    onFailed()
                }
            })
        }
    }

    fun showRewarded(
        context: Context,
        adUnitId: String,
        reloadAfterShow: Boolean = true,
        onUserEarnedReward: (RewardItem) -> Unit,
        onAdClosed: (() -> Unit)? = null
    ) {
        val activity = context.findActivity()
        if (!_isAdsEnabled.value) {
            invokeOnUiThread(activity, onAdClosed)
            return
        }

        if (activity == null || !activity.isUsableForAd()) {
            Log.e("AdManager", "Cannot show Rewarded Ad: valid Activity not found or already destroyed")
            invokeOnUiThread(activity, onAdClosed)
            return
        }

        val appContext = context.applicationContext
        runOnMain {
            if (!_isAdsEnabled.value || !activity.isUsableForAd()) {
                invokeOnUiThread(activity, onAdClosed)
                return@runOnMain
            }

            val cachedAd = rewardedCache.remove(adUnitId)
            val preloadedAd = if (cachedAd == null) AdPreloaderManager.pollRewardedIfActive(adUnitId) else null
            val ad = cachedAd ?: preloadedAd
            if (ad == null) {
                Log.e("AdManager", "Rewarded ad not ready for ID: $adUnitId")
                invokeOnUiThread(activity, onAdClosed)
                return@runOnMain
            }

            val shouldReloadManually = reloadAfterShow && preloadedAd == null
            ad.adEventCallback = object : RewardedAdEventCallback {
                override fun onAdDismissedFullScreenContent() {
                    Log.d("AdManager", "Rewarded ad dismissed for ID: $adUnitId")
                    if (shouldReloadManually) {
                        scope.launch {
                            loadRewarded(appContext, adUnitId)
                        }
                    }
                    invokeOnUiThread(activity, onAdClosed)
                }

                override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                    Log.e("AdManager", "Rewarded ad failed to show: ${fullScreenContentError.message}")
                    if (shouldReloadManually) {
                        scope.launch {
                            loadRewarded(appContext, adUnitId)
                        }
                    }
                    invokeOnUiThread(activity, onAdClosed)
                }
            }

            ad.show(activity) { rewardItem ->
                Log.d("AdManager", "User earned reward: ${rewardItem.amount} ${rewardItem.type}")
                activity.runOnUiThread {
                    onUserEarnedReward(rewardItem)
                }
            }
        }
    }

    fun isPictureInPictureAdLoaded(adUnitId: String = AdsConstants.AD_PIP_TEST_ID): Boolean =
        pipCache.containsKey(adUnitId)

    suspend fun loadPictureInPictureAd(
        context: Context,
        adUnitId: String = AdsConstants.AD_PIP_TEST_ID
    ): Boolean {
        Log.d("AdManager", "loadPictureInPictureAd called for: $adUnitId")
        if (!canLoadAd("pip")) return false

        val appContext = context.applicationContext
        val finalAdUnitId = if (appContext.isDebug()) AdsConstants.AD_PIP_TEST_ID else adUnitId
        val request = PictureInPictureAdRequest.Builder(finalAdUnitId).build()

        return deduplicateLoad(
            key = adUnitId,
            cache = pipCache,
            inFlightLoads = pipLoads
        ) { onLoaded, onFailed ->
            PictureInPictureAd.load(request, object : AdLoadCallback<PictureInPictureAd> {
                override fun onAdLoaded(ad: PictureInPictureAd) {
                    Log.d("AdManager", "PictureInPictureAd loaded for ID: $adUnitId")
                    onLoaded(ad)
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    Log.e("AdManager", "PictureInPictureAd failed to load for ID $adUnitId: ${adError.message}")
                    onFailed()
                }
            })
        }
    }

    @MainThread
    @JvmOverloads
    fun showPictureInPictureAd(
        context: Context,
        adUnitId: String = AdsConstants.AD_PIP_TEST_ID,
        position: PictureInPictureAdPosition = PictureInPictureAdPosition.DEFAULT,
        presentationScope: PictureInPictureAdPresentationScope = PictureInPictureAdPresentationScope.SCREEN,
        onAdShown: (() -> Unit)? = null,
        onAdHidden: (() -> Unit)? = null,
        onAdFailedToShow: ((FullScreenContentError) -> Unit)? = null
    ): Boolean {
        val activity = context.findActivity()
        if (!_isAdsEnabled.value || activity == null || !activity.isUsableForAd()) {
            Log.e("AdManager", "Cannot show PictureInPictureAd: ads disabled or Activity unavailable")
            return false
        }

        if (!pipCache.containsKey(adUnitId)) {
            Log.e("AdManager", "PictureInPictureAd not ready for ID: $adUnitId")
            return false
        }

        val options = PictureInPictureAdOptions.Builder()
            .setPosition(position)
            .setPresentationScope(presentationScope)
            .build()

        val activityRef = WeakReference(activity)
        val lifecycleOwner = if (presentationScope == PictureInPictureAdPresentationScope.SCREEN) {
            activity as? LifecycleOwner
        } else {
            null
        }

        runOnMain {
            val host = activityRef.get()
            if (!_isAdsEnabled.value || host == null || !host.isUsableForAd()) {
                detachPipObserver(adUnitId)
                return@runOnMain
            }
            val ad = pipCache[adUnitId] ?: return@runOnMain

            detachPipObserver(adUnitId)
            if (lifecycleOwner != null) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_DESTROY) {
                        val currentHost = activityRef.get()
                        if (currentHost == null || currentHost.isFinishing || currentHost.isDestroyed) {
                            detachPipObserver(adUnitId)
                            if (pipCache.remove(adUnitId, ad)) {
                                destroyPipAdsOnMain(listOf(ad))
                            }
                        }
                    }
                }
                pipObservers[adUnitId] = WeakReference(lifecycleOwner) to observer
                lifecycleOwner.lifecycle.addObserver(observer)
            }

            ad.adEventCallback = object : PictureInPictureAdEventCallback {
                override fun onAdShown() {
                    Log.d("AdManager", "PictureInPictureAd shown for ID: $adUnitId")
                    invokeOnUiThread(activityRef.get(), onAdShown)
                }

                override fun onAdHidden() {
                    Log.d("AdManager", "PictureInPictureAd hidden for ID: $adUnitId")
                    val callback = onAdHidden
                    ad.adEventCallback = null
                    detachPipObserver(adUnitId)
                    invokeOnUiThread(activityRef.get(), callback)
                }

                override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                    Log.e("AdManager", "PictureInPictureAd failed to show: ${fullScreenContentError.message}")
                    val callback = onAdFailedToShow
                    detachPipObserver(adUnitId)
                    pipCache.remove(adUnitId, ad)
                    destroyPipAdsOnMain(listOf(ad))
                    invokeOnUiThread(activityRef.get()) { callback?.invoke(fullScreenContentError) }
                }
            }
            ad.show(host, options)
        }
        return true
    }

    fun hidePictureInPictureAd(adUnitId: String = AdsConstants.AD_PIP_TEST_ID) {
        val ad = pipCache[adUnitId] ?: return
        runOnMain { ad.hide() }
    }

    fun destroyPictureInPictureAd(adUnitId: String = AdsConstants.AD_PIP_TEST_ID) {
        detachPipObserver(adUnitId)
        pipCache.remove(adUnitId)?.let { ad ->
            destroyPipAdsOnMain(listOf(ad))
        }
    }
}
