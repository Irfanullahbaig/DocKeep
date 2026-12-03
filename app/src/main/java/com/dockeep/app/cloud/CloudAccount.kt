package com.dockeep.app.cloud

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.Timestamp
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import java.util.Date

/** The signed-in person, as DocKeep shows them. */
data class AccountUser(
    val uid: String,
    val email: String?,
    val name: String?,
    val provider: String
) {
    val label: String get() = email ?: name ?: "Signed in"
}

/** A failure with a message that is safe to show the user as is. */
class CloudException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Optional DocKeep account, backed by Firebase Authentication.
 *
 * Signing in is never required: documents stay on the phone either way. An account lets the
 * owner see who uses DocKeep (Firebase console → Authentication → Users, and the `users`
 * collection in Firestore) and lets the user back up to their own Google Drive.
 *
 * Firestore holds only a small profile per user (email, name, sign-in method, app version,
 * document count, last backup time). Never document contents, numbers or files.
 */
class CloudAccount(private val context: Context) {
    private val auth: FirebaseAuth? = runCatching { FirebaseAuth.getInstance() }
        .onFailure { Log.w(TAG, "Firebase isn't configured; add app/google-services.json", it) }
        .getOrNull()
    private val firestore: FirebaseFirestore? = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
    private val analytics: FirebaseAnalytics? = runCatching { FirebaseAnalytics.getInstance(context) }.getOrNull()

    private val _user = MutableStateFlow(auth?.currentUser?.toAccountUser())
    val user: StateFlow<AccountUser?> = _user.asStateFlow()

    init {
        auth?.addAuthStateListener { firebaseAuth ->
            val current = firebaseAuth.currentUser
            _user.value = current?.toAccountUser()
            analytics?.setUserId(current?.uid)
        }
    }

    val isAvailable: Boolean get() = auth != null

    /** True once Google sign-in has been turned on in Firebase and google-services.json re-downloaded. */
    val isGoogleSignInConfigured: Boolean get() = webClientId() != null

