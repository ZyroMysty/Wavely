package app.wavely.android.feature.friends

import app.wavely.android.account.Account
import app.wavely.android.account.AccountException
import app.wavely.android.core.Cause

/**
 * Anmeldung für Firebase, die das Abmelden kurz überlebt: Das Konto gibt danach kein Token mehr heraus,
 * das letzte gilt aber noch eine Weile. Damit lassen sich „was ich höre“ und der offene Raum aufräumen.
 */
class CloudToken(private val account: Account) {
    private var last: String? = null

    suspend fun get(): String =
        if (account.session.value != null) account.idToken().also { last = it }
        else last ?: throw AccountException("Nicht angemeldet", Cause.LOGIN_EXPIRED)
}
