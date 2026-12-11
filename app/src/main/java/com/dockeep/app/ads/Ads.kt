package com.dockeep.app.ads

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.dockeep.app.BuildConfig
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.RequestConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * AdMob setup for DocKeep.
 *
 * DocKeep's Play listing includes children in its target audience, so the Google Play Families
 * policy applies. Every ad request is therefore:
 *  - tagged child-directed (no interest-based or remarketing ads),
 *  - tagged under the age of consent (no personalized ads in the EEA/UK),
 *  - limited to G-rated ad content.
 * The advertising ID permission is also removed in the manifest.
 */
object Ads {
    private const val TAG = "DocKeepAds"

    /** Call once from Application.onCreate. Initialization runs off the main thread. */
    @Suppress("DEPRECATION") // The tag setters still work; the replacement API is newer than some SDKs.
    fun initialize(context: Context) {
        val configuration = MobileAds.getRequestConfiguration().toBuilder()
            .setTagForChildDirectedTreatment(RequestConfiguration.TAG_FOR_CHILD_DIRECTED_TREATMENT_TRUE)
            .setTagForUnderAgeOfConsent(RequestConfiguration.TAG_FOR_UNDER_AGE_OF_CONSENT_TRUE)
            .setMaxAdContentRating(RequestConfiguration.MAX_AD_CONTENT_RATING_G)
            .build()
        MobileAds.setRequestConfiguration(configuration)
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { MobileAds.initialize(context.applicationContext) {} }
                .onFailure { Log.w(TAG, "Mobile Ads init failed", it) }
        }
    }
}

/** An anchored adaptive banner that fills the screen width. Shows nothing if no ad loads. */
@Composable
fun BannerAd(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val widthDp = LocalConfiguration.current.screenWidthDp
    val adView = remember(widthDp) {
        AdView(context).apply {
            adUnitId = BuildConfig.ADMOB_BANNER_ID
            setAdSize(AdSize.getLargeAnchoredAdaptiveBannerAdSize(context, widthDp))
            adListener = object : AdListener() {
                override fun onAdFailedToLoad(error: LoadAdError) {
                    Log.d("DocKeepAds", "Banner failed to load: ${error.message}")
                }
            }
            loadAd(AdRequest.Builder().build())
        }
    }
    DisposableEffect(adView) {
        onDispose { adView.destroy() }
    }
    AndroidView(
        modifier = modifier.fillMaxWidth(),
        factory = { adView }
    )
}