    suspend fun signInWithGoogle(activity: Activity): Boolean {
        val auth = requireAuth()
        val clientId = webClientId() ?: throw CloudException(
            "Google sign-in isn't switched on for DocKeep yet. Use email for now."
        )
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(clientId).build())
            .build()
        val response = try {
            CredentialManager.create(activity).getCredential(activity, request)
        } catch (_: GetCredentialCancellationException) {
            return false
        } catch (error: NoCredentialException) {
            throw CloudException("No Google account is on this phone. Add one in system settings, or use email.", error)
        } catch (error: GetCredentialException) {
            throw CloudException("Google sign-in didn’t work. Try again.", error)
        }
        val credential = response.credential
        if (credential !is CustomCredential ||
            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            throw CloudException("Google sign-in returned an unexpected answer. Try again.")
        }
        val idToken = try {
            GoogleIdTokenCredential.createFrom(credential.data).idToken
        } catch (error: GoogleIdTokenParsingException) {
            throw CloudException("Google sign-in didn’t work. Try again.", error)
        }
        val result = firebaseCall { auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await() }
        onSignedIn(result, FirebaseAnalytics.Param.METHOD to "google")
        return true
    }

    suspend fun signInWithEmail(email: String, password: String) {
        val auth = requireAuth()
        val result = firebaseCall { auth.signInWithEmailAndPassword(email.trim(), password).await() }
        onSignedIn(result, FirebaseAnalytics.Param.METHOD to "email")
    }

    suspend fun createEmailAccount(email: String, password: String) {
        val auth = requireAuth()
        val result = firebaseCall { auth.createUserWithEmailAndPassword(email.trim(), password).await() }
        runCatching { result.user?.sendEmailVerification()?.await() }
        onSignedIn(result, FirebaseAnalytics.Param.METHOD to "email")
    }

    suspend fun sendPasswordReset(email: String) {
        val auth = requireAuth()
        firebaseCall { auth.sendPasswordResetEmail(email.trim()).await() }
    }

    suspend fun signOut() {
        auth?.signOut()
        runCatching { CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest()) }
    }

    /**
     * Deletes the Firestore profile and the Firebase account. Google Play requires apps with
     * accounts to offer this inside the app. Documents on the phone are not touched.
     */
    suspend fun deleteAccount() {
        val user = requireAuth().currentUser ?: return
        runCatching { firestore?.collection(USERS)?.document(user.uid)?.delete()?.await() }
        try {
            user.delete().await()
        } catch (error: FirebaseAuthRecentLoginRequiredException) {
            throw CloudException("For your security, sign out, sign in again, then delete your account.", error)
        } catch (error: Exception) {
            throw friendly(error)
        }
        runCatching { CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest()) }
        analytics?.logEvent("account_deleted", null)
    }

    /** Updates the user's row in the owner's users list. Called on sign-in and each app start. */
    suspend fun recordVisit(documentCount: Int) {
        val user = auth?.currentUser ?: return
        writeProfile(user, mapOf("documentCount" to documentCount))
    }

    suspend fun recordBackup(documentCount: Int, bytes: Long) {
        val user = auth?.currentUser ?: return
        writeProfile(
            user,
            mapOf(
                "documentCount" to documentCount,
                "lastBackupAt" to FieldValue.serverTimestamp(),
                "lastBackupBytes" to bytes
            )
        )
    }

    fun logEvent(name: String, params: Bundle? = null) {
        analytics?.logEvent(name, params)
    }

    private suspend fun onSignedIn(result: AuthResult, method: Pair<String, String>) {
        val isNew = result.additionalUserInfo?.isNewUser == true
        analytics?.logEvent(
            if (isNew) FirebaseAnalytics.Event.SIGN_UP else FirebaseAnalytics.Event.LOGIN,
            Bundle().apply { putString(method.first, method.second) }
        )
        result.user?.let { writeProfile(it, emptyMap()) }
    }

    private suspend fun writeProfile(user: FirebaseUser, extra: Map<String, Any?>) {
        val db = firestore ?: return
        val data = buildMap<String, Any?> {
            put("email", user.email)
            put("displayName", user.displayName)
            put("provider", user.providerName())
            user.metadata?.creationTimestamp?.let { put("createdAt", Timestamp(Date(it))) }
            put("lastSeenAt", FieldValue.serverTimestamp())
            put("appVersion", appVersion())
            put("androidVersion", Build.VERSION.SDK_INT)
            putAll(extra)
        }
        runCatching { db.collection(USERS).document(user.uid).set(data, SetOptions.merge()).await() }
            .onFailure { Log.w(TAG, "Couldn't update the users list", it) }
    }

    private fun requireAuth(): FirebaseAuth =
        auth ?: throw CloudException("Accounts aren't available in this build of DocKeep.")

    private fun webClientId(): String? {
        // Generated by the google-services plugin once Google sign-in is enabled in Firebase.
        // Looked up by name so the app still builds before that.
        val id = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        return if (id == 0) null else context.getString(id).takeIf { it.isNotBlank() }
    }

    private fun appVersion(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()

    private inline fun <T> firebaseCall(block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        throw friendly(error)
    }

    private fun friendly(error: Exception): Exception = when (error) {
        is CloudException -> error
        is FirebaseAuthWeakPasswordException -> CloudException("Use a password with at least 6 characters.", error)
        is FirebaseAuthUserCollisionException ->
            CloudException("That email already has a DocKeep account. Sign in instead.", error)
        is FirebaseAuthInvalidUserException -> CloudException("No account uses that email. Create one instead.", error)
        is FirebaseAuthInvalidCredentialsException -> CloudException("The email or password isn’t right.", error)
        is FirebaseNetworkException -> CloudException("No internet connection. Try again when you’re online.", error)
        is FirebaseTooManyRequestsException -> CloudException("Too many tries. Wait a few minutes and try again.", error)
        else -> CloudException("Something went wrong. Try again.", error)
    }

    private fun FirebaseUser.toAccountUser() = AccountUser(
        uid = uid,
        email = email,
        name = displayName,
        provider = providerName()
    )

    private fun FirebaseUser.providerName(): String =
        if (providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID }) "google" else "email"

    companion object {
        private const val TAG = "DocKeepAccount"
        const val USERS = "users"
    }
}
