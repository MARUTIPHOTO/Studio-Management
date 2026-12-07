package com.example.util

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.R
import com.example.data.model.SubscriptionStatus
import com.example.data.model.UserSubscriptionState
import com.example.ui.strings.AppLanguage
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

class SubscriptionManager private constructor(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("studio_subscription_prefs", Context.MODE_PRIVATE)

    private val firestore: FirebaseFirestore = try {
        val dbId = context.getString(R.string.firestore_database_id)
        if (dbId.isNotBlank() && dbId != "(default)") {
            FirebaseFirestore.getInstance(dbId)
        } else {
            FirebaseFirestore.getInstance()
        }
    } catch (_: Exception) {
        FirebaseFirestore.getInstance()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var globalSlotListener: ListenerRegistration? = null

    private val _subscriptionState = MutableStateFlow(loadSubscriptionState())
    val subscriptionState: StateFlow<UserSubscriptionState> = _subscriptionState.asStateFlow()

    init {
        ensureInitialized()
        refreshState()
        if (FirebaseAuth.getInstance().currentUser != null) {
            restoreFromCloud()
            startGlobalSlotListener()
        }
    }

    private fun ensureInitialized() {
        var changed = false
        val editor = prefs.edit()
        val now = System.currentTimeMillis()

        if (!prefs.contains(KEY_REFERRAL_CODE)) {
            val randomNum = Random.nextInt(1000, 9999)
            val generatedCode = "STUDIO$randomNum"
            editor.putString(KEY_REFERRAL_CODE, generatedCode)
            changed = true
        }

        if (!prefs.contains(KEY_TRIAL_START_TIME)) {
            editor.putLong(KEY_TRIAL_START_TIME, now)
            changed = true
        }

        if (!prefs.contains(KEY_SLOTS_REMAINING)) {
            editor.putInt(KEY_SLOTS_REMAINING, MAX_EARLY_BIRD_SLOTS)
            changed = true
        }

        val lastKnown = prefs.getLong(KEY_LAST_KNOWN_TIME, 0L)
        if (now > lastKnown) {
            editor.putLong(KEY_LAST_KNOWN_TIME, now)
            changed = true
        }

        if (changed) {
            editor.apply()
        }
    }

    private fun getEffectiveNowMillis(): Long {
        val deviceNow = System.currentTimeMillis()
        val lastKnown = prefs.getLong(KEY_LAST_KNOWN_TIME, 0L)
        val effective = maxOf(deviceNow, lastKnown)
        if (deviceNow > lastKnown) {
            prefs.edit().putLong(KEY_LAST_KNOWN_TIME, deviceNow).apply()
        }
        return effective
    }

    fun refreshState() {
        _subscriptionState.value = loadSubscriptionState()
    }

    /**
     * Always re-evaluates current time against expiry before allowing any WhatsApp/message share.
     */
    fun isWhatsAppSharingCurrentlyUnlocked(): Boolean {
        refreshState()
        return _subscriptionState.value.isWhatsAppSharingUnlocked
    }

    private fun loadSubscriptionState(): UserSubscriptionState {
        val now = getEffectiveNowMillis()
        val referralCode = prefs.getString(KEY_REFERRAL_CODE, "STUDIO77") ?: "STUDIO77"
        val referralCount = prefs.getInt(KEY_REFERRAL_COUNT, 0).coerceIn(0, 2)
        val earlyBirdUnlocked = prefs.getBoolean(KEY_EARLY_BIRD_UNLOCKED, false)
        val earlyBirdExpiry = prefs.getLong(KEY_EARLY_BIRD_EXPIRY, 0L)

        val paidActive = prefs.getBoolean(KEY_PAID_ACTIVE, false)
        val paidExpiry = prefs.getLong(KEY_PAID_EXPIRY, 0L)

        val trialStartTime = prefs.getLong(KEY_TRIAL_START_TIME, now)
        val slotsSynced = prefs.getBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, false)
        val rawSlots = prefs.getInt(KEY_SLOTS_REMAINING, MAX_EARLY_BIRD_SLOTS)
        val slotsRemaining = if (!slotsSynced && rawSlots == LEGACY_STATIC_SLOTS) {
            MAX_EARLY_BIRD_SLOTS
        } else {
            rawSlots.coerceIn(0, MAX_EARLY_BIRD_SLOTS)
        }

        val trialDaysRemaining = calculateTrialDaysRemaining(trialStartTime, now)

        val status: SubscriptionStatus
        val isUnlocked: Boolean
        val expiryString: String
        val planName: String

        val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH)

        if (earlyBirdUnlocked && now < earlyBirdExpiry) {
            status = SubscriptionStatus.EARLY_BIRD_REFERRAL_ACTIVE
            isUnlocked = true
            expiryString = dateFormat.format(Date(earlyBirdExpiry))
            val slotNo = prefs.getInt(KEY_EARLY_BIRD_SLOT_NUMBER, 0)
            planName = if (slotNo > 0) {
                "1 Year Free VIP (Slot #$slotNo/200)"
            } else {
                "1 Year Free VIP (Early Bird)"
            }
        } else if (paidActive && now < paidExpiry) {
            status = SubscriptionStatus.PAID_ACTIVE
            isUnlocked = true
            expiryString = dateFormat.format(Date(paidExpiry))
            planName = prefs.getString(KEY_PAID_PLAN_NAME, "Premium VIP") ?: "Premium VIP"
        } else if (trialDaysRemaining > 0) {
            status = SubscriptionStatus.TRIAL_ACTIVE
            isUnlocked = true
            expiryString = "$trialDaysRemaining Days Left"
            planName = "15-Day Free Trial"
        } else {
            status = SubscriptionStatus.EXPIRED
            isUnlocked = false
            expiryString = "Expired"
            planName = "Trial Ended - Upgrade"
        }

        return UserSubscriptionState(
            status = status,
            myReferralCode = referralCode,
            referralCount = referralCount,
            maxReferralsNeeded = 2,
            earlyBirdSlotsRemaining = slotsRemaining,
            trialDaysRemaining = trialDaysRemaining,
            isWhatsAppSharingUnlocked = isUnlocked,
            planExpiryDateString = expiryString,
            activePlanName = planName
        )
    }

    /**
     * Called when a user signs in with Google.
     * Restores exact 1-year / trial / referral state from Firestore and starts live 200-slot tracking.
     */
    fun onUserSignedIn() {
        ensureInitialized()
        restoreFromCloud()
        startGlobalSlotListener()
    }

    /**
     * Called on sign-out so previous user's subscription state does not leak to another account on the same device.
     */
    fun clearLocalSession() {
        stopGlobalSlotListener()
        val cachedSlots = prefs.getInt(KEY_SLOTS_REMAINING, MAX_EARLY_BIRD_SLOTS)
        val slotsSynced = prefs.getBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, false)
        val lastKnownTime = prefs.getLong(KEY_LAST_KNOWN_TIME, System.currentTimeMillis())

        prefs.edit()
            .clear()
            .putInt(KEY_SLOTS_REMAINING, cachedSlots)
            .putBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, slotsSynced)
            .putLong(KEY_LAST_KNOWN_TIME, lastKnownTime)
            .apply()

        ensureInitialized()
        refreshState()
    }

    fun startGlobalSlotListener() {
        if (FirebaseAuth.getInstance().currentUser == null) return
        stopGlobalSlotListener()
        try {
            globalSlotListener = firestore
                .collection(COLLECTION_APP_CONFIG)
                .document(DOC_EARLY_BIRD)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(TAG, "Global slot listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    val maxSlots = snapshot?.getLong("maxSlots")?.toInt() ?: MAX_EARLY_BIRD_SLOTS
                    val usedSlots = snapshot?.getLong("usedSlots")?.toInt() ?: 0
                    val remaining = computeEarlyBirdSlotsRemaining(maxSlots, usedSlots)

                    val editor = prefs.edit()
                        .putInt(KEY_SLOTS_REMAINING, remaining)
                        .putBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, true)

                    val serverUpdatedAt = snapshot?.getTimestamp("updatedAt")?.toDate()?.time ?: 0L
                    if (serverUpdatedAt > prefs.getLong(KEY_LAST_KNOWN_TIME, 0L)) {
                        editor.putLong(KEY_LAST_KNOWN_TIME, serverUpdatedAt)
                    }
                    editor.apply()
                    refreshState()
                }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to attach global slot listener: ${e.message}")
        }
    }

    private fun stopGlobalSlotListener() {
        try {
            globalSlotListener?.remove()
            globalSlotListener = null
        } catch (_: Exception) {
        }
    }

    /**
     * Restores the signed-in user's exact 1-year subscription expiry, trial start date,
     * referral count, and global First-200 remaining slots from Firestore.
     */
    fun restoreFromCloud() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        scope.launch {
            try {
                // 1. Fetch global First-200 slot count
                try {
                    val configDoc = firestore
                        .collection(COLLECTION_APP_CONFIG)
                        .document(DOC_EARLY_BIRD)
                        .get()
                        .await()
                    val maxSlots = configDoc.getLong("maxSlots")?.toInt() ?: MAX_EARLY_BIRD_SLOTS
                    val usedSlots = configDoc.getLong("usedSlots")?.toInt() ?: 0
                    val remaining = computeEarlyBirdSlotsRemaining(maxSlots, usedSlots)
                    val editor = prefs.edit()
                        .putInt(KEY_SLOTS_REMAINING, remaining)
                        .putBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, true)
                    val serverUpdated = configDoc.getTimestamp("updatedAt")?.toDate()?.time ?: 0L
                    if (serverUpdated > prefs.getLong(KEY_LAST_KNOWN_TIME, 0L)) {
                        editor.putLong(KEY_LAST_KNOWN_TIME, serverUpdated)
                    }
                    editor.apply()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to fetch global early-bird slots: ${e.message}")
                }

                // 2. Fetch user's own subscription & 1-year expiry state
                val userDoc = firestore.collection("users").document(uid).get().await()
                if (userDoc.exists()) {
                    val editor = prefs.edit()

                    val cloudServerTime = userDoc.getTimestamp("updatedAt")?.toDate()?.time ?: 0L
                    if (cloudServerTime > prefs.getLong(KEY_LAST_KNOWN_TIME, 0L)) {
                        editor.putLong(KEY_LAST_KNOWN_TIME, cloudServerTime)
                    }

                    val cloudCode = userDoc.getString("referralCode")
                    if (!cloudCode.isNullOrBlank()) {
                        editor.putString(KEY_REFERRAL_CODE, cloudCode)
                    }

                    val cloudReferralCount = userDoc.getLong("referralCount")?.toInt() ?: 0
                    val localReferralCount = prefs.getInt(KEY_REFERRAL_COUNT, 0)
                    editor.putInt(KEY_REFERRAL_COUNT, maxOf(cloudReferralCount, localReferralCount).coerceIn(0, 2))

                    val cloudCodes = parseCodeSet(userDoc.getString("appliedReferralCodesCsv"))
                    val localCodes = parseCodeSet(prefs.getString(KEY_APPLIED_REFERRAL_CODES, ""))
                    val mergedCodes = (cloudCodes + localCodes).joinToString(",")
                    editor.putString(KEY_APPLIED_REFERRAL_CODES, mergedCodes)

                    // Preserve the earliest trial start timestamp so reinstalling cannot reset the 15-day trial
                    val cloudTrialStart = userDoc.getLong("trialStartTimeMillis") ?: 0L
                    val localTrialStart = prefs.getLong(KEY_TRIAL_START_TIME, 0L)
                    val effectiveTrialStart = when {
                        cloudTrialStart > 0L && localTrialStart > 0L -> minOf(cloudTrialStart, localTrialStart)
                        cloudTrialStart > 0L -> cloudTrialStart
                        localTrialStart > 0L -> localTrialStart
                        else -> getEffectiveNowMillis()
                    }
                    editor.putLong(KEY_TRIAL_START_TIME, effectiveTrialStart)

                    // Restore 1-Year Early Bird Free status & exact expiry timestamp
                    val cloudEarlyBirdUnlocked = userDoc.getBoolean("earlyBirdUnlocked") ?: false
                    val cloudEarlyBirdExpiry = userDoc.getLong("earlyBirdExpiryMillis") ?: 0L
                    val cloudSlotNumber = userDoc.getLong("earlyBirdSlotNumber")?.toInt() ?: 0
                    if (cloudEarlyBirdUnlocked && cloudEarlyBirdExpiry > 0L) {
                        editor.putBoolean(KEY_EARLY_BIRD_UNLOCKED, true)
                        editor.putLong(
                            KEY_EARLY_BIRD_EXPIRY,
                            maxOf(cloudEarlyBirdExpiry, prefs.getLong(KEY_EARLY_BIRD_EXPIRY, 0L))
                        )
                        if (cloudSlotNumber > 0) {
                            editor.putInt(KEY_EARLY_BIRD_SLOT_NUMBER, cloudSlotNumber)
                        }
                    }

                    // Restore Paid Subscription status & exact expiry timestamp
                    val cloudPaidActive = userDoc.getBoolean("paidActive") ?: false
                    val cloudPaidExpiry = userDoc.getLong("paidExpiryMillis") ?: 0L
                    val cloudPaidPlanName = userDoc.getString("paidPlanName")
                    val cloudPlayProductId = userDoc.getString("googlePlayProductId")
                    val cloudPlayOrderId = userDoc.getString("googlePlayOrderId")
                    if (cloudPaidActive && cloudPaidExpiry > 0L) {
                        editor.putBoolean(KEY_PAID_ACTIVE, true)
                        editor.putLong(
                            KEY_PAID_EXPIRY,
                            maxOf(cloudPaidExpiry, prefs.getLong(KEY_PAID_EXPIRY, 0L))
                        )
                        if (!cloudPaidPlanName.isNullOrBlank()) {
                            editor.putString(KEY_PAID_PLAN_NAME, cloudPaidPlanName)
                        }
                        if (!cloudPlayProductId.isNullOrBlank()) {
                            editor.putString(KEY_GOOGLE_PLAY_PRODUCT_ID, cloudPlayProductId)
                        }
                        if (!cloudPlayOrderId.isNullOrBlank()) {
                            editor.putString(KEY_GOOGLE_PLAY_ORDER_ID, cloudPlayOrderId)
                        }
                    }

                    editor.apply()
                }

                refreshState()
                syncWithCloud()
            } catch (e: Exception) {
                Log.w(TAG, "Cloud subscription restore skipped: ${e.message}")
            }
        }
    }

    /**
     * Invite friends on WhatsApp with prefilled message containing the user's Referral Code.
     */
    fun shareInviteOnWhatsApp(language: AppLanguage) {
        val code = _subscriptionState.value.myReferralCode
        val inviteText = when (language) {
            AppLanguage.GUJARATI -> """
                🙏 નમસ્તે ફોટોગ્રાફર મિત્ર!
                
                મેં મારા ફોટો સ્ટુડિયો માટે *Studio Management* એપ વાપરી, આમાં ઇવેન્ટ બુકિંગ, ક્રૂ પાસ અને કૉલ શીટ WhatsApp પર બહુ સરસ બને છે.
                
                🎁 *ખાસ લૉન્ચ ઑફર:*
                મારા આ રેફરલ કોડથી લૉગિન કરો: *${code}*
                અને તમે પણ ૨૦૦ સ્ટુડિયો વાળી ૧ વર્ષ ફ્રી ઑફરનો લાભ લો!
                
                📲 ડાઉનલોડ લિંક:
                https://play.google.com/store/apps/details?id=com.StudioManagement.app
            """.trimIndent()

            AppLanguage.HINDI -> """
                🙏 नमस्ते फोटोग्राफर साथी!
                
                मैंने अपने फोटो स्टूडियो के लिए *Studio Management* ऐप उपयोग किया। इसमें इवेंट बुकिंग और WhatsApp पर क्रू कॉल शीट भेजना बहुत आसान है।
                
                🎁 *स्पेशल लॉन्च ऑफर:*
                मेरे रेफरल कोड का उपयोग करें: *${code}*
                और पहले २०० स्टूडियो के लिए १ साल फ्री का लाभ उठाएं!
                
                📲 डाउनलोड लिंक:
                https://play.google.com/store/apps/details?id=com.StudioManagement.app
            """.trimIndent()

            AppLanguage.ENGLISH -> """
                Hello Photographer Friend! 📸
                
                Manage your studio events, crew schedules, and WhatsApp call sheets effortlessly with *Studio Management* app.
                
                🎁 *Special Launch Offer:*
                Use my referral code: *${code}*
                and get 1 Year Free access in the first 200 early-bird studios!
                
                📲 Download on Google Play:
                https://play.google.com/store/apps/details?id=com.StudioManagement.app
            """.trimIndent()
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("whatsapp://send?text=" + Uri.encode(inviteText))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, inviteText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share Referral Code").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }

    /**
     * Apply a friend's referral code and atomically claim 1 of the First 200 global Firestore slots
     * when the 2nd unique referral is completed.
     */
    fun applyReferral(enteredCode: String, onComplete: (success: Boolean, message: String) -> Unit) {
        val trimmed = enteredCode.trim().uppercase()
        val currentCode = _subscriptionState.value.myReferralCode

        if (trimmed.isBlank() || trimmed.length < 4) {
            onComplete(false, "કૃપા કરીને સાચો રેફરલ કોડ નાખો")
            return
        }

        if (trimmed == currentCode) {
            onComplete(false, "તમે તમારો પોતાનો કોડ વાપરી શકતા નથી")
            return
        }

        val now = getEffectiveNowMillis()
        if (prefs.getBoolean(KEY_EARLY_BIRD_UNLOCKED, false) && now < prefs.getLong(KEY_EARLY_BIRD_EXPIRY, 0L)) {
            onComplete(true, "તમારું ૧ વર્ષનું ફ્રી સબસ્ક્રિપ્શન પહેલેથી જ ચાલુ છે! 🎉")
            return
        }

        val existingCodes = parseCodeSet(prefs.getString(KEY_APPLIED_REFERRAL_CODES, ""))
        if (existingCodes.contains(trimmed)) {
            onComplete(false, "આ રેફરલ કોડ તમે પહેલેથી જ વાપરી ચૂક્યા છો. બીજા મિત્રનો કોડ નાખો.")
            return
        }

        val currentSlotsRemaining = _subscriptionState.value.earlyBirdSlotsRemaining
        if (currentSlotsRemaining <= 0) {
            onComplete(false, "માફ કરશો! પહેલા ૨૦૦ સ્ટુડિયોના તમામ ફ્રી સ્લોટ્સ પૂરા થઈ ગયા છે (0/200 બાકી).")
            return
        }

        val newCount = minOf(2, prefs.getInt(KEY_REFERRAL_COUNT, 0) + 1)
        val updatedCodesCsv = (existingCodes + trimmed).joinToString(",")

        if (newCount < 2) {
            prefs.edit()
                .putInt(KEY_REFERRAL_COUNT, newCount)
                .putString(KEY_APPLIED_REFERRAL_CODES, updatedCodesCsv)
                .apply()
            refreshState()
            syncWithCloud()
            onComplete(true, "૧ મિત્ર જોડાઈ ગયો! ૧ વર્ષ ફ્રી મેળવવા હજુ ૧ મિત્રને જોડો.")
            return
        }

        // Claiming 1 of the First 200 global slots requires Google Sign-In so the global 200-slot count is strictly enforced
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid == null) {
            onComplete(false, "પહેલા ૨૦૦ ફ્રી સ્લોટમાં ૧ વર્ષ અનલૉક કરવા માટે કૃપા કરીને Google દ્વારા સાઇન ઇન કરો.")
            return
        }

        scope.launch {
            try {
                val configRef = firestore.collection(COLLECTION_APP_CONFIG).document(DOC_EARLY_BIRD)
                val userRef = firestore.collection("users").document(uid)

                val claimResult = firestore.runTransaction { transaction ->
                    val configSnap = transaction.get(configRef)
                    val userSnap = transaction.get(userRef)

                    val alreadyUnlockedInCloud = userSnap.getBoolean("earlyBirdUnlocked") ?: false
                    val existingCloudExpiry = userSnap.getLong("earlyBirdExpiryMillis") ?: 0L
                    val existingSlotNo = userSnap.getLong("earlyBirdSlotNumber")?.toInt() ?: 0

                    val maxSlots = configSnap.getLong("maxSlots")?.toInt() ?: MAX_EARLY_BIRD_SLOTS
                    val currentUsed = configSnap.getLong("usedSlots")?.toInt() ?: 0

                    // If this user already claimed a slot previously, restore it without consuming a second slot
                    if (alreadyUnlockedInCloud && existingCloudExpiry > 0L) {
                        val remaining = computeEarlyBirdSlotsRemaining(maxSlots, currentUsed)
                        return@runTransaction SlotClaimOutcome(
                            success = true,
                            slotNumber = existingSlotNo,
                            remainingSlots = remaining,
                            expiryMillis = existingCloudExpiry,
                            alreadyHadSlot = true
                        )
                    }

                    if (currentUsed >= maxSlots) {
                        return@runTransaction SlotClaimOutcome(
                            success = false,
                            slotNumber = 0,
                            remainingSlots = 0,
                            expiryMillis = 0L,
                            alreadyHadSlot = false
                        )
                    }

                    val assignedSlot = currentUsed + 1
                    val remainingAfterClaim = computeEarlyBirdSlotsRemaining(maxSlots, assignedSlot)
                    val expiryMillis = getEffectiveNowMillis() + ONE_YEAR_MILLIS
                    val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH)
                    val formattedExpiry = dateFormat.format(Date(expiryMillis))

                    val configUpdate = hashMapOf<String, Any>(
                        "maxSlots" to MAX_EARLY_BIRD_SLOTS,
                        "usedSlots" to assignedSlot,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    transaction.set(configRef, configUpdate, SetOptions.merge())

                    val userUpdate = hashMapOf<String, Any>(
                        "userId" to uid,
                        "referralCode" to currentCode,
                        "referralCount" to 2,
                        "appliedReferralCodesCsv" to updatedCodesCsv,
                        "trialStartTimeMillis" to prefs.getLong(KEY_TRIAL_START_TIME, now),
                        "earlyBirdUnlocked" to true,
                        "earlyBirdExpiryMillis" to expiryMillis,
                        "earlyBirdSlotNumber" to assignedSlot,
                        "isUnlocked" to true,
                        "subscriptionStatus" to SubscriptionStatus.EARLY_BIRD_REFERRAL_ACTIVE.name,
                        "activePlan" to "1 Year Free VIP (Slot #$assignedSlot/200)",
                        "expiryDate" to formattedExpiry,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    transaction.set(userRef, userUpdate, SetOptions.merge())

                    SlotClaimOutcome(
                        success = true,
                        slotNumber = assignedSlot,
                        remainingSlots = remainingAfterClaim,
                        expiryMillis = expiryMillis,
                        alreadyHadSlot = false
                    )
                }.await()

                if (claimResult.success) {
                    prefs.edit()
                        .putInt(KEY_REFERRAL_COUNT, 2)
                        .putString(KEY_APPLIED_REFERRAL_CODES, updatedCodesCsv)
                        .putBoolean(KEY_EARLY_BIRD_UNLOCKED, true)
                        .putLong(KEY_EARLY_BIRD_EXPIRY, claimResult.expiryMillis)
                        .putInt(KEY_EARLY_BIRD_SLOT_NUMBER, claimResult.slotNumber)
                        .putInt(KEY_SLOTS_REMAINING, claimResult.remainingSlots)
                        .putBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, true)
                        .apply()

                    refreshState()
                    val msg = if (claimResult.slotNumber > 0) {
                        "અભિનંદન! સ્લોટ #${claimResult.slotNumber}/200 મળતા તમારું ૧ વર્ષનું ફ્રી સબસ્ક્રિપ્શન અનલૉક થઈ ગયું છે! 🎉"
                    } else {
                        "અભિનંદન! ૨ મિત્રો જોડાતા તમારું ૧ વર્ષનું ફ્રી સબસ્ક્રિપ્શન અનલૉક થઈ ગયું છે! 🎉"
                    }
                    mainHandler.post { onComplete(true, msg) }
                } else {
                    prefs.edit()
                        .putInt(KEY_SLOTS_REMAINING, 0)
                        .putBoolean(KEY_SLOTS_SYNCED_FROM_CLOUD, true)
                        .apply()
                    refreshState()
                    mainHandler.post {
                        onComplete(false, "માફ કરશો! પહેલા ૨૦૦ સ્ટુડિયોના તમામ ફ્રી સ્લોટ્સ પૂરા થઈ ગયા છે (0/200 બાકી).")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to claim early-bird slot via transaction", e)
                mainHandler.post {
                    onComplete(false, "ઈન્ટરનેટ અથવા સર્વર ચકાસણીમાં ખામી આવી. કૃપા કરીને ઈન્ટરનેટ ચાલુ રાખી ફરી પ્રયાસ કરો.")
                }
            }
        }
    }

    /**
     * Activates a paid subscription ONLY after Google Play Billing verifies PurchaseState.PURCHASED
     * and acknowledges the purchase. Persists exact expiry and Play receipt metadata to Firestore.
     */
    fun activateVerifiedGooglePlaySubscription(
        productId: String,
        purchaseTimeMillis: Long,
        orderId: String?
    ) {
        if (productId != PlayBillingManager.PRODUCT_ID_MONTHLY &&
            productId != PlayBillingManager.PRODUCT_ID_YEARLY
        ) {
            Log.w(TAG, "Ignoring unrecognized Google Play productId: $productId")
            return
        }

        val now = getEffectiveNowMillis()
        val durationMillis = PlayBillingManager.durationMillisForProduct(productId)
        val planTitle = if (productId == PlayBillingManager.PRODUCT_ID_YEARLY) {
            "1 Year VIP Pass (₹599)"
        } else {
            "Monthly Pass (₹99)"
        }

        val safePurchaseTime = if (purchaseTimeMillis > 0L) purchaseTimeMillis else now
        // Since Google Play only returns currently active subscriptions in queryPurchasesAsync,
        // ensure an active auto-renewing subscription always remains valid from at least now.
        val computedExpiry = maxOf(safePurchaseTime + durationMillis, now + durationMillis)
        val existingExpiry = prefs.getLong(KEY_PAID_EXPIRY, 0L)
        val finalExpiry = maxOf(computedExpiry, existingExpiry)

        val editor = prefs.edit()
            .putBoolean(KEY_PAID_ACTIVE, true)
            .putLong(KEY_PAID_EXPIRY, finalExpiry)
            .putString(KEY_PAID_PLAN_NAME, planTitle)
            .putString(KEY_GOOGLE_PLAY_PRODUCT_ID, productId)
        if (!orderId.isNullOrBlank()) {
            editor.putString(KEY_GOOGLE_PLAY_ORDER_ID, orderId)
        }
        editor.apply()

        refreshState()
        syncWithCloud()
    }

    /**
     * Called when Google Play Billing confirms this account currently has NO active Play subscription.
     * Re-locks expired/cancelled Google Play subscriptions without affecting Early Bird 1-Year Free or Trial.
     */
    fun reconcileNoActivePlaySubscription() {
        val hadGooglePlaySub = !prefs.getString(KEY_GOOGLE_PLAY_PRODUCT_ID, "").isNullOrBlank()
        val paidActive = prefs.getBoolean(KEY_PAID_ACTIVE, false)
        if (hadGooglePlaySub && paidActive) {
            prefs.edit()
                .putBoolean(KEY_PAID_ACTIVE, false)
                .putLong(KEY_PAID_EXPIRY, 0L)
                .apply()
            refreshState()
            syncWithCloud()
        } else {
            refreshState()
        }
    }

    /**
     * Sync full referral, trial, and 1-year subscription expiry state with Firebase Firestore under /users/{uid}.
     */
    fun syncWithCloud() {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        scope.launch {
            try {
                val state = _subscriptionState.value
                val data = hashMapOf<String, Any>(
                    "userId" to uid,
                    "referralCode" to state.myReferralCode,
                    "referralCount" to state.referralCount,
                    "appliedReferralCodesCsv" to (prefs.getString(KEY_APPLIED_REFERRAL_CODES, "") ?: ""),
                    "trialStartTimeMillis" to prefs.getLong(KEY_TRIAL_START_TIME, getEffectiveNowMillis()),
                    "earlyBirdUnlocked" to prefs.getBoolean(KEY_EARLY_BIRD_UNLOCKED, false),
                    "earlyBirdExpiryMillis" to prefs.getLong(KEY_EARLY_BIRD_EXPIRY, 0L),
                    "earlyBirdSlotNumber" to prefs.getInt(KEY_EARLY_BIRD_SLOT_NUMBER, 0),
                    "paidActive" to prefs.getBoolean(KEY_PAID_ACTIVE, false),
                    "paidExpiryMillis" to prefs.getLong(KEY_PAID_EXPIRY, 0L),
                    "paidPlanName" to (prefs.getString(KEY_PAID_PLAN_NAME, "") ?: ""),
                    "googlePlayProductId" to (prefs.getString(KEY_GOOGLE_PLAY_PRODUCT_ID, "") ?: ""),
                    "googlePlayOrderId" to (prefs.getString(KEY_GOOGLE_PLAY_ORDER_ID, "") ?: ""),
                    "isUnlocked" to state.isWhatsAppSharingUnlocked,
                    "subscriptionStatus" to state.status.name,
                    "activePlan" to state.activePlanName,
                    "expiryDate" to state.planExpiryDateString,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                firestore
                    .collection("users")
                    .document(uid)
                    .set(data, SetOptions.merge())
                    .await()
            } catch (e: Exception) {
                Log.w(TAG, "Cloud sync skipped: ${e.message}")
            }
        }
    }

    private fun parseCodeSet(csv: String?): Set<String> {
        if (csv.isNullOrBlank()) return emptySet()
        return csv.split(",").map { it.trim().uppercase() }.filter { it.isNotBlank() }.toSet()
    }

    private data class SlotClaimOutcome(
        val success: Boolean,
        val slotNumber: Int,
        val remainingSlots: Int,
        val expiryMillis: Long,
        val alreadyHadSlot: Boolean
    )

    companion object {
        private const val TAG = "SubscriptionManager"
        private const val COLLECTION_APP_CONFIG = "app_config"
        private const val DOC_EARLY_BIRD = "early_bird"

        const val MAX_EARLY_BIRD_SLOTS = 200
        const val TRIAL_DAYS = 15
        const val ONE_DAY_MILLIS = 24L * 60 * 60 * 1000L
        const val ONE_MONTH_MILLIS = 30L * ONE_DAY_MILLIS
        const val ONE_YEAR_MILLIS = 365L * ONE_DAY_MILLIS

        private const val LEGACY_STATIC_SLOTS = 158

        private const val KEY_REFERRAL_CODE = "key_referral_code"
        private const val KEY_REFERRAL_COUNT = "key_referral_count"
        private const val KEY_APPLIED_REFERRAL_CODES = "key_applied_referral_codes"
        private const val KEY_EARLY_BIRD_UNLOCKED = "key_early_bird_unlocked"
        private const val KEY_EARLY_BIRD_EXPIRY = "key_early_bird_expiry"
        private const val KEY_EARLY_BIRD_SLOT_NUMBER = "key_early_bird_slot_number"
        private const val KEY_PAID_ACTIVE = "key_paid_active"
        private const val KEY_PAID_EXPIRY = "key_paid_expiry"
        private const val KEY_PAID_PLAN_NAME = "key_paid_plan_name"
        private const val KEY_GOOGLE_PLAY_PRODUCT_ID = "key_google_play_product_id"
        private const val KEY_GOOGLE_PLAY_ORDER_ID = "key_google_play_order_id"
        private const val KEY_TRIAL_START_TIME = "key_trial_start_time"
        private const val KEY_SLOTS_REMAINING = "key_slots_remaining"
        private const val KEY_SLOTS_SYNCED_FROM_CLOUD = "key_slots_synced_from_cloud"
        private const val KEY_LAST_KNOWN_TIME = "key_last_known_time"

        fun computeEarlyBirdSlotsRemaining(maxSlots: Int, usedSlots: Int): Int {
            val safeMax = maxSlots.coerceAtLeast(0)
            val safeUsed = usedSlots.coerceIn(0, safeMax)
            return (safeMax - safeUsed).coerceAtLeast(0)
        }

        fun calculateTrialDaysRemaining(trialStartTimeMillis: Long, nowMillis: Long): Int {
            if (nowMillis < trialStartTimeMillis) return TRIAL_DAYS
            val elapsedDays = (nowMillis - trialStartTimeMillis) / ONE_DAY_MILLIS
            return maxOf(0, (TRIAL_DAYS - elapsedDays).toInt())
        }

        fun calculateYearlyExpiryMillis(startTimeMillis: Long): Long {
            return startTimeMillis + ONE_YEAR_MILLIS
        }

        @Volatile
        private var instance: SubscriptionManager? = null

        fun getInstance(context: Context): SubscriptionManager {
            return instance ?: synchronized(this) {
                instance ?: SubscriptionManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
